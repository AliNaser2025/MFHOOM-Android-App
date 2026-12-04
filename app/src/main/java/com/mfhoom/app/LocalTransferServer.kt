package com.mfhoom.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class ReceivedTransferItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val isFile: Boolean,
    val contentOrPath: String,
    val sender: String,
    val sizeBytes: Long = 0L,
    val timestamp: Long = System.currentTimeMillis()
)

object LocalTransferServer {

    private const val TAG = "LocalTransferServer"
    const val SERVER_PORT = 8765
    private const val CHANNEL_ID = "mfhoom_transfer_channel"

    private var nanoServer: EmbeddedNanoServer? = null
    private var isRunning = false
    private val transferScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    var sharedFile: File? = null

    private var appContext: Context? = null
    private var onMessageReceivedListener: ((sender: String, message: String) -> Unit)? = null
    private var onFileReceivedListener: ((file: File, sender: String) -> Unit)? = null

    private val _recentReceived = MutableStateFlow<List<ReceivedTransferItem>>(emptyList())
    val recentReceived: StateFlow<List<ReceivedTransferItem>> = _recentReceived.asStateFlow()

    fun getRecentReceived(): List<ReceivedTransferItem> = _recentReceived.value

    fun recordReceivedItem(
        title: String,
        isFile: Boolean,
        contentOrPath: String,
        sender: String,
        sizeBytes: Long = 0L
    ) {
        val item = ReceivedTransferItem(
            title = title,
            isFile = isFile,
            contentOrPath = contentOrPath,
            sender = sender,
            sizeBytes = sizeBytes,
            timestamp = System.currentTimeMillis()
        )
        val updated = (listOf(item) + _recentReceived.value).take(5)
        _recentReceived.value = updated
    }

    fun isServerRunning(): Boolean = isRunning

    @Synchronized
    fun start(
        context: Context,
        onMessage: ((sender: String, message: String) -> Unit)? = null,
        onFile: ((file: File, sender: String) -> Unit)? = null
    ) {
        appContext = context.applicationContext
        onMessageReceivedListener = onMessage
        onFileReceivedListener = onFile
        if (isRunning) return

        createNotificationChannel(context)
        try {
            val server = EmbeddedNanoServer(SERVER_PORT)
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            nanoServer = server
            isRunning = true
            Log.i(TAG, "NanoHTTPD LocalTransferServer started on port $SERVER_PORT")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start NanoHTTPD server: ${e.message}")
            isRunning = false
        }
    }

    @Synchronized
    fun stop() {
        isRunning = false
        try {
            nanoServer?.stop()
        } catch (_: Exception) {}
        nanoServer = null
        sharedFile = null
    }

    fun setFileForBroadcast(file: File?) {
        sharedFile = file
    }

    fun getShareUrl(): String {
        val ip = LanDiscoveryManager.getLocalIpAddress()
        val f = sharedFile
        return if (f != null) {
            "http://$ip:$SERVER_PORT/share/${URLEncoder.encode(f.name, "UTF-8")}"
        } else {
            "http://$ip:$SERVER_PORT/share"
        }
    }

    private class EmbeddedNanoServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val method = session.method
            val uri = session.uri ?: "/"
            val headers = session.headers
            val senderIp = session.remoteIpAddress ?: "جهاز مجهول"

            return try {
                when {
                    method == Method.GET && (uri.startsWith("/share") || uri == "/download") -> {
                        serveSharedFile()
                    }
                    method == Method.GET && (uri == "/api/ping" || uri == "/api/status") -> {
                        val name = appContext?.let { IdentityManager.getDeviceName(it) } ?: "MFHOOM Android"
                        val json = JSONObject().apply {
                            put("status", "ok")
                            put("name", name)
                            put("type", "ANDROID")
                        }.toString()
                        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)
                    }
                    method == Method.POST && (uri == "/text" || uri == "/api/text") -> {
                        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                        val body = readStreamString(session.inputStream, contentLength)
                        handleTextReceived(body, senderIp)
                        newFixedLengthResponse(
                            Response.Status.OK,
                            "application/json; charset=utf-8",
                            """{"status":"ok","message":"text received"}"""
                        )
                    }
                    method == Method.POST && (uri == "/upload" || uri == "/api/upload") -> {
                        val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                        val rawFileName = headers["x-file-name"]?.let { URLDecoder.decode(it, "UTF-8") }
                            ?: "received_${System.currentTimeMillis()}.bin"
                        val targetDir = getReceivedDirectory()
                        val targetFile = getUniqueFile(targetDir, rawFileName)

                        var bytesReadTotal = 0L
                        FileOutputStream(targetFile).use { fos ->
                            val buf = ByteArray(65536)
                            var remaining = contentLength
                            while (remaining > 0L) {
                                val toRead = if (remaining > buf.size) buf.size else remaining.toInt()
                                val n = session.inputStream.read(buf, 0, toRead)
                                if (n == -1) break
                                fos.write(buf, 0, n)
                                bytesReadTotal += n
                                remaining -= n
                            }
                        }

                        handleFileReceived(targetFile, bytesReadTotal, senderIp)
                        val json = JSONObject().apply {
                            put("status", "ok")
                            put("filename", targetFile.name)
                            put("size", bytesReadTotal)
                        }.toString()
                        newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", json)
                    }
                    method == Method.GET && uri == "/" -> {
                        serveWebDashboard()
                    }
                    else -> {
                        newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not Found")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling request $uri: ${e.message}")
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "Error: ${e.message}")
            }
        }
    }

    private fun serveSharedFile(): NanoHTTPD.Response {
        val file = sharedFile
        if (file == null || !file.exists()) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND,
                "text/plain; charset=utf-8",
                "لا يوجد ملف مشترك حالياً."
            )
        }
        val fis = FileInputStream(file)
        val safeName = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        val res = NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/octet-stream",
            fis,
            file.length()
        )
        res.addHeader("Content-Disposition", "attachment; filename=\"${file.name}\"; filename*=UTF-8''$safeName")
        return res
    }

    private fun serveWebDashboard(): NanoHTTPD.Response {
        val myName = appContext?.let { IdentityManager.getDeviceName(it) } ?: "MFHOOM Android"
        val shared = sharedFile
        val shareHtml = if (shared != null && shared.exists()) {
            """
            <div class="card shared">
                <span class="badge">📡 وضع غرفة البث نشط</span>
                <h3>${shared.name}</h3>
                <p>الحجم: ${formatSize(shared.length())}</p>
                <a href="/share" class="btn btn-primary" download>⬇️ تحميل الملف الآن</a>
            </div>
            """.trimIndent()
        } else {
            """<p style="color:#9CA3AF;">لا يوجد ملف قيد البث حالياً من هذا الهاتف.</p>"""
        }

        val html = """
        <!DOCTYPE html>
        <html lang="ar" dir="rtl">
        <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>MFHOOM V2 Sync • $myName</title>
            <style>
                body { font-family: system-ui, sans-serif; background: #0B0F14; color: #FFFFFF; padding: 20px; text-align: center; }
                .container { max-width: 520px; margin: auto; background: #121821; padding: 24px; border-radius: 16px; border: 1px solid #1F2937; }
                h1 { font-size: 20px; margin-bottom: 6px; color: #00E676; }
                .card { background: #18202C; padding: 16px; border-radius: 12px; margin: 16px 0; text-align: right; }
                .card.shared { border-left: 4px solid #00E676; }
                .badge { background: #064E3B; color: #00E676; font-size: 11px; padding: 3px 8px; border-radius: 6px; }
                .btn { display: inline-block; padding: 12px 20px; border-radius: 8px; text-decoration: none; font-weight: bold; cursor: pointer; }
                .btn-primary { background: #00E676; color: #06140D; width: 100%; box-sizing: border-box; text-align: center; margin-top: 10px; }
            </style>
        </head>
        <body>
            <div class="container">
                <h1>📱 MFHOOM V2 Sync</h1>
                <p style="color:#9CA3AF; margin-bottom: 20px;">متصل بجهاز: <strong>$myName</strong></p>
                $shareHtml
            </div>
        </body>
        </html>
        """.trimIndent()

        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8", html)
    }

    private fun readStreamString(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var total = 0
        while (total < length) {
            val r = input.read(buf, total, length - total)
            if (r == -1) break
            total += r
        }
        return String(buf, 0, total, Charsets.UTF_8)
    }

    private fun handleTextReceived(body: String, senderIp: String) {
        var textContent = body
        var senderName = senderIp
        try {
            if (body.trim().startsWith("{")) {
                val json = JSONObject(body)
                textContent = json.optString("text", body)
                senderName = json.optString("sender", senderIp)
            }
        } catch (_: Exception) {}

        appContext?.let { ctx ->
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MFHOOM Sync", textContent))
            } catch (_: Exception) {}

            showNotification(
                title = "📋 تم استلام نص من $senderName",
                message = textContent.take(120)
            )
            val dm = ChatRepository.createRoom(ctx, senderName, isGroup = false, peerIp = senderIp)
            ChatRepository.addMessage(
                ctx,
                ChatMessage(
                    roomId = dm.id,
                    channelName = "# محادثة مباشرة",
                    senderId = senderIp,
                    senderName = senderName,
                    text = textContent,
                    mediaType = ChatMessageType.TEXT,
                    isOutgoing = false
                )
            )
        }
        onMessageReceivedListener?.invoke(senderName, textContent)
        recordReceivedItem(
            title = textContent.take(60),
            isFile = false,
            contentOrPath = textContent,
            sender = senderName,
            sizeBytes = textContent.toByteArray(Charsets.UTF_8).size.toLong()
        )
    }

    private fun handleFileReceived(targetFile: File, bytesReadTotal: Long, senderIp: String) {
        val ext = targetFile.extension.lowercase()
        val isVideo = ext in setOf("mp4", "mkv", "webm", "avi", "mov", "mp3", "m4a", "wav")
        appContext?.let { ctx ->
            MediaScannerConnection.scanFile(ctx, arrayOf(targetFile.absolutePath), null, null)
            HistoryManager.addHistoryItem(
                ctx,
                HistoryItem(
                    title = targetFile.name,
                    filePath = targetFile.absolutePath,
                    isVideo = isVideo,
                    fileSize = bytesReadTotal,
                    source = "LAN ($senderIp)",
                    status = "Success"
                )
            )
            showNotification(
                title = "📥 تم استلام ملف: ${targetFile.name}",
                message = "من $senderIp • الحجم: ${formatSize(bytesReadTotal)}",
                fileToOpen = targetFile
            )
            val msgType = when {
                ext in setOf("mp4", "mkv", "webm", "avi", "mov") -> ChatMessageType.VIDEO
                ext in setOf("mp3", "m4a", "wav", "ogg") -> ChatMessageType.AUDIO
                ext in setOf("jpg", "jpeg", "png", "webp", "gif") -> ChatMessageType.IMAGE
                else -> ChatMessageType.VIDEO
            }
            val dm = ChatRepository.createRoom(ctx, senderIp, isGroup = false, peerIp = senderIp)
            ChatRepository.addMessage(
                ctx,
                ChatMessage(
                    roomId = dm.id,
                    channelName = "# محادثة مباشرة",
                    senderId = senderIp,
                    senderName = senderIp,
                    text = targetFile.name,
                    mediaType = msgType,
                    mediaPath = targetFile.absolutePath,
                    mediaSize = bytesReadTotal,
                    isOutgoing = false
                )
            )
        }
        onFileReceivedListener?.invoke(targetFile, senderIp)
        recordReceivedItem(
            title = targetFile.name,
            isFile = true,
            contentOrPath = targetFile.absolutePath,
            sender = senderIp,
            sizeBytes = bytesReadTotal
        )
    }

    fun getReceivedDirectory(): File {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MFHOOM/Received")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun getUniqueFile(dir: File, rawName: String): File {
        val safe = rawName.replace("[\\\\/:*?\"<>|]".toRegex(), "_")
        var file = File(dir, safe)
        if (!file.exists()) return file
        val dot = safe.lastIndexOf('.')
        val stem = if (dot > 0) safe.substring(0, dot) else safe
        val ext = if (dot > 0) safe.substring(dot) else ""
        var counter = 1
        while (file.exists()) {
            file = File(dir, "${stem}_$counter$ext")
            counter++
        }
        return file
    }

    private fun formatSize(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.0f KB", kb)
            else -> "$bytes B"
        }
    }

    private fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "مزامنة ومشاركة الملفات (MFHOOM V2)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات استلام الملفات والنصوص عبر الشبكة المحلية"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun showNotification(title: String, message: String, fileToOpen: File? = null) {
        val ctx = appContext ?: return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_mfhoom)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        if (fileToOpen != null && fileToOpen.exists()) {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", fileToOpen)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pendingIntent = PendingIntent.getActivity(
                ctx,
                System.currentTimeMillis().toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentIntent(pendingIntent)
        }
        nm.notify((System.currentTimeMillis() % 100000).toInt(), builder.build())
    }

    // ── Parallel Coroutine Client Senders ───────────────────────────────────

    fun sendTextToDevices(
        devices: List<DiscoveredDevice>,
        text: String,
        onDone: (sentCount: Int, total: Int) -> Unit
    ) {
        transferScope.launch {
            val myName = appContext?.let { IdentityManager.getDeviceName(it) } ?: "MFHOOM Android"
            val payload = JSONObject().apply {
                put("text", text)
                put("sender", myName)
            }.toString().toByteArray(Charsets.UTF_8)

            val results = devices.map { dev ->
                async {
                    try {
                        val url = URL("http://${dev.ip}:${dev.port}/api/text")
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 4000
                            readTimeout = 4000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            setRequestProperty("Content-Length", payload.size.toString())
                        }
                        conn.outputStream.use { it.write(payload); it.flush() }
                        val ok = conn.responseCode in 200..299
                        conn.disconnect()
                        ok
                    } catch (_: Exception) {
                        false
                    }
                }
            }.awaitAll()

            onDone(results.count { it }, devices.size)
        }
    }

    fun sendFilesWithProgress(
        context: Context,
        devices: List<DiscoveredDevice>,
        fileUris: List<Uri>,
        onProgress: (percent: Int, fileIndex: Int, totalFiles: Int, status: String) -> Unit,
        onComplete: (successCount: Int, failCount: Int) -> Unit
    ) {
        transferScope.launch {
            if (devices.isEmpty() || fileUris.isEmpty()) {
                onComplete(0, 0)
                return@launch
            }
            var totalSuccess = 0
            var totalFail = 0
            val cr = context.contentResolver

            val fileMetas = fileUris.map { uri ->
                val name = getFileNameFromUri(cr, uri) ?: "file_${System.currentTimeMillis()}"
                val size = getFileSizeFromUri(cr, uri).coerceAtLeast(1L)
                Triple(uri, name, size)
            }
            val totalTransferBytes = (fileMetas.sumOf { it.third } * devices.size).coerceAtLeast(1L)
            val uploadedBytes = AtomicLong(0L)
            var lastReportedPct = -1

            onProgress(0, 1, fileUris.size, "جاري بدء الإرسال...")

            for ((fIdx, meta) in fileMetas.withIndex()) {
                val (uri, fileName, fileSize) = meta

                val jobs = devices.map { dev ->
                    async {
                        val success = try {
                            val url = URL("http://${dev.ip}:${dev.port}/upload")
                            val conn = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                connectTimeout = 6000
                                readTimeout = 180000
                                doOutput = true
                                val realSize = getFileSizeFromUri(cr, uri)
                                if (realSize > 0) setFixedLengthStreamingMode(realSize) else setChunkedStreamingMode(65536)
                                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
                                setRequestProperty("Content-Type", "application/octet-stream")
                            }
                            var streamedForThis = 0L
                            conn.outputStream.use { os ->
                                cr.openInputStream(uri)?.use { fis ->
                                    val buf = ByteArray(65536)
                                    var n: Int
                                    while (fis.read(buf).also { n = it } != -1) {
                                        os.write(buf, 0, n)
                                        streamedForThis += n
                                        val nowTotal = uploadedBytes.addAndGet(n.toLong())
                                        val pct = ((nowTotal * 100L) / totalTransferBytes).toInt().coerceIn(0, 99)
                                        if (pct != lastReportedPct) {
                                            lastReportedPct = pct
                                            onProgress(pct, fIdx + 1, fileUris.size, "جاري إرسال $fileName إلى ${dev.name} ($pct%)")
                                        }
                                    }
                                    os.flush()
                                }
                            }
                            if (streamedForThis < fileSize) {
                                uploadedBytes.addAndGet(fileSize - streamedForThis)
                            }
                            val code = conn.responseCode
                            conn.disconnect()
                            code in 200..299
                        } catch (_: Exception) {
                            uploadedBytes.addAndGet(fileSize)
                            false
                        }
                        if (success) {
                            HistoryManager.addHistoryItem(
                                context,
                                HistoryItem(
                                    title = fileName,
                                    filePath = "",
                                    isVideo = false,
                                    fileSize = fileSize,
                                    source = "إرسال إلى ${dev.name}",
                                    status = "Success"
                                )
                            )
                        }
                        success
                    }
                }
                val results = jobs.awaitAll()
                totalSuccess += results.count { it }
                totalFail += results.count { !it }
            }
            onProgress(100, fileUris.size, fileUris.size, "اكتمل الإرسال (100%)")
            onComplete(totalSuccess, totalFail)
        }
    }

    fun sendFilesToDevices(
        context: Context,
        devices: List<DiscoveredDevice>,
        fileUris: List<Uri>,
        onProgress: (fileIndex: Int, totalFiles: Int, deviceName: String, status: String) -> Unit,
        onComplete: (successCount: Int, failCount: Int) -> Unit
    ) {
        transferScope.launch {
            var totalSuccess = 0
            var totalFail = 0
            val cr = context.contentResolver

            for ((fIdx, uri) in fileUris.withIndex()) {
                val fileName = getFileNameFromUri(cr, uri) ?: "file_${System.currentTimeMillis()}"
                val fileSize = getFileSizeFromUri(cr, uri)

                val jobs = devices.map { dev ->
                    async {
                        onProgress(fIdx + 1, fileUris.size, dev.name, "جاري إرسال $fileName...")
                        val success = try {
                            val url = URL("http://${dev.ip}:${dev.port}/upload")
                            val conn = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                connectTimeout = 6000
                                readTimeout = 120000
                                doOutput = true
                                if (fileSize > 0) setFixedLengthStreamingMode(fileSize) else setChunkedStreamingMode(65536)
                                setRequestProperty("X-File-Name", URLEncoder.encode(fileName, "UTF-8"))
                                setRequestProperty("Content-Type", "application/octet-stream")
                            }
                            conn.outputStream.use { os ->
                                cr.openInputStream(uri)?.use { fis ->
                                    val buf = ByteArray(65536)
                                    var n: Int
                                    while (fis.read(buf).also { n = it } != -1) {
                                        os.write(buf, 0, n)
                                    }
                                    os.flush()
                                }
                            }
                            val code = conn.responseCode
                            conn.disconnect()
                            code in 200..299
                        } catch (_: Exception) {
                            false
                        }
                        if (success) {
                            HistoryManager.addHistoryItem(
                                context,
                                HistoryItem(
                                    title = fileName,
                                    filePath = "",
                                    isVideo = false,
                                    fileSize = if (fileSize > 0) fileSize else 0L,
                                    source = "إرسال إلى ${dev.name}",
                                    status = "Success"
                                )
                            )
                        }
                        success
                    }
                }
                val results = jobs.awaitAll()
                totalSuccess += results.count { it }
                totalFail += results.count { !it }
            }
            onComplete(totalSuccess, totalFail)
        }
    }

    private fun getFileNameFromUri(cr: android.content.ContentResolver, uri: Uri): String? {
        var name: String? = null
        try {
            cr.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = it.getString(idx)
                }
            }
        } catch (_: Exception) {}
        return name ?: uri.lastPathSegment
    }

    private fun getFileSizeFromUri(cr: android.content.ContentResolver, uri: Uri): Long {
        var size = -1L
        try {
            cr.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0) size = it.getLong(idx)
                }
            }
        } catch (_: Exception) {}
        return size
    }
}
