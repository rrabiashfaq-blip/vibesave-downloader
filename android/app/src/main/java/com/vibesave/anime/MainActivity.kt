package com.vibesave.anime

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.regex.Pattern

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var bannerContainer: FrameLayout
    private lateinit var historyStore: HistoryStore
    private lateinit var engine: YtDlpEngine
    private lateinit var adManager: AdManager

    private var pendingSharedUrl: String? = null
    private var webReady = false

    private val urlExtractPattern = Pattern.compile("(https?://\\S+)", Pattern.CASE_INSENSITIVE)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val rootContainer = findViewById<android.view.View>(R.id.rootContainer)
        webView = findViewById(R.id.webView)
        bannerContainer = findViewById(R.id.bannerContainer)

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        historyStore = HistoryStore(this)
        engine = YtDlpEngine(applicationContext, historyStore)
        adManager = AdManager(this, bannerContainer)

        requestOptionalPermissions()
        extractSharedUrlFromIntent(intent)
        setupWebView()
        setupBackHandler()

        // Initialize AdMob SDK + Banner + Preload Interstitial
        adManager.initialize()

        // Initialize embedded Python + yt-dlp + FFmpeg in background immediately
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val info = engine.ensureInitialized()
                info.put("ok", true)
                sendJsEvent("window.onEngineReady", info)

                // Silently keep yt-dlp fresh once every 24h
                val updated = engine.autoUpdateIfStale()
                if (updated != null) {
                    val fresh = JSONObject()
                        .put("ok", true)
                        .put("ffmpeg_ready", engine.ffmpegReady)
                        .put("version", updated.optString("version"))
                    sendJsEvent("window.onEngineReady", fresh)
                }
            } catch (e: Exception) {
                val err = JSONObject()
                    .put("ok", false)
                    .put("error", e.message ?: "Failed to initialize local yt-dlp.")
                sendJsEvent("window.onEngineReady", err)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharedUrlFromIntent(intent)
        deliverPendingSharedUrlIfReady()
    }

    private fun extractSharedUrlFromIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val m = urlExtractPattern.matcher(shared)
            if (m.find()) {
                pendingSharedUrl = m.group(1)?.trimEnd('.', ',', ')')
            }
        }
    }

    private fun deliverPendingSharedUrlIfReady() {
        val url = pendingSharedUrl ?: return
        if (!webReady) return
        pendingSharedUrl = null
        val payload = JSONObject().put("url", url)
        sendJsEvent("window.onSharedUrl", payload)
    }

    private fun requestOptionalPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 202)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            allowContentAccess = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.anime_bg_deep))
        webView.addJavascriptInterface(NativeBridge(), "VibeSaveNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                webReady = true
                deliverPendingSharedUrlIfReady()
            }
        }

        webView.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("(window.handleAndroidBack && window.handleAndroidBack()) || false") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    private fun sendJsEvent(fnName: String, payload: JSONObject) {
        val js = "try { if (typeof $fnName === 'function') { $fnName(${JSONObject.quote(payload.toString())}); } } catch (e) {}"
        runOnUiThread {
            webView.evaluateJavascript(js, null)
        }
    }

    private fun openUriWithViewer(uriStr: String, mimeType: String) {
        try {
            val uri = Uri.parse(uriStr)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "video/mp4" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Open with"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app found to open this file.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareUri(uriStr: String, mimeType: String, title: String) {
        try {
            val uri = Uri.parse(uriStr)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { "video/mp4" }
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share media"))
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to share this file.", Toast.LENGTH_SHORT).show()
        }
    }

    inner class NativeBridge {

        @JavascriptInterface
        fun getInitialState(): String {
            return JSONObject()
                .put("engine_ready", engine.isInitialized)
                .put("ffmpeg_ready", engine.ffmpegReady)
                .put("ytdlp_version", engine.getVersion())
                .put("admob_test_mode", adManager.isTestMode)
                .put("interstitial_ready", adManager.hasInterstitialReady())
                .put("pending_url", pendingSharedUrl ?: "")
                .put("app_version", "1.0.1")
                .toString()
        }

        @JavascriptInterface
        fun readClipboard(): String {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
            val item = cm.primaryClip?.getItemAt(0) ?: return ""
            return item.coerceToText(this@MainActivity)?.toString()?.trim() ?: ""
        }

        @JavascriptInterface
        fun copyText(text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText("VibeSave", text))
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Copied!", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun showToast(msg: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun analyzeUrl(url: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val data = engine.analyzeUrl(url)
                    sendJsEvent("window.onAnalyzeResult", JSONObject().put("ok", true).put("data", data))
                } catch (e: Exception) {
                    sendJsEvent(
                        "window.onAnalyzeResult",
                        JSONObject().put("ok", false).put("error", e.message ?: "Failed to analyze link.")
                    )
                }
            }
        }

        @JavascriptInterface
        fun startDownload(jobId: String, url: String, quality: String, title: String, thumbUrl: String, platform: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val item = engine.downloadVideo(
                        jobId = jobId,
                        rawUrl = url,
                        quality = quality,
                        customTitle = title,
                        thumbUrl = thumbUrl,
                        platform = platform
                    ) { progress, stage, speed, eta ->
                        sendJsEvent(
                            "window.onDownloadProgress",
                            JSONObject()
                                .put("job_id", jobId)
                                .put("progress", progress)
                                .put("stage", stage)
                                .put("speed", speed)
                                .put("eta", eta)
                        )
                    }
                    sendJsEvent(
                        "window.onDownloadDone",
                        JSONObject().put("ok", true).put("job_id", jobId).put("item", item)
                    )
                    // Trigger AdMob Interstitial cleanly at natural completion point (cooldown protected)
                    withContext(Dispatchers.Main) {
                        adManager.showInterstitialIfReady(force = false)
                    }
                } catch (e: InterruptedException) {
                    sendJsEvent(
                        "window.onDownloadDone",
                        JSONObject().put("ok", false).put("cancelled", true).put("job_id", jobId)
                    )
                } catch (e: Exception) {
                    sendJsEvent(
                        "window.onDownloadDone",
                        JSONObject()
                            .put("ok", false)
                            .put("cancelled", false)
                            .put("job_id", jobId)
                            .put("error", e.message ?: "Download failed.")
                    )
                }
            }
        }

        @JavascriptInterface
        fun cancelDownload(jobId: String) {
            lifecycleScope.launch(Dispatchers.IO) {
                engine.cancelDownload(jobId)
            }
        }

        @JavascriptInterface
        fun getHistory(): String {
            return historyStore.getAll().toString()
        }

        @JavascriptInterface
        fun deleteHistoryItem(id: String) {
            historyStore.remove(id)
        }

        @JavascriptInterface
        fun clearHistory() {
            historyStore.clearAll()
        }

        @JavascriptInterface
        fun openMedia(uriStr: String, mimeType: String) {
            runOnUiThread {
                openUriWithViewer(uriStr, mimeType)
            }
        }

        @JavascriptInterface
        fun shareMedia(uriStr: String, mimeType: String, title: String) {
            runOnUiThread {
                shareUri(uriStr, mimeType, title)
            }
        }

        @JavascriptInterface
        fun openDownloadsFolder() {
            runOnUiThread {
                try {
                    startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Files saved in Downloads/VibeSave", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun updateYtDlp() {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val res = engine.updateYtDlp()
                    sendJsEvent("window.onYtDlpUpdated", JSONObject().put("ok", true).put("data", res))
                } catch (e: Exception) {
                    sendJsEvent(
                        "window.onYtDlpUpdated",
                        JSONObject().put("ok", false).put("error", e.message ?: "Update failed.")
                    )
                }
            }
        }

        @JavascriptInterface
        fun showTestInterstitial() {
            runOnUiThread {
                if (adManager.hasInterstitialReady()) {
                    adManager.showInterstitialIfReady(force = true)
                } else {
                    adManager.preloadInterstitial()
                    Toast.makeText(
                        this@MainActivity,
                        "Loading AdMob test interstitial... try again in 2 seconds!",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun savePrefs(jsonStr: String) {
            getSharedPreferences("vibesave_ui", Context.MODE_PRIVATE)
                .edit()
                .putString("ui_prefs", jsonStr)
                .apply()
        }

        @JavascriptInterface
        fun loadPrefs(): String {
            return getSharedPreferences("vibesave_ui", Context.MODE_PRIVATE)
                .getString("ui_prefs", "{}") ?: "{}"
        }
    }

    override fun onPause() {
        adManager.onPause()
        webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        adManager.onResume()
    }

    override fun onDestroy() {
        adManager.onDestroy()
        webView.destroy()
        super.onDestroy()
    }
}
