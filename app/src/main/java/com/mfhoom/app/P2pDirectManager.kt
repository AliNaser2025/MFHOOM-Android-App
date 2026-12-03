package com.mfhoom.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Pure-Kotlin QR-Paired Direct P2P Transfer Manager (Zero WebRTC).
 * Routes direct encrypted messages & files over Hybrid LAN + 4G/5G TLS rooms.
 */
object P2pDirectManager {

    private var appContext: Context? = null
    private var pairedRoom: ChatRoom? = null

    private var onStateChanged: ((status: String, connected: Boolean) -> Unit)? = null
    private var onTextReceived: ((text: String) -> Unit)? = null
    private var onFileReceived: ((file: File) -> Unit)? = null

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
    }

    fun isConnected(): Boolean = pairedRoom != null

    fun createOfferQrPayload(onPayloadReady: (qrJson: String) -> Unit, onError: (String) -> Unit) {
        val ctx = appContext ?: run {
            onError("التطبيق غير مهيأ بعد")
            return
        }
        val roomId = "p2p_${UUID.randomUUID().toString().take(8)}"
        val secret = UUID.randomUUID().toString().replace("-", "").take(24)
        val room = ChatRepository.createRoom(ctx, "ربط مباشر P2P", isGroup = false).copy(
            id = roomId,
            roomSecret = secret
        )
        val rooms = ChatRepository.loadRooms(ctx).filterNot { it.id == roomId }.toMutableList()
        rooms.add(0, room)
        ChatRepository.saveRooms(ctx, rooms)
        InternetSignalingClient.subscribeRoom(roomId)

        pairedRoom = room
        onStateChanged?.invoke("🟢 قناة الربط المشفرة جاهزة (4G/5G + LAN)", true)

        val payload = JSONObject().apply {
            put("type", "p2p_pair")
            put("roomId", roomId)
            put("key", secret)
            put("ip", LanDiscoveryManager.getLocalIpAddress())
            put("port", LocalTransferServer.SERVER_PORT)
            put("name", IdentityManager.getDeviceName(ctx))
        }.toString()
        onPayloadReady(payload)
    }

    fun acceptRemoteQrPayload(
        qrJson: String,
        onAnswerQrReady: (answerJson: String?) -> Unit,
        onError: (String) -> Unit
    ) {
        val ctx = appContext ?: run {
            onError("التطبيق غير مهيأ")
            return
        }
        try {
            val obj = JSONObject(qrJson)
            val roomId = obj.optString("roomId", "")
            val secret = obj.optString("key", "")
            val peerIp = obj.optString("ip", "")
            val peerPort = obj.optInt("port", LocalTransferServer.SERVER_PORT)
            val peerName = obj.optString("name", "جهاز مقترن P2P")

            if (roomId.isBlank() || secret.isBlank()) {
                onError("رمز QR غير صالح للربط")
                return
            }

            val room = ChatRoom(
                id = roomId,
                name = peerName,
                roomSecret = secret,
                isGroup = false,
                peerIp = peerIp,
                peerPort = peerPort
            )
            val rooms = ChatRepository.loadRooms(ctx).filterNot { it.id == roomId }.toMutableList()
            rooms.add(0, room)
            ChatRepository.saveRooms(ctx, rooms)
            InternetSignalingClient.subscribeRoom(roomId)

            pairedRoom = room
            onStateChanged?.invoke("🟢 متصل مباشرة مع $peerName", true)
            onAnswerQrReady(null)
        } catch (e: Exception) {
            onError(e.message ?: "رمز QR غير صالح")
        }
    }

    fun sendText(text: String): Boolean {
        val ctx = appContext ?: return false
        val room = pairedRoom ?: return false
        val msg = ChatMessage(
            roomId = room.id,
            senderId = IdentityManager.getDeviceId(ctx),
            senderName = IdentityManager.getDeviceName(ctx),
            text = text,
            mediaType = ChatMessageType.TEXT,
            isOutgoing = true
        )
        ChatRepository.addMessage(ctx, msg)
        HybridTransportManager.sendChatMessage(ctx, room, msg)
        if (room.peerIp.isNotBlank()) {
            LocalTransferServer.sendTextToDevices(
                listOf(DiscoveredDevice(room.id, room.name, "PEER", room.peerIp, room.peerPort)),
                text
            ) { _, _ -> }
        }
        return true
    }

    fun sendFile(context: Context, uri: Uri, onDone: (Boolean, String) -> Unit) {
        val room = pairedRoom
        if (room == null) {
            onDone(false, "لم يتم الربط مع جهاز آخر بعد")
            return
        }
        try {
            val cr = context.contentResolver
            var fileName = "p2p_${System.currentTimeMillis()}"
            cr.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) fileName = it.getString(idx) ?: fileName
                }
            }
            val bytes = cr.openInputStream(uri)?.readBytes()
            if (bytes != null && bytes.size <= 350_000) {
                val msg = ChatMessage(
                    roomId = room.id,
                    senderId = IdentityManager.getDeviceId(context),
                    senderName = IdentityManager.getDeviceName(context),
                    text = fileName,
                    mediaType = ChatMessageType.IMAGE,
                    mediaSize = bytes.size.toLong(),
                    isOutgoing = true
                )
                HybridTransportManager.sendChatMessage(context, room, msg, rawBytesForInternet = bytes)
            }
            if (room.peerIp.isNotBlank()) {
                LocalTransferServer.sendFilesToDevices(
                    context = context,
                    devices = listOf(DiscoveredDevice(room.id, room.name, "PEER", room.peerIp, room.peerPort)),
                    fileUris = listOf(uri),
                    onProgress = { _, _, _, _ -> },
                    onComplete = { s, _ ->
                        onDone(s > 0, if (s > 0) "تم إرسال $fileName بنجاح" else "تعذر الوصول لعنوان LAN")
                    }
                )
            } else {
                onDone(true, "تم إرسال $fileName عبر القناة المشفرة")
            }
        } catch (e: Exception) {
            onDone(false, "فشل الإرسال: ${e.message}")
        }
    }

    fun resetConnection() {
        pairedRoom = null
        onStateChanged?.invoke("⚪ غير متصل", false)
    }
}
