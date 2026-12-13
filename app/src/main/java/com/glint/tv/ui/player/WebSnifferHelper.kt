package com.glint.tv.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight hidden WebView video-stream sniffer for spiders that return parse=1 / jx=1 HTML URLs.
 * - Uses an AtomicInteger generation token so cancel() or a new sniff() strictly invalidates in-flight callbacks.
 * - Holds applicationContext only (never leaks Activity).
 * - Inspects URL path (not query string) and ignores main-frame HTML parser URLs so `?url=...m3u8` never false-positives.
 */
class WebSnifferHelper(context: Context) {

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)
    private var webView: WebView? = null
    private var timeoutRunnable: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(
        pageUrl: String,
        timeoutMs: Long = 12_000L,
        onResult: (videoUrl: String?, headers: Map<String, String>) -> Unit
    ) {
        val myGen = generation.incrementAndGet()
        mainHandler.post {
            if (generation.get() != myGen) return@post
            destroyCurrentWebView()
            try {
                val wv = WebView(appContext)
                webView = wv
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                    setSupportMultipleWindows(false)
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    blockNetworkImage = true
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val target = request?.url?.toString().orEmpty()
                        return !com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(target)
                    }

                    @Deprecated("Deprecated in Java")
                    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        return !com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(url.orEmpty())
                    }

                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                        val url = error?.url?.takeIf { it.isNotBlank() } ?: view?.url.orEmpty()
                        if (com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(url)) {
                            handler?.proceed()
                        } else {
                            handler?.cancel()
                        }
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        if (generation.get() != myGen) return emptyResponse()
                        val url = request?.url?.toString().orEmpty()
                        if (url.isNotEmpty() && !com.glint.tv.core.net.TlsCompat.isSafePublicHttpUrl(url)) {
                            return emptyResponse()
                        }
                        if (request?.isForMainFrame == true) return null
                        if (isBlockedStaticAsset(url)) {
                            return emptyResponse()
                        }
                        if (isSniffedMediaUrl(url) && generation.compareAndSet(myGen, myGen + 1)) {
                            val hdrs = LinkedHashMap<String, String>()
                            request?.requestHeaders?.forEach { (k, v) ->
                                if (!k.equals("Host", ignoreCase = true)) hdrs[k] = v
                            }
                            runCatching { CookieManager.getInstance().getCookie(url) }
                                .getOrNull()
                                ?.takeIf { it.isNotBlank() }
                                ?.let { cookie ->
                                    if (hdrs.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                                        hdrs["Cookie"] = cookie
                                    }
                                }
                            mainHandler.post sniffDone@{
                                if (generation.get() != myGen + 1) return@sniffDone
                                destroyCurrentWebView()
                                onResult(url, hdrs)
                            }
                            return emptyResponse()
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }
                val r = Runnable {
                    if (generation.compareAndSet(myGen, myGen + 1)) {
                        destroyCurrentWebView()
                        onResult(null, emptyMap())
                    }
                }
                timeoutRunnable = r
                mainHandler.postDelayed(r, timeoutMs)
                wv.loadUrl(pageUrl)
            } catch (_: Throwable) {
                if (generation.compareAndSet(myGen, myGen + 1)) {
                    destroyCurrentWebView()
                    onResult(null, emptyMap())
                }
            }
        }
    }

    fun cancel() {
        generation.incrementAndGet()
        mainHandler.post {
            destroyCurrentWebView()
        }
    }

    private fun destroyCurrentWebView() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        webView?.let { wv ->
            runCatching {
                wv.webViewClient = WebViewClient()
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.destroy()
            }
        }
        webView = null
    }

    companion object {
        private val REJECTED_EXTS = arrayOf(
            ".html", ".htm", ".php", ".jsp", ".asp", ".aspx",
            ".js", ".css", ".json", ".xml", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2"
        )
        private val BLOCKED_STATIC_EXTS = arrayOf(
            ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2", ".ttf", ".eot", ".otf"
        )

        private fun emptyResponse(): WebResourceResponse =
            WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))

        fun isBlockedStaticAsset(url: String): Boolean {
            val path = url.lowercase().substringBefore('?').substringBefore('#')
            return BLOCKED_STATIC_EXTS.any { path.endsWith(it) }
        }

        fun isSniffedMediaUrl(url: String): Boolean {
            val lower = url.lowercase()
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
            if (lower.startsWith("http://127.0.0.1:") || lower.startsWith("http://localhost:")) return false
            val withoutQuery = lower.substringBefore('?').substringBefore('#')
            val afterScheme = withoutQuery.substringAfter("://", "")
            val slashIdx = afterScheme.indexOf('/')
            val path = if (slashIdx >= 0) afterScheme.substring(slashIdx) else ""
            if (REJECTED_EXTS.any { path.endsWith(it) }) return false
            if (path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".flv") || path.endsWith(".mpd") || path.contains(".m3u8/")) {
                return true
            }
            return path.contains("/hls/") && path.contains("index")
        }
    }
}
