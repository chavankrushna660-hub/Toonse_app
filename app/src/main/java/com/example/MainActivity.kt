package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.DownloadListener
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.example.ui.theme.MyApplicationTheme
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

  private data class CachedAsset(val mime: String, val bytes: ByteArray)

  private val logTag = "ToonSeMain"
  private var webView: WebView? = null
  private var jsBridge: ToonSeJsBridge? = null
  private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
  private var webViewInstanceKey by mutableIntStateOf(0)

  // In-memory zero-I/O bundle cache for instant startup and smooth asset delivery
  private val assetCache = ConcurrentHashMap<String, CachedAsset>()
  private val preloadExecutor = Executors.newSingleThreadExecutor()

  private val fileChooserLauncher =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val callback = fileUploadCallback ?: return@registerForActivityResult
      fileUploadCallback = null
      val data = result.data
      val uris: Array<Uri>? =
        if (result.resultCode == RESULT_OK && data != null) {
          when {
            data.clipData != null -> {
              val clip = data.clipData!!
              Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
            }
            data.data != null -> arrayOf(data.data!!)
            else -> WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
          }
        } else {
          null
        }
      callback.onReceiveValue(uris)
    }

  private val legacyStoragePermissionLauncher =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* Handled gracefully */ }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    // Guard against unexpected runtime crashes and record diagnostics cleanly
    val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
      runCatching {
        val logFile = java.io.File(filesDir, "last_crash.log")
        logFile.writeText(
          "[${System.currentTimeMillis()}] ${thread.name}: ${Log.getStackTraceString(throwable)}",
          Charsets.UTF_8,
        )
      }
      prevHandler?.uncaughtException(thread, throwable)
    }

    // Eliminate unnecessary alpha compositing & lock highest display refresh rate (90Hz / 120Hz)
    window.setFormat(PixelFormat.OPAQUE)
    enableHighestRefreshRate()
    enableEdgeToEdge()
    WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = false
    WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightNavigationBars = false

    // Warm bundled web assets into RAM immediately off the main thread
    preloadAssetsAsync()

    val bridge =
      ToonSeJsBridge(
        context = this,
        onEnsureStoragePermission = { ensureLegacyStoragePermission() },
        onExportActiveChanged = { active ->
          if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
          } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
          }
        },
      )
    jsBridge = bridge

    onBackPressedDispatcher.addCallback(
      this,
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          val wv = webView
          if (wv != null && wv.canGoBack()) {
            wv.goBack()
          } else {
            flushWebStorage()
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
          }
        }
      },
    )

    setContent {
      MyApplicationTheme {
        key(webViewInstanceKey) {
          ToonSeWebHost(
            onCreateWebView = { createConfiguredWebView(bridge) },
            onDisposeWebView = { wv ->
              wv.stopLoading()
              runCatching { wv.removeJavascriptInterface(JS_BRIDGE_NAME) }
              wv.destroy()
              if (webView === wv) webView = null
            },
          )
        }
      }
    }
  }

  private fun enableHighestRefreshRate() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
    runCatching {
      @Suppress("DEPRECATION")
      val currentDisplay: Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
      val active = currentDisplay?.mode ?: return@runCatching
      val best =
        currentDisplay.supportedModes
          .filter { it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight }
          .maxByOrNull { it.refreshRate }
      if (best != null && best.modeId != active.modeId) {
        val lp = window.attributes
        lp.preferredDisplayModeId = best.modeId
        window.attributes = lp
      }
    }
  }

  private fun preloadAssetsAsync() {
    preloadExecutor.execute {
      preloadAssetFolder(ASSET_ROOT, "")
    }
  }

  private fun preloadAssetFolder(assetDir: String, relativePrefix: String) {
    runCatching {
      val entries = assets.list(assetDir) ?: return
      for (name in entries) {
        val fullAssetPath = "$assetDir/$name"
        val relPath = if (relativePrefix.isEmpty()) name else "$relativePrefix/$name"
        val children = assets.list(fullAssetPath)
        if (!children.isNullOrEmpty()) {
          preloadAssetFolder(fullAssetPath, relPath)
        } else {
          val bytes = assets.open(fullAssetPath).use { it.readBytes() }
          assetCache[relPath] = CachedAsset(mimeTypeForPath(relPath), bytes)
        }
      }
    }
  }

  private fun ensureLegacyStoragePermission() {
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
      val granted =
        ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
          PackageManager.PERMISSION_GRANTED
      if (!granted) {
        runOnUiThread {
          legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
      }
    }
  }

  private fun flushWebStorage() {
    runCatching {
      webView?.evaluateJavascript("window.__toonseFlushStorage && window.__toonseFlushStorage();", null)
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun createConfiguredWebView(bridge: ToonSeJsBridge): WebView {
    return WebView(this).apply {
      layoutParams =
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        )
      setBackgroundColor(AndroidColor.parseColor("#232326"))
      // LAYER_TYPE_NONE avoids a redundant full-screen GPU FBO copy when hardwareAccelerated="true"
      setLayerType(View.LAYER_TYPE_NONE, null)
      overScrollMode = View.OVER_SCROLL_NEVER
      isHorizontalScrollBarEnabled = false
      isVerticalScrollBarEnabled = false

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        // Keep the ToonSe renderer process prioritized even under heavy animation loads
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
      }

      settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        databaseEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        mediaPlaybackRequiresUserGesture = false
        setSupportZoom(false)
        builtInZoomControls = false
        displayZoomControls = false
        cacheMode = WebSettings.LOAD_DEFAULT
        allowFileAccess = false
        allowContentAccess = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
          offscreenPreRaster = true
        }
      }

      addJavascriptInterface(bridge, JS_BRIDGE_NAME)

      webViewClient =
        object : WebViewClient() {
          override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
          ): WebResourceResponse? {
            val uri = request?.url ?: return null
            if (uri.scheme == "https" && uri.host == APP_ASSETS_HOST) {
              return serveBundledAsset(uri.path ?: "/")
            }
            return super.shouldInterceptRequest(view, request)
          }

          override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?,
          ): Boolean {
            val uri = request?.url ?: return false
            if (uri.scheme == "https" && uri.host == APP_ASSETS_HOST) return false
            return try {
              startActivity(Intent(Intent.ACTION_VIEW, uri))
              true
            } catch (_: Exception) {
              true
            }
          }

          override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?,
          ) {
            if (request?.isForMainFrame == true) {
              val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) error?.description else "load error"
              Log.e(logTag, "Main frame load error: $desc")
            }
          }

          override fun onRenderProcessGone(
            view: WebView?,
            detail: RenderProcessGoneDetail?,
          ): Boolean {
            val crashed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) detail?.didCrash() == true else false
            Log.e(logTag, "WebView renderer gone (crashed=$crashed) — recovering cleanly")
            runOnUiThread {
              webView = null
              webViewInstanceKey++
            }
            return true
          }
        }

      webChromeClient =
        object : WebChromeClient() {
          override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
              Log.w(
                logTag,
                "JS Error [${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}] ${consoleMessage.message()}",
              )
            }
            return true
          }

          override fun onJsAlert(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
          ): Boolean {
            if (!message.isNullOrBlank()) {
              Log.i(logTag, "Suppressed JS alert: $message")
            }
            result?.confirm()
            return true
          }

          override fun onJsConfirm(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
          ): Boolean {
            // Never display Chromium confirmation popups; proceed immediately.
            result?.confirm()
            return true
          }

          override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?,
          ): Boolean {
            // Never display Chromium prompt popups.
            result?.cancel()
            return true
          }

          override fun onJsBeforeUnload(
            view: WebView?,
            url: String?,
            message: String?,
            result: JsResult?,
          ): Boolean {
            result?.confirm()
            return true
          }

          override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
          ): Boolean {
            fileUploadCallback?.onReceiveValue(null)
            fileUploadCallback = filePathCallback
            val intent =
              try {
                fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                  type = "*/*"
                  addCategory(Intent.CATEGORY_OPENABLE)
                }
              } catch (_: Exception) {
                Intent(Intent.ACTION_GET_CONTENT).apply {
                  type = "*/*"
                  addCategory(Intent.CATEGORY_OPENABLE)
                }
              }
            return try {
              fileChooserLauncher.launch(intent)
              true
            } catch (_: Exception) {
              fileUploadCallback = null
              false
            }
          }
        }

      setDownloadListener(
        DownloadListener { url, _, _, _, _ ->
          if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
          }
        },
      )

      webView = this
      loadUrl("https://$APP_ASSETS_HOST/index.html")
    }
  }

  private fun serveBundledAsset(rawPath: String): WebResourceResponse {
    val cleanPath = rawPath.trimStart('/').ifEmpty { "index.html" }
    val cached =
      assetCache[cleanPath]
        ?: try {
          val bytes = assets.open("$ASSET_ROOT/$cleanPath").use { it.readBytes() }
          CachedAsset(mimeTypeForPath(cleanPath), bytes).also { assetCache[cleanPath] = it }
        } catch (_: IOException) {
          null
        }

    if (cached != null) {
      val cacheHeader =
        if (cleanPath.endsWith(".html")) "no-cache"
        else "public, max-age=31536000, immutable"
      return WebResourceResponse(
        cached.mime,
        if (isTextMime(cached.mime)) "UTF-8" else null,
        200,
        "OK",
        mapOf(
          "Access-Control-Allow-Origin" to "*",
          "Cache-Control" to cacheHeader,
        ),
        ByteArrayInputStream(cached.bytes),
      )
    }

    // SPA fallback for extension-less routes
    if (!cleanPath.contains('.')) {
      val indexAsset =
        assetCache["index.html"]
          ?: runCatching {
            val bytes = assets.open("$ASSET_ROOT/index.html").use { it.readBytes() }
            CachedAsset("text/html", bytes).also { assetCache["index.html"] = it }
          }.getOrNull()
      if (indexAsset != null) {
        return WebResourceResponse(
          "text/html",
          "UTF-8",
          200,
          "OK",
          mapOf("Access-Control-Allow-Origin" to "*"),
          ByteArrayInputStream(indexAsset.bytes),
        )
      }
    }

    return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
  }

  private fun mimeTypeForPath(path: String): String {
    return when (path.substringAfterLast('.', "").lowercase()) {
      "html", "htm" -> "text/html"
      "js", "mjs" -> "application/javascript"
      "css" -> "text/css"
      "json" -> "application/json"
      "svg" -> "image/svg+xml"
      "png" -> "image/png"
      "jpg", "jpeg" -> "image/jpeg"
      "webp" -> "image/webp"
      "gif" -> "image/gif"
      "ico" -> "image/x-icon"
      "woff" -> "font/woff"
      "woff2" -> "font/woff2"
      "ttf" -> "font/ttf"
      "wasm" -> "application/wasm"
      "mp4" -> "video/mp4"
      "webm" -> "video/webm"
      else -> "application/octet-stream"
    }
  }

  private fun isTextMime(mime: String): Boolean =
    mime.startsWith("text/") ||
      mime == "application/javascript" ||
      mime == "application/json" ||
      mime == "image/svg+xml"

  override fun onTrimMemory(level: Int) {
    super.onTrimMemory(level)
    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
      level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
    ) {
      assetCache.clear()
      runCatching { webView?.clearCache(false) }
    }
  }

  override fun onResume() {
    super.onResume()
    webView?.onResume()
    webView?.resumeTimers()
  }

  override fun onPause() {
    flushWebStorage()
    webView?.onPause()
    super.onPause()
  }

  override fun onDestroy() {
    flushWebStorage()
    preloadExecutor.shutdownNow()
    assetCache.clear()
    jsBridge?.cleanupAll()
    fileUploadCallback?.onReceiveValue(null)
    fileUploadCallback = null
    super.onDestroy()
  }

  companion object {
    private const val APP_ASSETS_HOST = "appassets.androidplatform.net"
    private const val ASSET_ROOT = "web"
    private const val JS_BRIDGE_NAME = "ToonSeAndroid"
  }
}

@Composable
private fun ToonSeWebHost(
  onCreateWebView: () -> WebView,
  onDisposeWebView: (WebView) -> Unit,
) {
  AndroidView(
    factory = { onCreateWebView() },
    onRelease = { onDisposeWebView(it) },
    modifier =
      Modifier
        .fillMaxSize()
        .background(Color(0xFF232326))
        .systemBarsPadding(),
  )
}
