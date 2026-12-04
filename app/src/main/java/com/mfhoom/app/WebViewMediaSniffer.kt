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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class SniffedMediaStreams(
    val combinedUrl: String? = null,
    val videoUrl: String? = null,
    val audioUrl: String? = null
) {
    val hasAny: Boolean
        get() = combinedUrl != null || videoUrl != null || audioUrl != null
}

/**
 * Methods 4 & 5 of the VPN/Proxy Resilient Extraction Waterfall:
 * - Method 4: Headless WebView Dual-Stream Media Sniffer (auto-plays m.youtube.com, captures video + audio googlevideo URLs)
 * - Method 5: Native OkHttp Downloader (HTTP/2 + HTTP/1.1, system/InetAddress DNS, Optional Proxy, Content-Type & magic-byte validation)
 */
object WebViewMediaSniffer {

    private const val MIN_VIDEO_BYTES = 150L * 1024L
    private const val MIN_AUDIO_BYTES = 20L * 1024L

    fun extractYoutubeVideoId(url: String): String? {
        val m = Regex("(?:v=|/shorts/|youtu\\.be/|/embed/|/live/)([A-Za-z0-9_-]{11})").find(url.trim())
        return m?.groupValues?.getOrNull(1)
    }

    suspend fun sniffMediaUrl(
        context: Context,
        pageUrl: String,
        isAudio: Boolean = false,
        timeoutMs: Long = 22_000L
    ): String? {
        val streams = sniffDualMediaStreams(context, pageUrl, isAudio = isAudio, timeoutMs = timeoutMs)
        return if (isAudio) {
            streams.audioUrl ?: streams.combinedUrl
        } else {
            streams.combinedUrl ?: streams.videoUrl
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sniffDualMediaStreams(
        context: Context,
        pageUrl: String,
        isAudio: Boolean = false,
        timeoutMs: Long = 22_000L
    ): SniffedMediaStreams {
        val deferred = CompletableDeferred<SniffedMediaStreams>()
        val mainHandler = Handler(Looper.getMainLooper())
        var webView: WebView? = null

        val combinedCandidate = AtomicReference<String?>(null)
        val videoCandidate = AtomicReference<String?>(null)
        val audioCandidate = AtomicReference<String?>(null)
        val partialSettleScheduled = AtomicBoolean(false)

        val ytId = extractYoutubeVideoId(pageUrl)
        val loadTargetUrl = if (ytId != null) {
            "https://m.youtube.com/watch?v=$ytId&autoplay=1"
        } else {
            pageUrl.trim()
        }

        val autoplayJs = """
            (function() {
                try {
                    var btn = document.querySelector('.ytp-large-play-button, button.ytp-play-button, button[aria-label*="Play"], button[aria-label*="تشغيل"]');
                    if (btn) btn.click();
                    var v = document.querySelector('video');
                    if (v) {
                        v.muted = false;
                        var p = v.play();
                        if (p && p.catch) {
                            p.catch(function() { v.muted = true; v.play(); });
                        }
                    }
                } catch (e) {}
            })();
        """.trimIndent()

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
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        try {
                            view?.evaluateJavascript(autoplayJs, null)
                            mainHandler.postDelayed({
                                if (!deferred.isCompleted) {
                                    try { view?.evaluateJavascript(autoplayJs, null) } catch (_: Throwable) {}
                                }
                            }, 1_600L)
                        } catch (_: Throwable) {}
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val rawUrl = request?.url?.toString() ?: return null
                        if (deferred.isCompleted) return null

                        val lower = rawUrl.lowercase(Locale.US)
                        if (lower.contains("googlevideo.com/videoplayback")) {
                            val stripped = stripGoogleVideoRangeParams(rawUrl)
                            val isCombinedItag = Regex("[?&]itag=(18|22)(?:&|$)").containsMatchIn(lower)
                            val isVideoMime = lower.contains("mime=video")
                            val isMp4Video = lower.contains("mime=video%2fmp4") || lower.contains("mime=video/mp4")
                            val isAudioMime = lower.contains("mime=audio") || Regex("[?&]itag=(140|139|251)(?:&|$)").containsMatchIn(lower)
                            val isMp4Audio = lower.contains("mime=audio%2fmp4") || lower.contains("mime=audio/mp4") || Regex("[?&]itag=(140|139)(?:&|$)").containsMatchIn(lower)

                            if (isCombinedItag) {
                                combinedCandidate.set(stripped)
                                if (!isAudio) {
                                    deferred.complete(SniffedMediaStreams(combinedUrl = stripped))
                                    return null
                                }
                            }

                            if (isVideoMime) {
                                if (videoCandidate.get() == null || isMp4Video) {
                                    videoCandidate.set(stripped)
                                }
                            }

                            if (isAudioMime) {
                                if (audioCandidate.get() == null || isMp4Audio) {
                                    audioCandidate.set(stripped)
                                }
                            }

                            val curAudio = audioCandidate.get()
                            val curVideo = videoCandidate.get()
                            val curCombined = combinedCandidate.get()

                            if (isAudio && curAudio != null) {
                                deferred.complete(SniffedMediaStreams(audioUrl = curAudio))
                                return null
                            }

                            if (!isAudio && curVideo != null && curAudio != null) {
                                deferred.complete(
                                    SniffedMediaStreams(
                                        combinedUrl = curCombined,
                                        videoUrl = curVideo,
                                        audioUrl = curAudio
                                    )
                                )
                                return null
                            }

                            if (!isAudio && curVideo != null && partialSettleScheduled.compareAndSet(false, true)) {
                                mainHandler.postDelayed({
                                    if (!deferred.isCompleted) {
                                        deferred.complete(
                                            SniffedMediaStreams(
                                                combinedUrl = combinedCandidate.get(),
                                                videoUrl = videoCandidate.get(),
                                                audioUrl = audioCandidate.get()
                                            )
                                        )
                                    }
                                }, 4_000L)
                            }
                            return null
                        }

                        if (looksLikeDirectMediaStream(lower, isAudio)) {
                            combinedCandidate.set(rawUrl)
                            deferred.complete(SniffedMediaStreams(combinedUrl = rawUrl))
                        }
                        return null
                    }
                }
                wv.loadUrl(loadTargetUrl)
            } catch (_: Throwable) {
                if (!deferred.isCompleted) deferred.complete(SniffedMediaStreams())
            }
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: SniffedMediaStreams(
                combinedUrl = combinedCandidate.get(),
                videoUrl = videoCandidate.get(),
                audioUrl = audioCandidate.get()
            )
        mainHandler.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Throwable) {}
        }
        return result
    }

    /**
     * Strip chunk byte-range parameters from captured googlevideo.com/videoplayback URLs
     * so OkHttp fetches the complete stream instead of a single ~695 KB segment.
     */
    fun stripGoogleVideoRangeParams(url: String): String {
        var cleaned = url
            .replace(Regex("&range=[^&]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("&rn=[^&]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("&rbuf=[^&]*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\?range=[^&]*&", RegexOption.IGNORE_CASE), "?")
            .replace(Regex("\\?rn=[^&]*&", RegexOption.IGNORE_CASE), "?")
            .replace(Regex("\\?rbuf=[^&]*&", RegexOption.IGNORE_CASE), "?")
        if (cleaned.endsWith("?") || cleaned.endsWith("&")) {
            cleaned = cleaned.dropLast(1)
        }
        return cleaned
    }

    private fun looksLikeDirectMediaStream(lowerUrl: String, isAudio: Boolean): Boolean {
        if (isAudio) {
            return lowerUrl.contains(".m4a") || lowerUrl.contains(".mp3")
        }
        return lowerUrl.contains(".mp4") || lowerUrl.contains(".webm") || lowerUrl.contains(".m4a") || lowerUrl.contains(".mp3")
    }

    fun isRejectedContentType(contentType: String?): Boolean {
        val ct = contentType?.lowercase(Locale.US) ?: return false
        return ct.contains("text/html") ||
            ct.contains("text/plain") ||
            ct.contains("application/json") ||
            ct.contains("application/xhtml+xml")
    }

    fun isValidMediaFile(file: File, isVideo: Boolean, isAudio: Boolean): Boolean {
        if (!file.exists() || !file.isFile) return false
        val len = file.length()
        val minBytes = when {
            isAudio -> MIN_AUDIO_BYTES
            isVideo -> MIN_VIDEO_BYTES
            else -> 1024L
        }
        if (len <= minBytes) return false

        return try {
            val head = ByteArray(64)
            val readCount = FileInputStream(file).use { it.read(head) }
            if (readCount <= 4) return false

            val preview = String(head, 0, readCount, Charsets.UTF_8).trimStart().lowercase(Locale.US)
            if (preview.startsWith("<!doctype") ||
                preview.startsWith("<html") ||
                preview.startsWith("<?xml") ||
                preview.startsWith("{")
            ) {
                return false
            }

            val ext = file.extension.lowercase(Locale.US)
            if (ext == "mp4" || ext == "m4a" || ext == "mov" || ext == "3gp") {
                val limit = minOf(readCount, 32)
                var hasFtyp = false
                for (i in 0..(limit - 4)) {
                    if (head[i] == 'f'.code.toByte() &&
                        head[i + 1] == 't'.code.toByte() &&
                        head[i + 2] == 'y'.code.toByte() &&
                        head[i + 3] == 'p'.code.toByte()
                    ) {
                        hasFtyp = true
                        break
                    }
                }
                if (!hasFtyp) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun downloadDirectWithOkHttp(
        directUrl: String,
        destFile: File,
        proxyUrl: String? = null,
        isVideo: Boolean = true,
        isAudio: Boolean = false,
        onProgress: (percent: Int) -> Unit
    ): Boolean {
        val normalizedUrl = if (directUrl.contains("googlevideo.com/videoplayback", ignoreCase = true)) {
            stripGoogleVideoRangeParams(directUrl)
        } else {
            directUrl
        }

        return try {
            val client = buildResilientOkHttpClient(proxyUrl)
            val req = Request.Builder()
                .url(normalizedUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                )
                .header("Referer", "https://www.youtube.com/")
                .build()
            val resp = client.newCall(req).execute()
            val contentType = resp.header("Content-Type")
            if (!resp.isSuccessful || isRejectedContentType(contentType)) {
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

            if (!isValidMediaFile(destFile, isVideo = isVideo, isAudio = isAudio)) {
                destFile.delete()
                return false
            }
            true
        } catch (_: Throwable) {
            destFile.delete()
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
