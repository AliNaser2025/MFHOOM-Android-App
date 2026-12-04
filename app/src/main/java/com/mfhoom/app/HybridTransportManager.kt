package com.mfhoom.app

import android.content.Context
import android.os.PowerManager
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

data class TransportStatus(
    val internetOnline: Boolean = false,
    val lanPeersCount: Int = 0,
    val typingRoomIds: Set<String> = emptySet(),
    val activeVoicePeers: Map<String, String> = emptyMap() // roomId -> peerName
)

/**
 * Hybrid Transport Manager unifying 4G/5G Encrypted Internet Signaling + LAN Turbo Fast-Path + Offline Catch-Up Sync.
 */
object HybridTransportManager {

    private val _status = MutableStateFlow(TransportStatus())
    val status: StateFlow<TransportStatus> = _status

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var appContext: Context? = null

    fun start(context: Context) {
        appContext = context.applicationContext

        InternetSignalingClient.start(
            context = context,
            onReconnected = {
                broadcastPresence()
                requestCatchUpSyncForAllRooms()
            },
            onMessage = { roomId, decryptedJson ->
                handleIncomingPacket(roomId, decryptedJson)
            }
        )

        scope.launch {
            InternetSignalingClient.isConnected.collect { online ->
                _status.value = _status.value.copy(internetOnline = online)
                if (online) {
                    broadcastPresence()
                    requestCatchUpSyncForAllRooms()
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
            put("timestamp", msg.timestamp)
            put("replyToId", msg.replyToId)
            put("replyPreview", msg.replyPreview)
            if (rawBytesForInternet != null && rawBytesForInternet.size <= 350_000) {
                put("mediaB64", Base64.encodeToString(rawBytesForInternet, Base64.NO_WRAP))
            }
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 1)
    }

    fun sendTyping(context: Context, room: ChatRoom) {
        val obj = JSONObject().apply {
            put("pkt", "TYPING")
            put("senderId", IdentityManager.getDeviceId(context))
            put("senderName", IdentityManager.getDeviceName(context))
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 0)
    }

    fun sendReadReceipt(context: Context, room: ChatRoom) {
        val obj = JSONObject().apply {
            put("pkt", "READ_RECEIPT")
            put("senderId", IdentityManager.getDeviceId(context))
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 1)
    }

    fun sendReaction(context: Context, room: ChatRoom, messageId: String, emoji: String) {
        val obj = JSONObject().apply {
            put("pkt", "REACTION")
            put("senderId", IdentityManager.getDeviceId(context))
            put("messageId", messageId)
            put("emoji", emoji)
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 1)
    }

    fun sendVoiceSignal(context: Context, room: ChatRoom, signalType: String, sdpOrIce: String) {
        val myDevId = IdentityManager.getDeviceId(context)
        val obj = JSONObject().apply {
            put("pkt", signalType) // CALL_OFFER, CALL_ANSWER, CALL_DECLINE, CALL_HANGUP
            put("senderId", myDevId)
            put("senderDeviceId", myDevId)
            put("senderName", IdentityManager.getDeviceName(context))
            put("roomId", room.id)
            put("roomName", room.name)
            put("sdp", sdpOrIce)
        }
        InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 0)
    }

    fun requestCatchUpSyncForAllRooms() {
        val ctx = appContext ?: return
        val myId = IdentityManager.getDeviceId(ctx)
        for (room in ChatRepository.loadRooms(ctx)) {
            val lastTs = ChatRepository.getLastTimestampForRoom(ctx, room.id)
            val recentIds = ChatRepository.getRecentMessageIdsForRoom(ctx, room.id, limit = 50)
            val req = JSONObject().apply {
                put("pkt", "SYNC_REQUEST")
                put("senderId", myId)
                put("senderDeviceId", myId)
                put("lastReceivedTimestampMs", lastTs)
                put("recentMessageIds", JSONArray(recentIds))
            }
            InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, req.toString(), qos = 0)
        }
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
            InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, obj.toString(), qos = 0)
        }
    }

    private fun acquireBriefWakeLock(ctx: Context) {
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MFHOOM:IncomingWake")
            wl.acquire(5000L)
        } catch (_: Throwable) {}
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
                    acquireBriefWakeLock(ctx)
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
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        isOutgoing = false,
                        deliveryState = DeliveryState.DELIVERED,
                        replyToId = obj.optString("replyToId", ""),
                        replyPreview = obj.optString("replyPreview", "")
                    )
                    val inserted = ChatRepository.addMessageIfAbsent(ctx, msg)
                    if (!inserted) return // Deduplicate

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
                            messageText = if (mType == ChatMessageType.TEXT) msg.text else "📎 ${msg.text}",
                            timestampMs = msg.timestamp
                        )
                    }
                }
                "SYNC_REQUEST" -> {
                    if (room == null) return
                    val lastTs = obj.optLong("lastReceivedTimestampMs", 0L)
                    val knownSet = HashSet<String>()
                    val recentArr = obj.optJSONArray("recentMessageIds")
                    if (recentArr != null) {
                        for (i in 0 until recentArr.length()) {
                            knownSet.add(recentArr.optString(i))
                        }
                    }

                    val missed = ChatRepository.loadMessages(ctx, roomId)
                        .filter { it.timestamp > lastTs && !knownSet.contains(it.id) }
                        .takeLast(35)
                    if (missed.isEmpty()) return

                    val batchArr = JSONArray()
                    for (m in missed) {
                        val item = JSONObject().apply {
                            put("id", m.id)
                            put("channelName", m.channelName)
                            put("senderId", m.senderId)
                            put("senderName", m.senderName)
                            put("text", m.text)
                            put("mediaType", m.mediaType.name)
                            put("mediaSize", m.mediaSize)
                            put("timestamp", m.timestamp)
                            put("replyToId", m.replyToId)
                            put("replyPreview", m.replyPreview)
                        }
                        batchArr.put(item)
                    }
                    val respObj = JSONObject().apply {
                        put("pkt", "SYNC_BATCH")
                        put("senderId", myDevId)
                        put("senderDeviceId", myDevId)
                        put("targetDeviceId", senderDeviceId)
                        put("messages", batchArr)
                    }
                    InternetSignalingClient.publishEncrypted(room.id, room.roomSecret, respObj.toString(), qos = 0)
                }
                "SYNC_BATCH" -> {
                    val target = obj.optString("targetDeviceId", "")
                    if (target.isNotBlank() && target != myDevId) return
                    val batchArr = obj.optJSONArray("messages") ?: return
                    val newlyRecovered = mutableListOf<ChatMessage>()
                    for (i in 0 until batchArr.length()) {
                        val mObj = batchArr.optJSONObject(i) ?: continue
                        val msgId = mObj.optString("id", "")
                        if (msgId.isBlank()) continue
                        val mSenderId = mObj.optString("senderId", "")
                        val mType = try { ChatMessageType.valueOf(mObj.optString("mediaType", "TEXT")) } catch (_: Exception) { ChatMessageType.TEXT }
                        val msg = ChatMessage(
                            id = msgId,
                            roomId = roomId,
                            channelName = mObj.optString("channelName", "# عام"),
                            senderId = mSenderId,
                            senderName = mObj.optString("senderName", "مستخدم"),
                            text = mObj.optString("text", ""),
                            mediaType = mType,
                            mediaSize = mObj.optLong("mediaSize", 0L),
                            timestamp = mObj.optLong("timestamp", System.currentTimeMillis()),
                            isOutgoing = (mSenderId == myDevId),
                            deliveryState = DeliveryState.DELIVERED,
                            replyToId = mObj.optString("replyToId", ""),
                            replyPreview = mObj.optString("replyPreview", "")
                        )
                        if (ChatRepository.addMessageIfAbsent(ctx, msg) && !msg.isOutgoing) {
                            newlyRecovered.add(msg)
                            if (!ActiveSessionTracker.isViewingRoom(roomId)) {
                                ChatRepository.incrementUnread(ctx, roomId)
                            }
                        }
                    }
                    if (newlyRecovered.isNotEmpty()) {
                        acquireBriefWakeLock(ctx)
                        NotificationHelper.showMissedMessagesSummary(ctx, newlyRecovered)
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
                    acquireBriefWakeLock(ctx)
                    val sdp = obj.optString("sdp", "")
                    val rName = obj.optString("roomName", room?.name ?: senderName)
                    if (sdp.isNotBlank()) {
                        VoiceCallManager.onIncomingInternetCallOffer(ctx, roomId, rName, senderName, sdp)
                    }
                }
                "CALL_ANSWER" -> {
                    val sdp = obj.optString("sdp", "")
                    if (sdp.isNotBlank()) {
                        VoiceCallManager.onIncomingInternetCallAnswer(ctx, roomId, sdp)
                    }
                }
                "CALL_DECLINE", "CALL_HANGUP" -> {
                    VoiceCallManager.hangUp(ctx)
                }
            }
        } catch (_: Exception) {}
    }
}
