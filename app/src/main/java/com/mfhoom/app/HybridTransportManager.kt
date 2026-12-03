package com.mfhoom.app

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

data class TransportStatus(
    val internetOnline: Boolean = false,
    val lanPeersCount: Int = 0,
    val typingRoomIds: Set<String> = emptySet(),
    val activeVoicePeers: Map<String, String> = emptyMap() // roomId -> peerName
)

/**
 * Hybrid Transport Manager unifying 4G/5G Encrypted Internet Signaling + LAN Turbo Fast-Path.
 */
object HybridTransportManager {

    private val _status = MutableStateFlow(TransportStatus())
    val status: StateFlow<TransportStatus> = _status

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var appContext: Context? = null

    fun start(context: Context) {
        appContext = context.applicationContext

        InternetSignalingClient.start(context) { roomId, decryptedJson ->
            handleIncomingPacket(roomId, decryptedJson)
        }

        scope.launch {
            InternetSignalingClient.isConnected.collect { online ->
                _status.value = _status.value.copy(internetOnline = online)
                if (online) {
                    broadcastPresence()
                }
            }
        }

        LanDiscoveryManager.start(context) { peers ->
            _status.value = _status.value.copy(lanPeersCount = peers.size)
        }
    }

    fun sendChatMessage(context: Context, room: ChatRoom, msg: ChatMessage, rawBytesForInternet: ByteArray? = null) {
        val obj = JSONObject().apply {
            put("pkt", "MSG")
            put("id", msg.id)
            put("roomId", room.id)
            put("channelName", msg.channelName)
            put("senderId", msg.senderId)
            put("senderName", msg.senderName)
            put("text", msg.text)
            put("mediaType", msg.mediaType.name)
            put("mediaSize", msg.mediaSize)
            put("replyToId", msg.replyToId)
            put("replyPreview", msg.replyPreview)
            if (rawBytesForInternet != null && rawBytesForInternet.size <= 350_000) {
                put("mediaB64", Base64.encodeToString(rawBytesForInternet, Base64.NO_WRAP))
            }
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
    }

    fun sendTyping(context: Context, room: ChatRoom) {
        val obj = JSONObject().apply {
            put("pkt", "TYPING")
            put("senderId", IdentityManager.getDeviceId(context))
            put("senderName", IdentityManager.getDeviceName(context))
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
    }

    fun sendReadReceipt(context: Context, room: ChatRoom) {
        val obj = JSONObject().apply {
            put("pkt", "READ_RECEIPT")
            put("senderId", IdentityManager.getDeviceId(context))
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
    }

    fun sendReaction(context: Context, room: ChatRoom, messageId: String, emoji: String) {
        val obj = JSONObject().apply {
            put("pkt", "REACTION")
            put("senderId", IdentityManager.getDeviceId(context))
            put("messageId", messageId)
            put("emoji", emoji)
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
    }

    fun sendVoiceSignal(context: Context, room: ChatRoom, signalType: String, sdpOrIce: String) {
        val myDevId = IdentityManager.getDeviceId(context)
        val obj = JSONObject().apply {
            put("pkt", signalType) // CALL_OFFER, CALL_ANSWER, CALL_ICE, CALL_DECLINE, CALL_HANGUP
            put("senderId", myDevId)
            put("senderDeviceId", myDevId)
            put("senderName", IdentityManager.getDeviceName(context))
            put("roomId", room.id)
            put("roomName", room.name)
            put("sdp", sdpOrIce)
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
    }

    private fun broadcastPresence() {
        val ctx = appContext ?: return
        val myId = IdentityManager.getDeviceId(ctx)
        val myName = IdentityManager.getDeviceName(ctx)
        for (room in ChatRepository.loadRooms(ctx)) {
            val obj = JSONObject().apply {
                put("pkt", "PRESENCE")
                put("senderId", myId)
                put("senderName", myName)
                put("inVoice", VoiceCallManager.callState.value.isActive && VoiceCallManager.callState.value.roomId == room.id)
            }
            InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString())
        }
    }

    private fun handleIncomingPacket(roomId: String, jsonStr: String) {
        val ctx = appContext ?: return
        try {
            val obj = JSONObject(jsonStr)
            val myDevId = IdentityManager.getDeviceId(ctx)
            val senderId = obj.optString("senderId", "")
            val senderDeviceId = obj.optString("senderDeviceId", senderId)
            if (senderId == myDevId || senderDeviceId == myDevId) return // Ignore self-echo packets

            val pkt = obj.optString("pkt", "")
            val senderName = obj.optString("senderName", "مستخدم")
            val room = ChatRepository.getRoomById(ctx, roomId)

            when (pkt) {
                "MSG" -> {
                    val mType = try { ChatMessageType.valueOf(obj.optString("mediaType", "TEXT")) } catch (_: Exception) { ChatMessageType.TEXT }
                    val b64 = obj.optString("mediaB64", "")
                    var savedPath = ""
                    var mediaSz = obj.optLong("mediaSize", 0L)
                    if (b64.isNotBlank()) {
                        val bytes = Base64.decode(b64, Base64.NO_WRAP)
                        val savedFile = ChatRepository.saveMediaBytesToVault(ctx, obj.optString("text", "media.bin"), mType, bytes)
                        savedPath = savedFile.absolutePath
                        mediaSz = savedFile.length()
                    }
                    val msg = ChatMessage(
                        id = obj.optString("id", java.util.UUID.randomUUID().toString()),
                        roomId = roomId,
                        channelName = obj.optString("channelName", "# عام"),
                        senderId = senderId,
                        senderName = senderName,
                        text = obj.optString("text", ""),
                        mediaType = mType,
                        mediaPath = savedPath,
                        mediaSize = mediaSz,
                        isOutgoing = false,
                        deliveryState = DeliveryState.DELIVERED,
                        replyToId = obj.optString("replyToId", ""),
                        replyPreview = obj.optString("replyPreview", "")
                    )
                    ChatRepository.addMessage(ctx, msg)

                    // In-Chat Suppression: DO NOT notify if user is actively viewing this room!
                    if (ActiveSessionTracker.isViewingRoom(roomId)) {
                        if (room != null) sendReadReceipt(ctx, room)
                    } else {
                        ChatRepository.incrementUnread(ctx, roomId)
                        NotificationHelper.showIncomingMessageNotification(
                            context = ctx,
                            roomId = roomId,
                            roomName = room?.name ?: senderName,
                            senderName = senderName,
                            messageText = if (mType == ChatMessageType.TEXT) msg.text else "📎 ${msg.text}"
                        )
                    }
                }
                "TYPING" -> {
                    val set = _status.value.typingRoomIds.toMutableSet()
                    set.add(roomId)
                    _status.value = _status.value.copy(typingRoomIds = set)
                    scope.launch {
                        delay(3000L)
                        val updated = _status.value.typingRoomIds.toMutableSet()
                        updated.remove(roomId)
                        _status.value = _status.value.copy(typingRoomIds = updated)
                    }
                }
                "READ_RECEIPT" -> {
                    ChatRepository.markOutgoingRead(ctx, roomId)
                }
                "REACTION" -> {
                    ChatRepository.addReaction(ctx, obj.optString("messageId", ""), obj.optString("emoji", "❤️"))
                }
                "PRESENCE" -> {
                    val inVoice = obj.optBoolean("inVoice", false)
                    val map = _status.value.activeVoicePeers.toMutableMap()
                    if (inVoice) map[roomId] = senderName else map.remove(roomId)
                    _status.value = _status.value.copy(activeVoicePeers = map)
                }
                "CALL_OFFER" -> {
                    val sdp = obj.optString("sdp", "")
                    val rName = obj.optString("roomName", room?.name ?: senderName)
                    if (sdp.isNotBlank()) {
                        VoiceCallManager.onIncomingInternetCallOffer(ctx, roomId, rName, senderName, sdp)
                    }
                }
                "CALL_ANSWER" -> {
                    val sdp = obj.optString("sdp", "")
                    if (sdp.isNotBlank()) {
                        VoiceCallManager.onIncomingInternetCallAnswer(roomId, sdp)
                    }
                }
                "CALL_ICE" -> {
                    val iceJson = obj.optString("sdp", "")
                    if (iceJson.isNotBlank()) {
                        VoiceCallManager.onIncomingInternetIceCandidate(roomId, iceJson)
                    }
                }
                "CALL_DECLINE", "CALL_HANGUP" -> {
                    VoiceCallManager.hangUp(ctx)
                }
            }
        } catch (_: Exception) {}
    }
}
