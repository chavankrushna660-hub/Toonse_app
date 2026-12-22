package com.example

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class SavedMediaResult(
  val ok: Boolean,
  val filename: String = "",
  val displayPath: String = "",
  val uriString: String = "",
  val sizeBytes: Long = 0L,
  val mimeType: String = "",
  val error: String = "",
) {
  fun toJsonString(): String {
    fun esc(v: String): String =
      v.replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
    return buildString {
      append('{')
      append("\"ok\":").append(ok)
      append(",\"filename\":\"").append(esc(filename)).append('"')
      append(",\"path\":\"").append(esc(displayPath)).append('"')
      append(",\"uri\":\"").append(esc(uriString)).append('"')
      append(",\"size\":").append(sizeBytes)
      append(",\"mimeType\":\"").append(esc(mimeType)).append('"')
      append(",\"error\":\"").append(esc(error)).append('"')
      append('}')
    }
  }
}

object NativeMediaStorage {
  private const val APP_FOLDER = "ToonSe"

  fun sanitizeFilename(raw: String, fallbackExt: String = "bin"): String {
    val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_')
    if (cleaned.isEmpty()) return "ToonSe_Export.$fallbackExt"
    return cleaned
  }

  fun inferMimeType(filename: String, provided: String): String {
    if (provided.isNotBlank() && provided != "application/octet-stream") {
      return provided.substringBefore(';').trim()
    }
    return when (filename.substringAfterLast('.', "").lowercase()) {
      "mp4" -> "video/mp4"
      "webm" -> "video/webm"
      "mov" -> "video/quicktime"
      "gif" -> "image/gif"
      "png" -> "image/png"
      "jpg", "jpeg" -> "image/jpeg"
      "webp" -> "image/webp"
      "svg" -> "image/svg+xml"
      "zip" -> "application/zip"
      "json", "toonse" -> "application/json"
      else -> "application/octet-stream"
    }
  }

  fun saveFileToDevice(
    context: Context,
    sourceFile: File,
    requestedFilename: String,
    requestedMimeType: String,
  ): SavedMediaResult {
    if (!sourceFile.exists() || sourceFile.length() <= 0L) {
      return SavedMediaResult(ok = false, error = "Exported file is empty")
    }
    val safeName = sanitizeFilename(requestedFilename)
    val mimeType = inferMimeType(safeName, requestedMimeType)
    val lowerExt = safeName.substringAfterLast('.', "").lowercase()
    val isVideo = mimeType.startsWith("video/") || lowerExt == "mp4" || lowerExt == "webm"
    val isRasterImage =
      (mimeType.startsWith("image/") && lowerExt != "svg") ||
        lowerExt in setOf("png", "gif", "jpg", "jpeg", "webp")

    val subFolderLabel =
      when {
        isVideo -> "Movies/$APP_FOLDER"
        isRasterImage -> "Pictures/$APP_FOLDER"
        else -> "Download/$APP_FOLDER"
      }

    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        saveWithMediaStoreQPlus(
          context = context,
          sourceFile = sourceFile,
          filename = safeName,
          mimeType = mimeType,
          isVideo = isVideo,
          isRasterImage = isRasterImage,
          relativePath = subFolderLabel,
        )
      } else {
        saveLegacyPublicDir(
          context = context,
          sourceFile = sourceFile,
          filename = safeName,
          mimeType = mimeType,
          isVideo = isVideo,
          isRasterImage = isRasterImage,
          subFolderLabel = subFolderLabel,
        )
      }
    } catch (e: Exception) {
      saveAppExternalFallback(context, sourceFile, safeName, mimeType, e.message ?: "Save failed")
    }
  }

  private fun saveWithMediaStoreQPlus(
    context: Context,
    sourceFile: File,
    filename: String,
    mimeType: String,
    isVideo: Boolean,
    isRasterImage: Boolean,
    relativePath: String,
  ): SavedMediaResult {
    val resolver = context.contentResolver
    val collection: Uri =
      when {
        isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        isRasterImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      }

    val values =
      ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativePath/")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }

    val itemUri =
      resolver.insert(collection, values)
        ?: return SavedMediaResult(ok = false, error = "Could not create MediaStore entry")

    return try {
      resolver.openOutputStream(itemUri)?.use { out ->
        FileInputStream(sourceFile).use { input -> input.copyTo(out, bufferSize = 64 * 1024) }
      } ?: error("Could not open MediaStore output stream")

      val doneValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
      resolver.update(itemUri, doneValues, null, null)

      SavedMediaResult(
        ok = true,
        filename = filename,
        displayPath = "$relativePath/$filename",
        uriString = itemUri.toString(),
        sizeBytes = sourceFile.length(),
        mimeType = mimeType,
      )
    } catch (e: Exception) {
      runCatching { resolver.delete(itemUri, null, null) }
      throw e
    }
  }

  @Suppress("DEPRECATION")
  private fun saveLegacyPublicDir(
    context: Context,
    sourceFile: File,
    filename: String,
    mimeType: String,
    isVideo: Boolean,
    isRasterImage: Boolean,
    subFolderLabel: String,
  ): SavedMediaResult {
    val rootType =
      when {
        isVideo -> Environment.DIRECTORY_MOVIES
        isRasterImage -> Environment.DIRECTORY_PICTURES
        else -> Environment.DIRECTORY_DOWNLOADS
      }
    val dir = File(Environment.getExternalStoragePublicDirectory(rootType), APP_FOLDER)
    if (!dir.exists() && !dir.mkdirs()) {
      return saveAppExternalFallback(
        context,
        sourceFile,
        filename,
        mimeType,
        "Unable to create directory $subFolderLabel",
      )
    }
    var target = File(dir, filename)
    if (target.exists()) {
      val stem = filename.substringBeforeLast('.')
      val ext = filename.substringAfterLast('.', "")
      val suffix = System.currentTimeMillis() % 100000
      target = File(dir, if (ext.isNotEmpty()) "${stem}_$suffix.$ext" else "${stem}_$suffix")
    }
    FileInputStream(sourceFile).use { input ->
      FileOutputStream(target).use { out -> input.copyTo(out, bufferSize = 64 * 1024) }
    }
    MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
    val uri =
      FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    return SavedMediaResult(
      ok = true,
      filename = target.name,
      displayPath = "$subFolderLabel/${target.name}",
      uriString = uri.toString(),
      sizeBytes = target.length(),
      mimeType = mimeType,
    )
  }

  private fun saveAppExternalFallback(
    context: Context,
    sourceFile: File,
    filename: String,
    mimeType: String,
    reason: String,
  ): SavedMediaResult {
    return try {
      val dir = File(context.filesDir, "exports").apply { mkdirs() }
      val target = File(dir, filename)
      FileInputStream(sourceFile).use { input ->
        FileOutputStream(target).use { out -> input.copyTo(out, bufferSize = 64 * 1024) }
      }
      val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
      SavedMediaResult(
        ok = true,
        filename = target.name,
        displayPath = "Android/ToonSe/${target.name}",
        uriString = uri.toString(),
        sizeBytes = target.length(),
        mimeType = mimeType,
      )
    } catch (e: Exception) {
      SavedMediaResult(ok = false, error = "$reason (${e.message})")
    }
  }
}
