package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Base64
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

/**
 * Ultra-fast pipelined H.264 (.mp4) encoder using Android MediaCodec + MediaMuxer.
 *
 * Optimizations:
 * - Dedicated background encoder worker overlapped with JS canvas rendering (bounded backpressure).
 * - Reusable ARGB pixel array, reusable decode Bitmap (inBitmap), and unrolled 2x2 BT.601 YUV420 conversion.
 * - Automatic resolution step-down fallback on constrained hardware encoders.
 * - Explicit BT.601 color metadata & exact frame-accurate presentationTimeUs timestamps.
 * - Full OOM and CodecException recovery with guaranteed resource & temp-file cleanup.
 */
class NativeMp4Encoder(
  private val context: Context,
  requestedFilename: String,
  requestedWidth: Int,
  requestedHeight: Int,
  requestedFps: Int,
) {
  private val tag = "NativeMp4Encoder"
  private val filename =
    NativeMediaStorage.sanitizeFilename(
      if (requestedFilename.lowercase().endsWith(".mp4")) requestedFilename
      else "${requestedFilename.substringBeforeLast('.')}.mp4",
      fallbackExt = "mp4",
    )
  private val fps = requestedFps.coerceIn(6, 60)
  private val frameDurationUs = 1_000_000L / fps
  private val tempFile: File = run {
    val dir = File(context.cacheDir, "exports").apply { mkdirs() }
    File(dir, "enc_${System.currentTimeMillis()}_$filename")
  }

  private var width = makeEven(requestedWidth.coerceIn(64, 1920))
  private var height = makeEven(requestedHeight.coerceIn(64, 1920))
  private var codec: MediaCodec? = null
  private var muxer: MediaMuxer? = null
  private var trackIndex = -1
  private var muxerStarted = false
  private var initialized = false
  private var framesQueued = 0
  private var argbPixels: IntArray = IntArray(0)
  private var reusableDecodeBitmap: Bitmap? = null
  private var reusableScaledBitmap: Bitmap? = null
  private var reusableScaledCanvas: Canvas? = null
  private val bufferInfo = MediaCodec.BufferInfo()

  // Bounded 2-frame pipeline lets JS draw frame N+1 while native encodes frame N without spiking RAM.
  private val pipelineSlots = Semaphore(2)
  private val worker = Executors.newSingleThreadExecutor { r ->
    Thread(r, "ToonSe-MP4-Encoder").apply { priority = Thread.NORM_PRIORITY + 1 }
  }
  private val failed = AtomicBoolean(false)
  private val errorMessage = AtomicReference<String?>(null)
  @Volatile private var lastTask: Future<*>? = null

  fun start(): Boolean {
    val attempts =
      listOf(
        width to height,
        scaleFit(width, height, 1280, 720),
        scaleFit(width, height, 854, 480),
      ).distinct()

    for ((w, h) in attempts) {
      if (tryInitCodec(w, h)) {
        width = w
        height = h
        argbPixels = IntArray(width * height)
        reusableScaledBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        reusableScaledCanvas = Canvas(reusableScaledBitmap!!)
        initialized = true
        return true
      }
      releaseResources()
    }
    worker.shutdownNow()
    return false
  }

  private fun tryInitCodec(w: Int, h: Int): Boolean {
    return try {
      val mime = MediaFormat.MIMETYPE_VIDEO_AVC
      val bitrate = (w.toLong() * h.toLong() * 5L).coerceIn(2_000_000L, 12_000_000L).toInt()
      val format =
        MediaFormat.createVideoFormat(mime, w, h).apply {
          setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
          )
          setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
          setInteger(MediaFormat.KEY_FRAME_RATE, fps)
          setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
          }
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time encoder priority
          }
        }
      val enc = MediaCodec.createEncoderByType(mime)
      enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      enc.start()
      codec = enc
      muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
      trackIndex = -1
      muxerStarted = false
      true
    } catch (e: Exception) {
      Log.w(tag, "AVC init failed for ${w}x${h}: ${e.message}")
      false
    } catch (oom: OutOfMemoryError) {
      Log.e(tag, "OOM initializing AVC encoder for ${w}x${h}", oom)
      System.gc()
      false
    }
  }

  fun appendFrameBase64(imageBase64: String, frameIndex: Int): Boolean {
    if (!initialized || failed.get()) return false
    val cleanB64 = imageBase64.substringAfter(',', imageBase64)
    val bytes =
      try {
        Base64.decode(cleanB64, Base64.DEFAULT)
      } catch (e: Exception) {
        recordError("Invalid frame data: ${e.message}")
        return false
      } catch (oom: OutOfMemoryError) {
        System.gc()
        recordError("Out of memory decoding frame $frameIndex")
        return false
      }

    try {
      pipelineSlots.acquire()
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      return false
    }
    if (failed.get() || !initialized) {
      pipelineSlots.release()
      return false
    }

    lastTask =
      try {
        worker.submit {
          try {
            if (!encodeFrameBytes(bytes, frameIndex)) {
              recordError("Failed encoding frame $frameIndex")
            }
          } finally {
            pipelineSlots.release()
          }
        }
      } catch (e: Exception) {
        pipelineSlots.release()
        recordError("Encoder queue error: ${e.message}")
        return false
      }
    return !failed.get()
  }

  private fun encodeFrameBytes(bytes: ByteArray, frameIndex: Int): Boolean {
    val enc = codec ?: return false
    return try {
      val decoded = decodeReusable(bytes) ?: return false
      val frameBitmap =
        if (decoded.width == width && decoded.height == height && decoded.config == Bitmap.Config.ARGB_8888) {
          decoded
        } else {
          val canvas = reusableScaledCanvas ?: return false
          val target = reusableScaledBitmap ?: return false
          canvas.drawColor(Color.WHITE)
          canvas.drawBitmap(decoded, Rect(0, 0, decoded.width, decoded.height), Rect(0, 0, width, height), null)
          target
        }

      frameBitmap.getPixels(argbPixels, 0, width, 0, 0, width, height)

      val ptsUs = max(0, frameIndex).toLong() * frameDurationUs
      var queued = false
      var retries = 0
      while (!queued && retries < 30) {
        val inputIndex = enc.dequeueInputBuffer(15_000L)
        if (inputIndex >= 0) {
          val inputImage = enc.getInputImage(inputIndex)
          if (inputImage != null) {
            fillYuv420ImageFast(inputImage, argbPixels, width, height)
          } else {
            val buf = enc.getInputBuffer(inputIndex) ?: return false
            buf.clear()
            writeNv12ToBufferFast(buf, argbPixels, width, height)
          }
          val byteCount = width * height * 3 / 2
          enc.queueInputBuffer(inputIndex, 0, byteCount, ptsUs, 0)
          queued = true
        } else {
          drainEncoder(enc, endOfStream = false)
          retries++
        }
      }
      if (!queued) return false
      framesQueued++
      drainEncoder(enc, endOfStream = false)
      true
    } catch (e: Exception) {
      Log.e(tag, "encodeFrameBytes failed at frame $frameIndex", e)
      recordError(e.message ?: "Frame encode error")
      false
    } catch (oom: OutOfMemoryError) {
      Log.e(tag, "OOM encoding frame $frameIndex", oom)
      System.gc()
      recordError("Out of memory while encoding video frame")
      false
    }
  }

  private fun decodeReusable(bytes: ByteArray): Bitmap? {
    val reuse = reusableDecodeBitmap
    if (reuse != null && !reuse.isRecycled && reuse.isMutable) {
      try {
        val opts =
          BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inBitmap = reuse
          }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (bmp != null) return bmp
      } catch (_: IllegalArgumentException) {
        // Dimensions differed — fall back cleanly to fresh mutable bitmap below
      }
    }
    val opts =
      BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
      }
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    if (bmp != null && bmp !== reuse) {
      reuse?.takeIf { !it.isRecycled }?.recycle()
      reusableDecodeBitmap = bmp
    }
    return bmp
  }

  fun finishAndSave(): SavedMediaResult {
    // Wait for all queued frame tasks on worker thread
    try {
      lastTask?.get()
    } catch (e: Exception) {
      recordError("Encoder worker interrupted: ${e.message}")
    }

    val enc = codec
    if (failed.get() || !initialized || enc == null || framesQueued <= 0) {
      val reason = errorMessage.get() ?: "No video frames were encoded"
      cancel()
      return SavedMediaResult(ok = false, error = reason)
    }

    return try {
      val finalFuture =
        worker.submit<SavedMediaResult> {
          var eosQueued = false
          var retries = 0
          while (!eosQueued && retries < 35) {
            val inputIndex = enc.dequeueInputBuffer(15_000L)
            if (inputIndex >= 0) {
              enc.queueInputBuffer(
                inputIndex,
                0,
                0,
                framesQueued.toLong() * frameDurationUs,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
              )
              eosQueued = true
            } else {
              drainEncoder(enc, endOfStream = false)
              retries++
            }
          }
          drainEncoder(enc, endOfStream = true)
          releaseResources()

          if (!tempFile.exists() || tempFile.length() <= 0L) {
            return@submit SavedMediaResult(ok = false, error = "MP4 muxer produced an empty file")
          }
          val saved = NativeMediaStorage.saveFileToDevice(context, tempFile, filename, "video/mp4")
          runCatching { tempFile.delete() }
          saved
        }
      val result = finalFuture.get()
      worker.shutdown()
      result
    } catch (e: Exception) {
      Log.e(tag, "finishAndSave failed", e)
      cancel()
      SavedMediaResult(ok = false, error = e.message ?: "MP4 finalization failed")
    }
  }

  fun cancel() {
    failed.set(true)
    runCatching { lastTask?.cancel(true) }
    runCatching { worker.shutdownNow() }
    releaseResources()
    runCatching { tempFile.delete() }
  }

  private fun recordError(msg: String) {
    failed.set(true)
    errorMessage.compareAndSet(null, msg)
  }

  private fun releaseResources() {
    initialized = false
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    codec = null
    if (muxerStarted) {
      runCatching { muxer?.stop() }
    }
    runCatching { muxer?.release() }
    muxer = null
    muxerStarted = false
    trackIndex = -1
    reusableDecodeBitmap?.takeIf { !it.isRecycled }?.recycle()
    reusableDecodeBitmap = null
    reusableScaledBitmap?.takeIf { !it.isRecycled }?.recycle()
    reusableScaledBitmap = null
    reusableScaledCanvas = null
    argbPixels = IntArray(0)
  }

  private fun drainEncoder(enc: MediaCodec, endOfStream: Boolean) {
    val activeMuxer = muxer ?: return
    val timeoutUs = if (endOfStream) 20_000L else 0L
    var emptyLoops = 0
    while (true) {
      val outIndex = enc.dequeueOutputBuffer(bufferInfo, timeoutUs)
      when {
        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
          if (!endOfStream || ++emptyLoops > 30) return
        }
        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
          if (muxerStarted) continue
          trackIndex = activeMuxer.addTrack(enc.outputFormat)
          activeMuxer.start()
          muxerStarted = true
        }
        outIndex >= 0 -> {
          val encoded = enc.getOutputBuffer(outIndex)
          if (encoded != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            if (bufferInfo.size > 0 && muxerStarted && trackIndex >= 0) {
              encoded.position(bufferInfo.offset)
              encoded.limit(bufferInfo.offset + bufferInfo.size)
              activeMuxer.writeSampleData(trackIndex, encoded, bufferInfo)
            }
          }
          val sawEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
          enc.releaseOutputBuffer(outIndex, false)
          if (sawEos) return
          emptyLoops = 0
        }
        else -> return
      }
    }
  }

  /**
   * Unrolled 2x2 block BT.601 studio-range RGB -> YUV420 converter (eliminates per-pixel branching).
   */
  private fun fillYuv420ImageFast(image: Image, argb: IntArray, w: Int, h: Int) {
    if (image.format != ImageFormat.YUV_420_888) return
    val yPlane = image.planes[0]
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val yBuf = yPlane.buffer
    val uBuf = uPlane.buffer
    val vBuf = vPlane.buffer
    val yRowStride = yPlane.rowStride
    val yPixStride = yPlane.pixelStride
    val uRowStride = uPlane.rowStride
    val uPixStride = uPlane.pixelStride
    val vRowStride = vPlane.rowStride
    val vPixStride = vPlane.pixelStride

    var j = 0
    while (j < h) {
      val row0 = j * w
      val row1 = row0 + w
      val yBase0 = j * yRowStride
      val yBase1 = yBase0 + yRowStride
      val uvRow = j shr 1
      val uBase = uvRow * uRowStride
      val vBase = uvRow * vRowStride

      var i = 0
      while (i < w) {
        val c00 = argb[row0 + i]
        val r00 = (c00 shr 16) and 0xFF
        val g00 = (c00 shr 8) and 0xFF
        val b00 = c00 and 0xFF

        val c01 = argb[row0 + i + 1]
        val r01 = (c01 shr 16) and 0xFF
        val g01 = (c01 shr 8) and 0xFF
        val b01 = c01 and 0xFF

        val c10 = argb[row1 + i]
        val r10 = (c10 shr 16) and 0xFF
        val g10 = (c10 shr 8) and 0xFF
        val b10 = c10 and 0xFF

        val c11 = argb[row1 + i + 1]
        val r11 = (c11 shr 16) and 0xFF
        val g11 = (c11 shr 8) and 0xFF
        val b11 = c11 and 0xFF

        val yOff0 = yBase0 + i * yPixStride
        val yOff1 = yBase1 + i * yPixStride
        yBuf.put(yOff0, (((66 * r00 + 129 * g00 + 25 * b00 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        yBuf.put(yOff0 + yPixStride, (((66 * r01 + 129 * g01 + 25 * b01 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        yBuf.put(yOff1, (((66 * r10 + 129 * g10 + 25 * b10 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        yBuf.put(yOff1 + yPixStride, (((66 * r11 + 129 * g11 + 25 * b11 + 128) shr 8) + 16).coerceIn(0, 255).toByte())

        // 2x2 average chroma for crisp, alias-free edges in cartoon animations
        val rAvg = (r00 + r01 + r10 + r11) shr 2
        val gAvg = (g00 + g01 + g10 + g11) shr 2
        val bAvg = (b00 + b01 + b10 + b11) shr 2
        val uvCol = i shr 1
        uBuf.put(uBase + uvCol * uPixStride, (((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) shr 8) + 128).coerceIn(0, 255).toByte())
        vBuf.put(vBase + uvCol * vPixStride, (((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) shr 8) + 128).coerceIn(0, 255).toByte())
        i += 2
      }
      j += 2
    }
  }

  private fun writeNv12ToBufferFast(buf: ByteBuffer, argb: IntArray, w: Int, h: Int) {
    val frameSize = w * h
    var j = 0
    while (j < h) {
      val row0 = j * w
      val row1 = row0 + w
      val uvRowBase = frameSize + (j shr 1) * w
      var i = 0
      while (i < w) {
        val c00 = argb[row0 + i]
        val r00 = (c00 shr 16) and 0xFF
        val g00 = (c00 shr 8) and 0xFF
        val b00 = c00 and 0xFF

        val c01 = argb[row0 + i + 1]
        val r01 = (c01 shr 16) and 0xFF
        val g01 = (c01 shr 8) and 0xFF
        val b01 = c01 and 0xFF

        val c10 = argb[row1 + i]
        val r10 = (c10 shr 16) and 0xFF
        val g10 = (c10 shr 8) and 0xFF
        val b10 = c10 and 0xFF

        val c11 = argb[row1 + i + 1]
        val r11 = (c11 shr 16) and 0xFF
        val g11 = (c11 shr 8) and 0xFF
        val b11 = c11 and 0xFF

        buf.put(row0 + i, (((66 * r00 + 129 * g00 + 25 * b00 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        buf.put(row0 + i + 1, (((66 * r01 + 129 * g01 + 25 * b01 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        buf.put(row1 + i, (((66 * r10 + 129 * g10 + 25 * b10 + 128) shr 8) + 16).coerceIn(0, 255).toByte())
        buf.put(row1 + i + 1, (((66 * r11 + 129 * g11 + 25 * b11 + 128) shr 8) + 16).coerceIn(0, 255).toByte())

        val rAvg = (r00 + r01 + r10 + r11) shr 2
        val gAvg = (g00 + g01 + g10 + g11) shr 2
        val bAvg = (b00 + b01 + b10 + b11) shr 2
        buf.put(uvRowBase + i, (((-38 * rAvg - 74 * gAvg + 112 * bAvg + 128) shr 8) + 128).coerceIn(0, 255).toByte())
        buf.put(uvRowBase + i + 1, (((112 * rAvg - 94 * gAvg - 18 * bAvg + 128) shr 8) + 128).coerceIn(0, 255).toByte())
        i += 2
      }
      j += 2
    }
    buf.position(0)
    buf.limit(frameSize * 3 / 2)
  }

  private fun makeEven(n: Int): Int = max(2, n and 1.inv())

  private fun scaleFit(w: Int, h: Int, maxW: Int, maxH: Int): Pair<Int, Int> {
    val ratio = min(maxW.toFloat() / w, maxH.toFloat() / h).coerceAtMost(1f)
    return makeEven((w * ratio).toInt()) to makeEven((h * ratio).toInt())
  }
}
