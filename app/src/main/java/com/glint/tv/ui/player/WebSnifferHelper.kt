package com.glint.tv.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight hidden WebView video-stream sniffer for spiders that return parse=1 / jx=1 HTML URLs.
 */
class WebSnifferHelper(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var timeoutRunnable: Runnable? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun sniff(
        pageUrl: String,
        timeoutMs: Long = 12_000L,
        onResult: (videoUrl: String?, headers: Map<String, String>) -> Unit
    ) {
        cancel()
        mainHandler.post {
            val done = AtomicBoolean(false)
            try {
                val wv = WebView(context.applicationContext)
                webView = wv
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    blockNetworkImage = true
                }
                wv.webViewClient = object : WebViewClient() {
                    @SuppressLint("WebViewClientOnReceivedSslError")
                    override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                        handler?.proceed()
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val url = request?.url?.toString().orEmpty()
                        if (isSniffedMediaUrl(url) && done.compareAndSet(false, true)) {
                            val hdrs = request?.requestHeaders.orEmpty()
                            mainHandler.post {
                                cancel()
                                onResult(url, hdrs)
                            }
                        }
                        return super.shouldInterceptRequest(view, request)
                    }
                }
                timeoutRunnable = Runnable {
                    if (done.compareAndSet(false, true)) {
                        cancel()
                        onResult(null, emptyMap())
                    }
                }
                mainHandler.postDelayed(timeoutRunnable!!, timeoutMs)
                wv.loadUrl(pageUrl)
            } catch (_: Throwable) {
                if (done.compareAndSet(false, true)) {
                    cancel()
                    onResult(null, emptyMap())
                }
            }
        }
    }

    fun cancel() {
        mainHandler.post {
            timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            timeoutRunnable = null
            webView?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            webView = null
        }
    }

    private fun isSniffedMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains(".js") || lower.contains(".css") || lower.contains(".png") || lower.contains(".jpg") || lower.contains(".webp")) {
            return false
        }
        return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".flv") || lower.contains(".mpd")
    }
}
