package com.mfhoom.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class DownloadProgress(
    val isRunning: Boolean,
    val title: String,
    val message: String,
    val isSuccess: Boolean,
    val isVideo: Boolean,
    val filePath: String? = null,
    val percent: Int = 0,
    val speed: String = "",
    val eta: String = ""
)

class DownloadForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "mfhoom_downloads_channel"
        const val NOTIFICATION_ID = 2001

        const val ACTION_CANCEL        = "com.mfhoom.app.ACTION_CANCEL_DOWNLOAD"
        const val EXTRA_URL            = "extra_url"
        const val EXTRA_IS_VIDEO       = "extra_is_video"
        const val EXTRA_QUALITY        = "extra_quality"
        const val EXTRA_LANGUAGE       = "extra_language"
        const val EXTRA_IMAGE_FORMAT   = "extra_image_format"
        const val EXTRA_DOWNLOAD_ALL   = "extra_download_all"
        const val EXTRA_COOKIES_PATH   = "extra_cookies_path"
        const val EXTRA_TARGET_DIR     = "extra_target_dir"
        const val EXTRA_PROXY_URL      = "extra_proxy_url"

        private val _downloadState = MutableStateFlow<DownloadProgress?>(null)
        val downloadState: StateFlow<DownloadProgress?> = _downloadState

        fun startDownload(
            context: Context,
            url: String,
            isVideo: Boolean,
            quality: String,
            language: String,
            imageFormat: String,
            downloadAll: Boolean,
            cookiesPath: String?,
            targetDir: String,
            proxyUrl: String? = null
        ) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_IS_VIDEO, isVideo)
                putExtra(EXTRA_QUALITY, quality)
                putExtra(EXTRA_LANGUAGE, language)
                putExtra(EXTRA_IMAGE_FORMAT, imageFormat)
                putExtra(EXTRA_DOWNLOAD_ALL, downloadAll)
                putExtra(EXTRA_COOKIES_PATH, cookiesPath)
                putExtra(EXTRA_TARGET_DIR, targetDir)
                putExtra(EXTRA_PROXY_URL, proxyUrl ?: "")
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Throwable) {}
        }

        fun cancelDownload(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private lateinit var notificationManager: NotificationManager
    private var activeJob: Job? = null
    @Volatile
    private var cancelRequested = false

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_CANCEL) {
            cancelRequested = true
            serviceScope.launch {
                try {
                    if (Python.isStarted()) {
                        Python.getInstance().getModule("mfhoom_core").callAttr("request_cancel_download")
                    }
                } catch (_: Throwable) {}
                _downloadState.value = DownloadProgress(
                    isRunning = false,
                    title = "تم الإلغاء",
                    message = "🛑 تم إلغاء التحميل بواسطة المستخدم",
                    isSuccess = false,
                    isVideo = true
                )
                notificationManager.notify(NOTIFICATION_ID, buildNotification("🛑 تم إلغاء التحميل", false, 0))
                delay(1000)
                stopForeground(false)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        cancelRequested = false
        val url          = intent.getStringExtra(EXTRA_URL) ?: ""
        val isVideo      = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)
        val quality      = intent.getStringExtra(EXTRA_QUALITY) ?: "أفضل جودة (MP4)"
        val language     = intent.getStringExtra(EXTRA_LANGUAGE) ?: "العربية (الافتراضية)"
        val imageFormat  = intent.getStringExtra(EXTRA_IMAGE_FORMAT) ?: "jpg"
        val downloadAll  = intent.getBooleanExtra(EXTRA_DOWNLOAD_ALL, true)
        val cookiesPath  = intent.getStringExtra(EXTRA_COOKIES_PATH)
        val proxyUrl     = intent.getStringExtra(EXTRA_PROXY_URL)?.trim()?.takeIf { it.isNotBlank() }

        if (url.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }

        // Zero-Permission Staging Folder in cacheDir (NEVER writes .part directly into public storage!)
        val stageDir = File(cacheDir, "mfhoom_stage").apply {
            deleteRecursively()
            mkdirs()
        }

        startForeground(NOTIFICATION_ID, buildNotification("⏳ جاري بدء التحميل...", true, 0))

        _downloadState.value = DownloadProgress(
            isRunning = true,
            title = if (isVideo) "تحميل وسائط" else "تحميل صور",
            message = "⏳ جاري الاتصال واستخراج الرابط (مقاوم للـ VPN)...",
            isSuccess = false,
            isVideo = isVideo,
            percent = 0,
            speed = "...",
            eta = "--"
        )

        activeJob?.cancel()
        activeJob = serviceScope.launch {
            val progressPoller = launch {
                while (isActive) {
                    delay(700)
                    try {
                        if (Python.isStarted()) {
                            val jsonStr = Python.getInstance()
                                .getModule("mfhoom_core")
                                .callAttr("get_download_progress_json")
                                .toString()
                            val obj = JSONObject(jsonStr)
                            val pct = obj.optInt("percent", 0)
                            val speed = obj.optString("speed", "")
                            val eta = obj.optString("eta", "")
                            val status = obj.optString("status", "")
                            if (status == "downloading") {
                                _downloadState.value = DownloadProgress(
                                    isRunning = true,
                                    title = if (isVideo) "جاري التحميل..." else "جاري تحميل الصور...",
                                    message = "⬇️ $pct% • السرعة: $speed • المتبقي: $eta",
                                    isSuccess = false,
                                    isVideo = isVideo,
                                    percent = pct,
                                    speed = speed,
                                    eta = eta
                                )
                                notificationManager.notify(
                                    NOTIFICATION_ID,
                                    buildNotification("⬇️ $pct% ($speed)", true, pct)
                                )
                            }
                        }
                    } catch (_: Throwable) {}
                }
            }

            try {
                if (!Python.isStarted()) {
                    delay(800)
                }
                val py  = Python.getInstance()
                val mod = py.getModule("mfhoom_core")

                // Methods 1-3: yt-dlp (VPN hardened) -> Cobalt -> Direct HTML/OG Scraper
                var rawResult = if (isVideo) {
                    mod.callAttr(
                        "download_media_android",
                        url,
                        quality,
                        language,
                        stageDir.absolutePath,
                        cookiesPath ?: "",
                        proxyUrl ?: ""
                    ).toString()
                } else {
                    mod.callAttr(
                        "download_image_android",
                        url,
                        stageDir.absolutePath,
                        imageFormat,
                        downloadAll,
                        cookiesPath ?: "",
                        proxyUrl ?: ""
                    ).toString()
                }

                // Handle JSON status responses from mfhoom_core (needs_mux / needs_webview_sniffer)
                var snifferTargetUrl = url
                var snifferTitle = ""
                if (rawResult.trimStart().startsWith("{")) {
                    try {
                        val json = JSONObject(rawResult)
                        when (json.optString("status")) {
                            "needs_webview_sniffer" -> {
                                snifferTargetUrl = json.optString("url", url).ifBlank { url }
                                snifferTitle = json.optString("title", "")
                                rawResult = "SNIFF_FALLBACK"
                            }
                            "needs_mux" -> {
                                val vPath = json.optString("video_path", "")
                                val aPath = json.optString("audio_path", "")
                                val outPath = json.optString("output_path", "")
                                val muxTitle = json.optString("title", "video").ifBlank { "video" }

                                _downloadState.value = DownloadProgress(
                                    isRunning = true,
                                    title = muxTitle,
                                    message = "⏳ جاري دمج الصوت والصورة...",
                                    isSuccess = false,
                                    isVideo = isVideo,
                                    percent = 96,
                                    speed = "MediaMuxer",
                                    eta = "2s"
                                )
                                notificationManager.notify(
                                    NOTIFICATION_ID,
                                    buildNotification("⏳ جاري دمج الصوت والصورة...", true, 96)
                                )

                                val muxOk = MediaMuxerHelper.muxVideoAndAudio(vPath, aPath, outPath)
                                rawResult = if (muxOk) {
                                    "OK: تم تحميل ودمج «$muxTitle»|$muxTitle|$outPath|${stageDir.absolutePath}"
                                } else {
                                    try { File(vPath).delete() } catch (_: Throwable) {}
                                    try { File(aPath).delete() } catch (_: Throwable) {}
                                    "SNIFF_FALLBACK"
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                }

                // Methods 4 & 5: Headless WebView Dual-Stream Sniffer + OkHttp + MediaMuxer
                if (!rawResult.startsWith("OK") && !cancelRequested) {
                    _downloadState.value = _downloadState.value?.copy(
                        message = "🛰️ جاري استخراج البث المباشر (WebView Sniffer + OkHttp)..."
                    )
                    val isAudio = isVideo && (quality.contains("صوت") || quality.contains("MP3", ignoreCase = true))
                    val streams = WebViewMediaSniffer.sniffDualMediaStreams(
                        context = applicationContext,
                        pageUrl = snifferTargetUrl,
                        isAudio = isAudio
                    )

                    val cleanTitle = snifferTitle
                        .replace(Regex("[#<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
                        .ifBlank { "mfhoom_${System.currentTimeMillis()}" }

                    if (!isAudio && streams.combinedUrl == null && streams.videoUrl != null && streams.audioUrl != null) {
                        val vStage = File(stageDir, "${cleanTitle}_wv_v.mp4")
                        val aStage = File(stageDir, "${cleanTitle}_wv_a.m4a")
                        val vOk = WebViewMediaSniffer.downloadDirectWithOkHttp(
                            directUrl = streams.videoUrl,
                            destFile = vStage,
                            proxyUrl = proxyUrl,
                            isVideo = true,
                            isAudio = false
                        ) { pct ->
                            val scaled = (pct * 75) / 100
                            _downloadState.value = DownloadProgress(
                                isRunning = true,
                                title = "جاري تحميل مسار الفيديو...",
                                message = "⬇️ $scaled% عبر WebView + OkHttp",
                                isSuccess = false,
                                isVideo = true,
                                percent = scaled,
                                speed = "OkHttp",
                                eta = "--"
                            )
                        }
                        val aOk = if (vOk && !cancelRequested) {
                            WebViewMediaSniffer.downloadDirectWithOkHttp(
                                directUrl = streams.audioUrl,
                                destFile = aStage,
                                proxyUrl = proxyUrl,
                                isVideo = true,
                                isAudio = true
                            ) { pct ->
                                val scaled = 75 + ((pct * 20) / 100)
                                _downloadState.value = DownloadProgress(
                                    isRunning = true,
                                    title = "جاري تحميل مسار الصوت...",
                                    message = "⬇️ $scaled% عبر WebView + OkHttp",
                                    isSuccess = false,
                                    isVideo = true,
                                    percent = scaled,
                                    speed = "OkHttp",
                                    eta = "--"
                                )
                            }
                        } else false

                        if (vOk && aOk) {
                            val muxOut = File(stageDir, "$cleanTitle.mp4")
                            _downloadState.value = DownloadProgress(
                                isRunning = true,
                                title = cleanTitle,
                                message = "⏳ جاري دمج الصوت والصورة...",
                                isSuccess = false,
                                isVideo = true,
                                percent = 97,
                                speed = "MediaMuxer",
                                eta = "2s"
                            )
                            notificationManager.notify(
                                NOTIFICATION_ID,
                                buildNotification("⏳ جاري دمج الصوت والصورة...", true, 97)
                            )
                            val muxSuccess = MediaMuxerHelper.muxVideoAndAudio(
                                vStage.absolutePath,
                                aStage.absolutePath,
                                muxOut.absolutePath
                            )
                            if (muxSuccess) {
                                rawResult = "OK: تم تحميل ودمج «$cleanTitle»|$cleanTitle|${muxOut.absolutePath}|${stageDir.absolutePath}"
                            } else if (vStage.exists() && vStage.length() > 150L * 1024L) {
                                try { aStage.delete() } catch (_: Throwable) {}
                                rawResult = "OK: تم تحميل «$cleanTitle»|$cleanTitle|${vStage.absolutePath}|${stageDir.absolutePath}"
                            } else {
                                try { vStage.delete() } catch (_: Throwable) {}
                                try { aStage.delete() } catch (_: Throwable) {}
                            }
                        } else {
                            try { vStage.delete() } catch (_: Throwable) {}
                            try { aStage.delete() } catch (_: Throwable) {}
                        }
                    }

                    if (!rawResult.startsWith("OK") && !cancelRequested) {
                        val singleTarget = when {
                            isAudio -> streams.audioUrl ?: streams.combinedUrl
                            streams.combinedUrl != null -> streams.combinedUrl
                            streams.videoUrl != null -> streams.videoUrl
                            !isRawWebpageUrl(snifferTargetUrl) -> snifferTargetUrl
                            else -> null
                        }

                        if (singleTarget != null) {
                            val fallbackExt = when {
                                !isVideo -> if (imageFormat == "original") "jpg" else imageFormat
                                isAudio -> "m4a"
                                else -> "mp4"
                            }
                            val stageDest = File(stageDir, "$cleanTitle.$fallbackExt")
                            val okHttpSuccess = WebViewMediaSniffer.downloadDirectWithOkHttp(
                                directUrl = singleTarget,
                                destFile = stageDest,
                                proxyUrl = proxyUrl,
                                isVideo = isVideo,
                                isAudio = isAudio
                            ) { pct ->
                                _downloadState.value = DownloadProgress(
                                    isRunning = true,
                                    title = "جاري التحميل (OkHttp)...",
                                    message = "⬇️ $pct% عبر قناة الاتصال المباشر",
                                    isSuccess = false,
                                    isVideo = isVideo,
                                    percent = pct,
                                    speed = "OkHttp",
                                    eta = "--"
                                )
                            }
                            if (okHttpSuccess) {
                                rawResult = "OK: تم تحميل «$cleanTitle» (OkHttp)|$cleanTitle|${stageDest.absolutePath}|${stageDir.absolutePath}"
                            }
                        }
                    }

                    if (!rawResult.startsWith("OK")) {
                        if (!rawResult.startsWith("ERROR") || rawResult.contains("Requested format is not available", ignoreCase = true)) {
                            rawResult = "ERROR: تعذر استخراج بث الفيديو حالياً — تأكد من تسجيل الدخول في حسابات جوجل (cookies.txt) أو جرّب تبديل خادم VPN"
                        }
                    }
                }

                progressPoller.cancel()
                handleDownloadResult(rawResult, isVideo, quality, stageDir, url)
            } catch (e: Throwable) {
                progressPoller.cancel()
                val errorMsg = "❌ خطأ أثناء التحميل: ${e.message}"
                _downloadState.value = DownloadProgress(
                    isRunning = false,
                    title = "فشل التحميل",
                    message = errorMsg,
                    isSuccess = false,
                    isVideo = isVideo
                )
                HistoryManager.addHistoryItem(
                    applicationContext,
                    HistoryItem(
                        title = url.take(60),
                        filePath = "",
                        isVideo = isVideo,
                        source = "YouTube / Web",
                        status = "Failed"
                    )
                )
                notificationManager.notify(NOTIFICATION_ID, buildNotification(errorMsg, false, 0))
            } finally {
                try { stageDir.deleteRecursively() } catch (_: Throwable) {}
                delay(1500)
                stopForeground(false)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun isRawWebpageUrl(url: String): Boolean {
        val lower = url.lowercase()
        val looksLikePlatformPage = lower.contains("youtube.com/watch") ||
            lower.contains("youtu.be/") ||
            lower.contains("youtube.com/shorts") ||
            lower.contains("tiktok.com/") ||
            lower.contains("instagram.com/")
        if (looksLikePlatformPage) return true

        val cleanPath = lower.substringBefore("?").substringBefore("#")
        val hasDirectMediaExt = cleanPath.endsWith(".mp4") ||
            cleanPath.endsWith(".m4a") ||
            cleanPath.endsWith(".mp3") ||
            cleanPath.endsWith(".webm") ||
            cleanPath.endsWith(".jpg") ||
            cleanPath.endsWith(".jpeg") ||
            cleanPath.endsWith(".png") ||
            cleanPath.endsWith(".webp")
        return !hasDirectMediaExt && !lower.contains("googlevideo.com/videoplayback")
    }

    private fun handleDownloadResult(
        rawResult: String,
        isVideo: Boolean,
        quality: String,
        stageDir: File,
        url: String
    ) {
        val isOk = rawResult.startsWith("OK")
        if (isOk) {
            val parts = rawResult.split("|")
            val userMsg = parts[0]
            val title   = if (parts.size > 1 && parts[1].isNotBlank()) parts[1] else (if (isVideo) "وسائط محملة" else "صورة محملة")
            val stagedPath = if (parts.size > 2 && parts[2].isNotBlank()) parts[2] else findLatestFile(stageDir.absolutePath)
            val stagedFile = File(stagedPath)

            val isAudio = isVideo && (quality.contains("صوت") || quality.contains("MP3", ignoreCase = true))
            val isValidFile = stagedFile.exists() && WebViewMediaSniffer.isValidMediaFile(stagedFile, isVideo = isVideo, isAudio = isAudio)

            if (!isValidFile) {
                val badSizeKb = if (stagedFile.exists()) (stagedFile.length() / 1024L) else 0L
                try { stagedFile.delete() } catch (_: Throwable) {}
                val failMsg = "❌ تم رفض الملف الناتج لأنه غير صالح أو غير مكتمل (${badSizeKb} KB) — تأكد من ملف cookies.txt أو جرّب خادم VPN آخر"
                _downloadState.value = DownloadProgress(
                    isRunning = false,
                    title = "فشل التحميل",
                    message = failMsg,
                    isSuccess = false,
                    isVideo = isVideo
                )
                HistoryManager.addHistoryItem(
                    applicationContext,
                    HistoryItem(
                        title = url.take(60),
                        filePath = "",
                        isVideo = isVideo,
                        source = "YouTube / Web",
                        status = "Failed"
                    )
                )
                notificationManager.notify(NOTIFICATION_ID, buildNotification(failMsg, false, 0))
                return
            }

            val exportedPath = exportStagedFileThreeTier(stagedFile, isVideo = isVideo, isAudio = isAudio)

            val finalSize = if (exportedPath.isNotBlank() && !exportedPath.startsWith("content://")) {
                File(exportedPath).length()
            } else {
                stagedFile.length()
            }

            if (exportedPath.isNotBlank()) {
                HistoryManager.addHistoryItem(
                    applicationContext,
                    HistoryItem(
                        title     = title,
                        filePath  = exportedPath,
                        isVideo   = isVideo,
                        timestamp = System.currentTimeMillis(),
                        fileSize  = finalSize,
                        source    = "YouTube / Web",
                        status    = "Success"
                    )
                )
            }

            _downloadState.value = DownloadProgress(
                isRunning = false,
                title = title,
                message = userMsg,
                isSuccess = true,
                isVideo = isVideo,
                filePath = exportedPath,
                percent = 100
            )
            notificationManager.notify(NOTIFICATION_ID, buildNotification("✅ اكتمل: $title", false, 100))
        } else {
            val errorMsg = rawResult
            _downloadState.value = DownloadProgress(
                isRunning = false,
                title = "فشل التحميل",
                message = errorMsg,
                isSuccess = false,
                isVideo = isVideo
            )
            HistoryManager.addHistoryItem(
                applicationContext,
                HistoryItem(
                    title = url.take(60),
                    filePath = "",
                    isVideo = isVideo,
                    source = "YouTube / Web",
                    status = "Failed"
                )
            )
            notificationManager.notify(NOTIFICATION_ID, buildNotification(errorMsg, false, 0))
        }
    }

    /**
     * 3-Tier Zero-Permission Export from cache staging folder:
     * 1) Public MediaStore (Movies/MFHOOM, Music/MFHOOM, Pictures/MFHOOM)
     * 2) App external files dir (getExternalFilesDir)
     * 3) App internal fallback (filesDir/MFHOOM_Saved)
     */
    private fun exportStagedFileThreeTier(stagedFile: File, isVideo: Boolean, isAudio: Boolean): String {
        val cleanName = stagedFile.name.replace(Regex("[#<>:\"/\\\\|?*\\x00-\\x1f]"), "_")
        val mime = when {
            isAudio -> "audio/mpeg"
            isVideo -> "video/mp4"
            cleanName.endsWith(".png", true) -> "image/png"
            cleanName.endsWith(".webp", true) -> "image/webp"
            else -> "image/jpeg"
        }

        // Tier 1: Public MediaStore
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relDir = when {
                    isAudio -> Environment.DIRECTORY_MUSIC + "/MFHOOM"
                    isVideo -> Environment.DIRECTORY_MOVIES + "/MFHOOM"
                    else -> Environment.DIRECTORY_PICTURES + "/MFHOOM"
                }
                val collection = when {
                    isAudio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    else -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(collection, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(stagedFile).use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    contentResolver.update(uri, values, null, null)
                    return uri.toString()
                }
            } else {
                val baseType = when {
                    isAudio -> Environment.DIRECTORY_MUSIC
                    isVideo -> Environment.DIRECTORY_MOVIES
                    else -> Environment.DIRECTORY_PICTURES
                }
                val destDir = File(Environment.getExternalStoragePublicDirectory(baseType), "MFHOOM").apply { mkdirs() }
                val destFile = File(destDir, cleanName)
                stagedFile.copyTo(destFile, overwrite = true)
                MediaScannerConnection.scanFile(applicationContext, arrayOf(destFile.absolutePath), null, null)
                return destFile.absolutePath
            }
        } catch (_: Throwable) {}

        // Tier 2: App External Files Dir
        try {
            val baseType = when {
                isAudio -> Environment.DIRECTORY_MUSIC
                isVideo -> Environment.DIRECTORY_MOVIES
                else -> Environment.DIRECTORY_PICTURES
            }
            val extDir = getExternalFilesDir(baseType)
            if (extDir != null) {
                val destDir = File(extDir, "MFHOOM").apply { mkdirs() }
                val destFile = File(destDir, cleanName)
                stagedFile.copyTo(destFile, overwrite = true)
                return destFile.absolutePath
            }
        } catch (_: Throwable) {}

        // Tier 3: Internal App Fallback
        return try {
            val intDir = File(filesDir, "MFHOOM_Saved").apply { mkdirs() }
            val destFile = File(intDir, cleanName)
            stagedFile.copyTo(destFile, overwrite = true)
            destFile.absolutePath
        } catch (_: Throwable) {
            ""
        }
    }

    private fun findLatestFile(dirPath: String): String {
        return try {
            val dir = File(dirPath)
            if (dir.exists() && dir.isDirectory) {
                val files = dir.listFiles { f -> f.isFile && !f.name.endsWith(".part") }
                files?.maxByOrNull { it.lastModified() }?.absolutePath ?: ""
            } else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun buildNotification(contentText: String, isOngoing: Boolean, percent: Int): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("تحميل مفهوم")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification_mfhoom)
            .setColor(0xFF25D366.toInt())
            .setContentIntent(pendingIntent)
            .setOngoing(isOngoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (isOngoing) {
            builder.setProgress(100, percent, percent == 0)
        } else {
            builder.setProgress(0, 0, false)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.download_channel_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
