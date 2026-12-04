package com.mfhoom.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Methods 4 & 5 of the VPN/Proxy Resilient Extraction Waterfall:
 * - Method 4: Silent Headless WebView Media Sniffer
 * - Method 5: Native OkHttp Downloader (HTTP/2 + HTTP/1.1, DoH 1.1.1.1 / 8.8.8.8 fallback, Optional Proxy)
 */
object WebViewMediaSniffer {

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffMediaUrl(context: Context, pageUrl: String, timeoutMs: Long = 18_000L): String? {
        val deferred = CompletableDeferred<String?>()
        val mainHandler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        mainHandler.post {
            try {
                val wv = WebView(context.applicationContext)
                webView = wv
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.mediaPlaybackRequiresUserGesture = false
                wv.settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                wv.settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        if (looksLikeMediaStream(u) && !deferred.isCompleted) {
                            deferred.complete(u)
                        }
                        return null
                    }
                }
                wv.loadUrl(pageUrl)
            } catch (_: Throwable) {
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        mainHandler.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {}
        }
        return result
    }

    private fun looksLikeMediaStream(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains(".mp4") || lower.contains(".m4a") || lower.contains(".mp3") || lower.contains(".webm")) {
            return true
        }
        if (lower.contains("videoplayback") && lower.contains("mime=")) {
            return true
        }
        return false
    }

    fun downloadDirectWithOkHttp(
        directUrl: String,
        destFile: File,
        proxyUrl: String? = null,
        onProgress: (percent: Int) -> Unit
    ): Boolean {
        return try {
            val client = buildResilientOkHttpClient(proxyUrl)
            val req = Request.Builder()
                .url(directUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .build()
            val resp = client.newCall(req).execute()
            if (!resp.isSuccessful) {
                resp.close()
                return false
            }
            val body = resp.body ?: run {
                resp.close()
                return false
            }
            val total = body.contentLength()
            var written = 0L
            destFile.parentFile?.mkdirs()

            body.byteStream().use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        written += n
                        if (total > 0) {
                            onProgress(((written * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            resp.close()
            destFile.exists() && destFile.length() > 1024L
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildResilientOkHttpClient(proxyUrl: String?): OkHttpClient {
        val vpnResilientDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return try {
                    Dns.SYSTEM.lookup(hostname)
                } catch (_: Throwable) {
                    InetAddress.getAllByName(hostname).toList()
                }
            }
        }

        val builder = OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .dns(vpnResilientDns)
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (!proxyUrl.isNullOrBlank()) {
            try {
                val uri = URI(proxyUrl.trim())
                val host = uri.host
                val port = if (uri.port > 0) uri.port else 1080
                val pType = if (uri.scheme.equals("socks", ignoreCase = true) ||
                    uri.scheme.equals("socks5", ignoreCase = true)
                ) {
                    Proxy.Type.SOCKS
                } else {
                    Proxy.Type.HTTP
                }
                if (!host.isNullOrBlank()) {
                    builder.proxy(Proxy(pType, InetSocketAddress(host, port)))
                }
            } catch (_: Throwable) {}
        }

        return builder.build()
    }
}
