package com.stremflix.firestick

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.PixelCopy
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        @Volatile
        var activeWebView: java.lang.ref.WeakReference<WebView>? = null

        fun requestEpisodeResolveFromPlayer(itemId: String, season: Int, episode: Int) {
            val wv = activeWebView?.get() ?: return
            val js = "window.__resolveEpisodeForPlayer && window.__resolveEpisodeForPlayer(${JSONObject.quote(itemId)}, $season, $episode);"
            wv.post { wv.evaluateJavascript(js, null) }
        }

        fun requestNextEpisodePrefetch(itemId: String, season: Int, episode: Int) {
            val wv = activeWebView?.get() ?: return
            val js = "window.__prefetchNextEpisodeForPlayer && window.__prefetchNextEpisodeForPlayer(${JSONObject.quote(itemId)}, $season, $episode);"
            wv.post { wv.evaluateJavascript(js, null) }
        }

        /** Has the page record and sync the position the player just saved, without waiting for the player to close. */
        fun syncSavedProgress() {
            val wv = activeWebView?.get() ?: return
            wv.post { wv.evaluateJavascript("window.__recoverPendingProgress && window.__recoverPendingProgress(true);", null) }
        }

        fun rateFromPlayer(itemId: String, rating: String) {
            val wv = activeWebView?.get() ?: return
            wv.post { wv.evaluateJavascript("window.__rateFromPlayer(${JSONObject.quote(itemId)}, ${JSONObject.quote(rating)});", null) }
        }
    }

    private lateinit var webView: WebView
    // Threads only wait on the network; 10 let a few slow addons queue everything else behind them
    private val ioExecutor = Executors.newFixedThreadPool(24)
    private lateinit var httpClient: OkHttpClient

    private val playerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data ?: return@registerForActivityResult
        val id = data.getStringExtra("id") ?: return@registerForActivityResult
        val type = data.getStringExtra("type") ?: "movie"
        val season = data.getIntExtra("season", 0)
        val episode = data.getIntExtra("episode", 0)
        val posSec = data.getLongExtra("posSec", 0L)
        val durSec = data.getLongExtra("durSec", 0L)
        val requestNext = data.getBooleanExtra("requestNext", false)

        val js = "window.__onNativePlaybackUpdate(${JSONObject.quote(id)}, ${JSONObject.quote(type)}, $season, $episode, $posSec, $durSec, $requestNext);"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        httpClient = AppHttp.api(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = true
                allowContentAccess = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                userAgentString = "Mozilla/5.0 (Linux; Android 11; AFTKA Build/RS8149) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36 StremFlixTV/1.0"
            }
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(FirestickBridge(), "FirestickBridge")
        }

        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        activeWebView = java.lang.ref.WeakReference(webView)
        setContentView(webView)
        webView.requestFocus()
        webView.loadUrl("file:///android_asset/www/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.__handleFirestickBack && window.__handleFirestickBack();") { res ->
                    if (res != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.post { webView.evaluateJavascript("window.__hideLaunchCurtain && window.__hideLaunchCurtain(); window.__recoverPendingProgress && window.__recoverPendingProgress();", null) }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_MENU) {
                webView.evaluateJavascript(
                    "document.dispatchEvent(new KeyboardEvent('keydown', { key: 'ContextMenu', bubbles: true }));",
                    null
                )
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** The loading screen as it looks now (half-res RGB_565 = 1MB instead of 8MB for 4x faster GPU copy). */
    private fun copyScreen(done: (Bitmap?) -> Unit) {
        val w = (window.decorView.width / 2).coerceAtLeast(1)
        val h = (window.decorView.height / 2).coerceAtLeast(1)
        val bmp = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565).also { b ->
                PixelCopy.request(window, b, { result -> done(b.takeIf { result == PixelCopy.SUCCESS }) }, Handler(Looper.getMainLooper()))
            }
        } catch (_: IllegalArgumentException) { null } // nothing on screen to copy
        if (bmp == null) done(null)
    }

    inner class FirestickBridge {

        @JavascriptInterface
        fun httpRequest(reqId: String, url: String, method: String, headersJson: String, body: String) {
            ioExecutor.execute {
                try {
                    val reqBuilder = Request.Builder()
                        .url(url)
                        .header("User-Agent", "StremFlix-Firestick/1.0")

                    if (headersJson.isNotBlank() && headersJson != "{}") {
                        val hdrs = JSONObject(headersJson)
                        val keys = hdrs.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            reqBuilder.header(k, hdrs.optString(k, ""))
                        }
                    }

                    if (method.equals("POST", ignoreCase = true)) {
                        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
                        reqBuilder.post(body.toRequestBody(mediaType))
                    } else {
                        reqBuilder.get()
                    }

                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val text = resp.body?.string() ?: ""
                        val status = resp.code
                        val js = "window.__onNativeHttpResult(${JSONObject.quote(reqId)}, true, $status, ${JSONObject.quote(text)}, '');"
                        webView.post { webView.evaluateJavascript(js, null) }
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: "Network error"
                    val js = "window.__onNativeHttpResult(${JSONObject.quote(reqId)}, false, 0, '', ${JSONObject.quote(msg)});"
                    webView.post { webView.evaluateJavascript(js, null) }
                }
            }
        }

        @JavascriptInterface
        fun playVideo(payloadJson: String) {
            runOnUiThread {
                try {
                    val obj = JSONObject(payloadJson)
                    val url = obj.optString("url", "")
                    val useExternal = obj.optBoolean("useExternal", false)
                    if (useExternal && url.isNotBlank()) {
                        val ext = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(Uri.parse(url), "video/*")
                            putExtra("title", obj.optString("title", "StremFlix"))
                        }
                        startActivity(Intent.createChooser(ext, "Play with External Player"))
                        return@runOnUiThread
                    }

                    val headersObj = obj.optJSONObject("headers")
                    val hasProxyHeaders = headersObj != null && headersObj.length() > 0
                    // Start on the chosen stream before the player opens. If it is already being looked up, that carries on
                    if (url.isNotBlank() && !hasProxyHeaders) StreamLinks.prepare(url, AppHttp.media())
                    else StreamLinks.cancelPassive()

                    val intent = Intent(this@MainActivity, PlayerActivity::class.java).apply {
                        putExtra("payload", payloadJson)
                    }
                    PlayerActivity.prefetchedNextPayload = null
                    // Launch PlayerActivity immediately with zero fade-through-black transition delay!
                    playerLauncher.launch(intent)
                    @Suppress("DEPRECATION")
                    overridePendingTransition(0, 0)
                } catch (_: Exception) {
                    webView.post { webView.evaluateJavascript("window.__hideLaunchCurtain && window.__hideLaunchCurtain();", null) }
                }
            }
        }

        @JavascriptInterface
        fun prepareLink(url: String, startSec: Int) = StreamLinks.preparePassive(url, AppHttp.media(), startSec * 1000L)

        @JavascriptInterface
        fun getPendingProgress(): String = PlayerActivity.progressPrefs(this@MainActivity).getString("pending", null) ?: ""

        @JavascriptInterface
        fun clearPendingProgress() = PlayerActivity.progressPrefs(this@MainActivity).edit().remove("pending").apply()

        @JavascriptInterface
        fun setNextEpisodePayload(payloadJson: String) {
            PlayerActivity.prefetchedNextPayload = payloadJson
        }

        @JavascriptInterface
        fun attachSubtitles(itemId: String, subtitlesJson: String) {
            PlayerActivity.deliverAsyncSubtitles(itemId, subtitlesJson)
        }

        @JavascriptInterface
        fun setOutroCandidates(itemId: String, season: Int, episode: Int, candidatesJson: String) {
            PlayerActivity.deliverAsyncOutroCandidates(itemId, season, episode, candidatesJson)
        }

        @JavascriptInterface
        fun deliverEpisodePayload(payloadJson: String) {
            PlayerActivity.deliverSwitchedEpisode(payloadJson)
        }

        @JavascriptInterface
        fun openTrailer(title: String, ytId: String) {
            val safeId = ytId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }
            if (safeId.isBlank()) return
            runOnUiThread {
                try {
                    val dialog = android.app.Dialog(this@MainActivity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                    val tvWeb = WebView(this@MainActivity).apply {
                        setBackgroundColor(Color.BLACK)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.userAgentString = "Mozilla/5.0 (Linux; Android 11; AFTKA) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                        webViewClient = WebViewClient()
                        webChromeClient = WebChromeClient()
                    }
                    val html = """
                        <!DOCTYPE html><html><head><style>
                        html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden}
                        iframe{position:fixed;inset:0;width:100%;height:100%;border:0}
                        </style></head><body>
                        <iframe src="https://www.youtube-nocookie.com/embed/$safeId?autoplay=1&playsinline=1&rel=0&modestbranding=1&origin=https://www.youtube-nocookie.com"
                          allow="autoplay; encrypted-media; fullscreen" referrerpolicy="strict-origin-when-cross-origin" allowfullscreen></iframe>
                        </body></html>
                    """.trimIndent()
                    tvWeb.loadDataWithBaseURL("https://www.youtube-nocookie.com", html, "text/html", "utf-8", null)
                    dialog.setContentView(tvWeb)
                    dialog.setOnDismissListener {
                        try { tvWeb.loadUrl("about:blank"); tvWeb.destroy() } catch (_: Exception) {}
                    }
                    dialog.show()
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$safeId")))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW && ::webView.isInitialized) {
            // Only clear WebView RAM cache under real memory pressure (not on every PlayerActivity launch)
            webView.clearCache(false)
        }
    }

    override fun onDestroy() {
        if (activeWebView?.get() === webView) activeWebView = null
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }
}
