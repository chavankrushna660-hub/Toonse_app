package com.example

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Exposed to ToonSe's WebView as window.ToonSeAndroid.
 * - Chunked file saving to Android MediaStore (Movies/Pictures/Download)
 * - Pipelined hardware-accelerated H.264 MP4 encoding
 * - Non-blocking background KV storage for massive animation projects (bypasses 5MB localStorage limit)
 */
class ToonSeJsBridge(
  private val context: Context,
  private val onEnsureStoragePermission: (() -> Unit)? = null,
  private val onExportActiveChanged: ((Boolean) -> Unit)? = null,
) {
  private val tag = "ToonSeJsBridge"
  private val mainHandler = Handler(Looper.getMainLooper())
  private val fileSessions = ConcurrentHashMap<String, FileExportSession>()
  private val mp4Sessions = ConcurrentHashMap<String, NativeMp4Encoder>()
  private val activeExports = AtomicInteger(0)
  private val kvDir = File(context.filesDir, "kv_store").apply { mkdirs() }
  private val kvExecutor = Executors.newSingleThreadExecutor { r ->
    Thread(r, "ToonSe-KV-IO").apply { priority = Thread.NORM_PRIORITY - 1 }
  }

  private class FileExportSession(
    val filename: String,
    val mimeType: String,
    val tempFile: File,
    val output: BufferedOutputStream,
  )

  init {
    cleanupStaleExportsAsync()
  }

  @JavascriptInterface
  fun isAndroidApp(): Boolean = true

  @JavascriptInterface
  fun showToast(message: String) {
    mainHandler.post {
      Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
  }

  /**
   * Loads a persisted large project string from native internal storage (returns null if absent).
   */
  @JavascriptInterface
  fun loadPersistedStorage(key: String): String? {
    return try {
      val file = keyToFile(key)
      if (!file.exists() || file.length() <= 0L) null
      else file.readText(Charsets.UTF_8)
    } catch (e: Exception) {
      Log.w(tag, "loadPersistedStorage failed for $key: ${e.message}")
      null
    } catch (oom: OutOfMemoryError) {
      Log.e(tag, "OOM loading persisted storage for $key", oom)
      System.gc()
      null
    }
  }

  /**
   * Atomically persists a project string off the UI thread so drawing strokes never hitch.
   */
  @JavascriptInterface
  fun savePersistedStorageAsync(key: String, value: String) {
    kvExecutor.execute {
      try {
        val target = keyToFile(key)
        val tmp = File(kvDir, "${target.name}.tmp")
        tmp.writeText(value, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
          tmp.copyTo(target, overwrite = true)
          tmp.delete()
        }
      } catch (e: Exception) {
        Log.w(tag, "savePersistedStorageAsync failed for $key: ${e.message}")
      } catch (oom: OutOfMemoryError) {
        Log.e(tag, "OOM persisting storage for $key", oom)
        System.gc()
      }
    }
  }

  @JavascriptInterface
  fun removePersistedStorageAsync(key: String) {
    kvExecutor.execute {
      runCatching { keyToFile(key).delete() }
    }
  }

  @JavascriptInterface
  fun reportJsError(message: String) {
    Log.w(tag, "WebView JS issue: ${message.take(300)}")
  }

  @JavascriptInterface
  fun beginFileExport(filename: String, mimeType: String): String {
    onEnsureStoragePermission?.invoke()
    return try {
      val safeName = NativeMediaStorage.sanitizeFilename(filename)
      val dir = File(context.cacheDir, "exports").apply { mkdirs() }
      val temp = File(dir, "tmp_${UUID.randomUUID()}_$safeName")
      val out = BufferedOutputStream(FileOutputStream(temp), 128 * 1024)
      val id = UUID.randomUUID().toString()
      fileSessions[id] = FileExportSession(safeName, mimeType, temp, out)
      markExportStarted()
      id
    } catch (e: Exception) {
      Log.e(tag, "beginFileExport failed", e)
      ""
    }
  }

  @JavascriptInterface
  fun writeFileChunk(sessionId: String, base64Chunk: String): Boolean {
    val session = fileSessions[sessionId] ?: return false
    return try {
      val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
      session.output.write(bytes)
      true
    } catch (e: Exception) {
      Log.e(tag, "writeFileChunk failed", e)
      false
    } catch (oom: OutOfMemoryError) {
      System.gc()
      Log.e(tag, "OOM during writeFileChunk", oom)
      false
    }
  }

  @JavascriptInterface
  fun finishFileExport(sessionId: String): String {
    val session =
      fileSessions.remove(sessionId)
        ?: return SavedMediaResult(ok = false, error = "Export session not found").toJsonString()
    return try {
      session.output.flush()
      session.output.close()
      val result =
        NativeMediaStorage.saveFileToDevice(
          context = context,
          sourceFile = session.tempFile,
          requestedFilename = session.filename,
          requestedMimeType = session.mimeType,
        )
      runCatching { session.tempFile.delete() }
      if (result.ok) notifySaved(result) else showErrorToast(result.error)
      result.toJsonString()
    } catch (e: Exception) {
      runCatching { session.output.close() }
      runCatching { session.tempFile.delete() }
      val msg = e.message ?: "Failed saving file"
      showErrorToast(msg)
      SavedMediaResult(ok = false, error = msg).toJsonString()
    } finally {
      markExportFinished()
    }
  }

  @JavascriptInterface
  fun cancelFileExport(sessionId: String) {
    val session = fileSessions.remove(sessionId) ?: return
    runCatching { session.output.close() }
    runCatching { session.tempFile.delete() }
    markExportFinished()
  }

  @JavascriptInterface
  fun beginMp4Export(filename: String, width: Int, height: Int, fps: Int): String {
    onEnsureStoragePermission?.invoke()
    return try {
      val encoder = NativeMp4Encoder(context, filename, width, height, fps)
      if (!encoder.start()) {
        return ""
      }
      val id = UUID.randomUUID().toString()
      mp4Sessions[id] = encoder
      markExportStarted()
      id
    } catch (e: Exception) {
      Log.e(tag, "beginMp4Export failed", e)
      ""
    } catch (oom: OutOfMemoryError) {
      System.gc()
      Log.e(tag, "OOM starting MP4 export", oom)
      ""
    }
  }

  @JavascriptInterface
  fun appendVideoFrameBase64(sessionId: String, imageBase64: String, frameIndex: Int): Boolean {
    val encoder = mp4Sessions[sessionId] ?: return false
    return encoder.appendFrameBase64(imageBase64, frameIndex)
  }

  @JavascriptInterface
  fun finishMp4Export(sessionId: String): String {
    val encoder =
      mp4Sessions.remove(sessionId)
        ?: return SavedMediaResult(ok = false, error = "MP4 session not found").toJsonString()
    return try {
      val result = encoder.finishAndSave()
      if (result.ok) notifySaved(result) else showErrorToast(result.error)
      result.toJsonString()
    } catch (e: Exception) {
      encoder.cancel()
      val msg = e.message ?: "MP4 export error"
      showErrorToast(msg)
      SavedMediaResult(ok = false, error = msg).toJsonString()
    } finally {
      markExportFinished()
    }
  }

  @JavascriptInterface
  fun cancelMp4Export(sessionId: String) {
    val encoder = mp4Sessions.remove(sessionId) ?: return
    encoder.cancel()
    markExportFinished()
  }

  fun cleanupAll() {
    fileSessions.keys.toList().forEach { cancelFileExport(it) }
    mp4Sessions.keys.toList().forEach { cancelMp4Export(it) }
    kvExecutor.shutdown()
  }

  private fun markExportStarted() {
    if (activeExports.incrementAndGet() == 1) {
      mainHandler.post { onExportActiveChanged?.invoke(true) }
    }
  }

  private fun markExportFinished() {
    val count = activeExports.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
    if (count == 0) {
      mainHandler.post { onExportActiveChanged?.invoke(false) }
    }
  }

  private fun cleanupStaleExportsAsync() {
    kvExecutor.execute {
      runCatching {
        val dir = File(context.cacheDir, "exports")
        val cutoff = System.currentTimeMillis() - 60_000L
        dir.listFiles()?.forEach { f ->
          if (f.isFile && f.lastModified() < cutoff) f.delete()
        }
      }
    }
  }

  private fun keyToFile(key: String): File {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
    return File(kvDir, "$hex.dat")
  }

  private fun notifySaved(result: SavedMediaResult) {
    val kb = maxOf(1L, result.sizeBytes / 1024L)
    mainHandler.post {
      Toast.makeText(
        context,
        "Saved ${result.displayPath} ($kb KB)",
        Toast.LENGTH_LONG,
      ).show()
    }
  }

  private fun showErrorToast(error: String) {
    mainHandler.post {
      Toast.makeText(
        context,
        "Export failed: ${error.ifBlank { "Unknown error" }}",
        Toast.LENGTH_LONG,
      ).show()
    }
  }
}
