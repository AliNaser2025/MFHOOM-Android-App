package com.mfhoom.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Serverless WebRTC DataChannel Manager for direct Phone-to-Phone P2P transfers.
 * Exchanging Offer/Answer SDP + ICE via QR Code (no central signaling server required).
 */
object P2pDirectManager {

    private const val TAG = "P2pDirectManager"

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var appContext: Context? = null

    private val executor = Executors.newSingleThreadExecutor()
    private val iceCandidates = mutableListOf<IceCandidate>()

    private var onStateChanged: ((status: String, connected: Boolean) -> Unit)? = null
    private var onTextReceived: ((text: String) -> Unit)? = null
    private var onFileReceived: ((file: File) -> Unit)? = null

    // Incoming file reassembly state
    private var incomingFileName: String? = null
    private var incomingFileSize: Long = 0L
    private var incomingFileStream: FileOutputStream? = null
    private var incomingFileTarget: File? = null
    private var incomingBytesReceived: Long = 0L

    fun init(
        context: Context,
        onState: (status: String, connected: Boolean) -> Unit,
        onText: (text: String) -> Unit,
        onFile: (file: File) -> Unit
    ) {
        appContext = context.applicationContext
        onStateChanged = onState
        onTextReceived = onText
        onFileReceived = onFile

        if (factory == null) {
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
            } catch (e: Throwable) {
                Log.e(TAG, "WebRTC init error: ${e.message}")
            }
        }
    }

    fun isConnected(): Boolean = dataChannel?.state() == DataChannel.State.OPEN

    fun createOfferQrPayload(onPayloadReady: (qrJson: String) -> Unit, onError: (String) -> Unit) {
        executor.execute {
            try {
                resetConnection()
                val pc = createPeerConnection(onIceDone = {
                    val sdp = peerConnection?.localDescription
                    if (sdp != null) {
                        val payload = JSONObject().apply {
                            put("type", "offer")
                            put("sdp", sdp.description)
                        }.toString()
                        onPayloadReady(payload)
                    }
                }) ?: run {
                    onError("تعذر تهيئة WebRTC")
                    return@execute
                }

                val dcInit = DataChannel.Init().apply { ordered = true }
                val dc = pc.createDataChannel("mfhoom_p2p", dcInit)
                attachDataChannel(dc)

                pc.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc == null) return
                        pc.setLocalDescription(SimpleSdpObserver(), desc)
                    }
                    override fun onCreateFailure(error: String?) {
                        onError(error ?: "Offer failed")
                    }
                }, MediaConstraints())
            } catch (e: Exception) {
                onError(e.message ?: "Error creating offer")
            }
        }
    }

    fun acceptRemoteQrPayload(
        qrJson: String,
        onAnswerQrReady: (answerJson: String?) -> Unit,
        onError: (String) -> Unit
    ) {
        executor.execute {
            try {
                val obj = JSONObject(qrJson)
                val type = obj.optString("type", "")
                val sdpDesc = obj.optString("sdp", "")
                if (sdpDesc.isBlank()) {
                    onError("بيانات QR غير صالحة لـ WebRTC")
                    return@execute
                }

                if (type == "offer") {
                    resetConnection()
                    val pc = createPeerConnection(onIceDone = {
                        val local = peerConnection?.localDescription
                        if (local != null) {
                            val ans = JSONObject().apply {
                                put("type", "answer")
                                put("sdp", local.description)
                            }.toString()
                            onAnswerQrReady(ans)
                        }
                    }) ?: run {
                        onError("تعذر تهيئة WebRTC")
                        return@execute
                    }

                    val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdpDesc)
                    pc.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            pc.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(ansDesc: SessionDescription?) {
                                    if (ansDesc == null) return
                                    pc.setLocalDescription(SimpleSdpObserver(), ansDesc)
                                }
                                override fun onCreateFailure(error: String?) {
                                    onError(error ?: "Answer failed")
                                }
                            }, MediaConstraints())
                        }
                        override fun onSetFailure(error: String?) {
                            onError(error ?: "Remote SDP failed")
                        }
                    }, remoteDesc)
                } else if (type == "answer") {
                    val pc = peerConnection ?: run {
                        onError("لا يوجد اتصال قيد الانتظار لقبول الرد")
                        return@execute
                    }
                    val remoteDesc = SessionDescription(SessionDescription.Type.ANSWER, sdpDesc)
                    pc.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            onAnswerQrReady(null)
                        }
                        override fun onSetFailure(error: String?) {
                            onError(error ?: "Set answer failed")
                        }
                    }, remoteDesc)
                } else {
                    onError("نوع QR غير معروف: $type")
                }
            } catch (e: Exception) {
                onError(e.message ?: "Invalid QR JSON")
            }
        }
    }

    fun sendText(text: String): Boolean {
        val dc = dataChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val msg = JSONObject().apply {
            put("kind", "text")
            put("text", text)
        }.toString().toByteArray(Charsets.UTF_8)
        return dc.send(DataChannel.Buffer(ByteBuffer.wrap(msg), false))
    }

    fun sendFile(context: Context, uri: Uri, onDone: (Boolean, String) -> Unit) {
        executor.execute {
            val dc = dataChannel
            if (dc == null || dc.state() != DataChannel.State.OPEN) {
                onDone(false, "قناة WebRTC غير متصلة")
                return@execute
            }
            try {
                val cr = context.contentResolver
                var fileName = "p2p_file_${System.currentTimeMillis()}"
                var fileSize = 0L
                cr.query(uri, null, null, null, null)?.use {
                    if (it.moveToFirst()) {
                        val nameIdx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val sizeIdx = it.getColumnIndex(OpenableColumns.SIZE)
                        if (nameIdx >= 0) fileName = it.getString(nameIdx) ?: fileName
                        if (sizeIdx >= 0) fileSize = it.getLong(sizeIdx)
                    }
                }

                // 1. Send metadata header
                val meta = JSONObject().apply {
                    put("kind", "file_start")
                    put("name", fileName)
                    put("size", fileSize)
                }.toString().toByteArray(Charsets.UTF_8)
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(meta), false))

                // 2. Stream binary chunks (16 KB each)
                val buf = ByteArray(16384)
                cr.openInputStream(uri)?.use { fis ->
                    var n: Int
                    while (fis.read(buf).also { n = it } != -1) {
                        while (dc.bufferedAmount() > 1024 * 1024) {
                            Thread.sleep(20)
                        }
                        val chunk = buf.copyOf(n)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(chunk), true))
                    }
                }

                // 3. Send EOF marker
                val eof = JSONObject().apply {
                    put("kind", "file_end")
                    put("name", fileName)
                }.toString().toByteArray(Charsets.UTF_8)
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(eof), false))

                onDone(true, "تم إرسال $fileName عبر WebRTC P2P")
            } catch (e: Exception) {
                onDone(false, "فشل إرسال الملف عبر P2P: ${e.message}")
            }
        }
    }

    private fun createPeerConnection(onIceDone: () -> Unit): PeerConnection? {
        val f = factory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers)
        var iceCallbackTriggered = false

        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED -> onStateChanged?.invoke("🟢 متصل مباشرة عبر WebRTC P2P", true)
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> onStateChanged?.invoke("🔴 انقطع اتصال WebRTC P2P", false)
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE && !iceCallbackTriggered) {
                    iceCallbackTriggered = true
                    onIceDone()
                }
            }
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate?.let { iceCandidates.add(it) }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {
                dc?.let { attachDataChannel(it) }
            }
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
        })
        peerConnection = pc
        return pc
    }

    private fun attachDataChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(prev: Long) {}
            override fun onStateChange() {
                if (dc.state() == DataChannel.State.OPEN) {
                    onStateChanged?.invoke("🟢 قناة WebRTC P2P مفتوحة وجاهزة للنقل", true)
                } else if (dc.state() == DataChannel.State.CLOSED) {
                    onStateChanged?.invoke("⚪ تم إغلاق قناة WebRTC P2P", false)
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer?) {
                if (buffer == null) return
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                if (!buffer.binary) {
                    handleControlMessage(String(data, Charsets.UTF_8))
                } else {
                    handleBinaryChunk(data)
                }
            }
        })
    }

    private fun handleControlMessage(jsonStr: String) {
        try {
            val obj = JSONObject(jsonStr)
            when (obj.optString("kind")) {
                "text" -> {
                    val txt = obj.optString("text", "")
                    appContext?.let { ctx ->
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("MFHOOM P2P", txt))
                    }
                    onTextReceived?.invoke(txt)
                }
                "file_start" -> {
                    val name = obj.optString("name", "p2p_${System.currentTimeMillis()}.bin")
                        .replace("[\\\\/:*?\"<>|]".toRegex(), "_")
                    incomingFileName = name
                    incomingFileSize = obj.optLong("size", 0L)
                    incomingBytesReceived = 0L
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "MFHOOM/Received"
                    ).apply { mkdirs() }
                    val target = File(dir, name)
                    incomingFileTarget = target
                    incomingFileStream = FileOutputStream(target)
                }
                "file_end" -> {
                    incomingFileStream?.flush()
                    incomingFileStream?.close()
                    incomingFileStream = null
                    val file = incomingFileTarget
                    if (file != null && file.exists()) {
                        appContext?.let { ctx ->
                            MediaScannerConnection.scanFile(ctx, arrayOf(file.absolutePath), null, null)
                            val ext = file.extension.lowercase()
                            val isVid = ext in setOf("mp4", "mkv", "webm", "mp3", "m4a")
                            HistoryManager.addHistoryItem(
                                ctx,
                                HistoryItem(
                                    title = file.name,
                                    filePath = file.absolutePath,
                                    isVideo = isVid,
                                    fileSize = file.length(),
                                    source = "WebRTC P2P",
                                    status = "Success"
                                )
                            )
                        }
                        onFileReceived?.invoke(file)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "P2P control parse error: ${e.message}")
        }
    }

    private fun handleBinaryChunk(data: ByteArray) {
        try {
            incomingFileStream?.write(data)
            incomingBytesReceived += data.size
        } catch (_: Exception) {}
    }

    fun resetConnection() {
        try { incomingFileStream?.close() } catch (_: Exception) {}
        incomingFileStream = null
        try { dataChannel?.close() } catch (_: Exception) {}
        dataChannel = null
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
        iceCandidates.clear()
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
