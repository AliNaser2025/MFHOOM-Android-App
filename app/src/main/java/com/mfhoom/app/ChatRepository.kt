package com.mfhoom.app

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.UUID

enum class ChatMessageType { TEXT, IMAGE, VIDEO, AUDIO }
enum class DeliveryState { SENT, DELIVERED, READ }

data class ChatRoom(
    val id: String = UUID.randomUUID().toString().take(10),
    val name: String,
    val inviteCode: String = UUID.randomUUID().toString().take(6).uppercase(),
    val roomSecret: String = UUID.randomUUID().toString().replace("-", "").take(24),
    val isGroup: Boolean = true,
    val peerIp: String = "",
    val peerPort: Int = 8765,
    val unreadCount: Int = 0,
    val channels: List<String> = listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية"),
    val createdAt: Long = System.currentTimeMillis()
) {
    fun buildInviteUri(): String {
        val encName = URLEncoder.encode(name, "UTF-8")
        return "mfhoom://join?room=$id&key=$roomSecret&name=$encName"
    }
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val roomId: String,
    val channelName: String = "# عام",
    val senderId: String,
    val senderName: String,
    val text: String,
    val mediaType: ChatMessageType = ChatMessageType.TEXT,
    val mediaPath: String = "",
    val mediaSize: Long = 0L,
    val timestamp: Long = System.currentTimeMillis(),
    val isOutgoing: Boolean = true,
    val deliveryState: DeliveryState = DeliveryState.SENT,
    val replyToId: String = "",
    val replyPreview: String = "",
    val reactions: Map<String, Int> = emptyMap()
)

object ChatRepository {

    private const val ROOMS_FILE = "rooms.json"
    private const val MESSAGES_FILE = "messages.json"

    private val _messagesVersion = MutableStateFlow(0L)
    val messagesVersion: StateFlow<Long> = _messagesVersion

    @Synchronized
    fun loadRooms(context: Context): MutableList<ChatRoom> {
        val json = PersistentVaultManager.readDbJson(context, ROOMS_FILE) ?: "[]"
        val list = mutableListOf<ChatRoom>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val chArr = obj.optJSONArray("channels")
                val channels = mutableListOf<String>()
                if (chArr != null) {
                    for (j in 0 until chArr.length()) channels.add(chArr.getString(j))
                }
                if (channels.isEmpty()) {
                    channels.addAll(listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية"))
                }
                list.add(
                    ChatRoom(
                        id = obj.optString("id", UUID.randomUUID().toString().take(10)),
                        name = obj.optString("name", "غرفة مفهوم"),
                        inviteCode = obj.optString("inviteCode", "MFH001"),
                        roomSecret = obj.optString("roomSecret", "mfhoom_default_secret_v4"),
                        isGroup = obj.optBoolean("isGroup", true),
                        peerIp = obj.optString("peerIp", ""),
                        peerPort = obj.optInt("peerPort", 8765),
                        unreadCount = obj.optInt("unreadCount", 0),
                        channels = channels,
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {}

        if (list.isEmpty()) {
            val defaultRoom = ChatRoom(
                id = "general_lobby",
                name = "مجتمع مفهوم العام",
                inviteCode = "MFHOOM",
                roomSecret = "mfhoom_global_lobby_key_v4",
                isGroup = true
            )
            list.add(defaultRoom)
            saveRooms(context, list)
        }
        return list
    }

    @Synchronized
    fun saveRooms(context: Context, rooms: List<ChatRoom>) {
        val arr = JSONArray()
        for (r in rooms) {
            val obj = JSONObject()
            obj.put("id", r.id)
            obj.put("name", r.name)
            obj.put("inviteCode", r.inviteCode)
            obj.put("roomSecret", r.roomSecret)
            obj.put("isGroup", r.isGroup)
            obj.put("peerIp", r.peerIp)
            obj.put("peerPort", r.peerPort)
            obj.put("unreadCount", r.unreadCount)
            obj.put("channels", JSONArray(r.channels))
            obj.put("createdAt", r.createdAt)
            arr.put(obj)
        }
        PersistentVaultManager.saveDbJson(context, ROOMS_FILE, arr.toString())
        _messagesVersion.value = System.currentTimeMillis()
    }

    fun getRoomById(context: Context, roomId: String): ChatRoom? {
        return loadRooms(context).firstOrNull { it.id == roomId }
    }

    @Synchronized
    fun createRoom(context: Context, name: String, isGroup: Boolean = true, peerIp: String = "", peerPort: Int = 8765): ChatRoom {
        val rooms = loadRooms(context)
        if (!isGroup && peerIp.isNotBlank()) {
            val existing = rooms.firstOrNull { !it.isGroup && it.peerIp == peerIp }
            if (existing != null) return existing
        }
        val room = ChatRoom(
            name = name.trim(),
            isGroup = isGroup,
            peerIp = peerIp,
            peerPort = peerPort,
            channels = if (isGroup) listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية") else listOf("# عام", "🔊 مكالمة صوتية")
        )
        rooms.add(0, room)
        saveRooms(context, rooms)
        InternetSignalingClient.subscribeRoom(room.id)
        return room
    }

    @Synchronized
    fun joinRoomByInvite(context: Context, rawInput: String): ChatRoom {
        val trimmed = rawInput.trim()
        var roomId = trimmed.take(10)
        var roomName = "غرفة ($trimmed)"
        var secret = "mfhoom_shared_${trimmed.take(8)}"
        var code = trimmed.take(8).uppercase()
        var ip = ""
        var port = 8765

        try {
            if (trimmed.startsWith("mfhoom://")) {
                val uri = Uri.parse(trimmed)
                roomId = uri.getQueryParameter("room") ?: roomId
                secret = uri.getQueryParameter("key") ?: secret
                roomName = uri.getQueryParameter("name") ?: roomName
                code = roomId.take(6).uppercase()
            } else if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                roomId = obj.optString("id", obj.optString("code", roomId))
                roomName = obj.optString("name", roomName)
                code = obj.optString("code", code)
                secret = obj.optString("key", secret)
                ip = obj.optString("ip", "")
                port = obj.optInt("port", 8765)
            }
        } catch (_: Exception) {}

        val rooms = loadRooms(context)
        val existing = rooms.firstOrNull { it.id == roomId || it.inviteCode.equals(code, ignoreCase = true) }
        if (existing != null) return existing

        val joined = ChatRoom(
            id = roomId,
            name = roomName,
            inviteCode = code,
            roomSecret = secret,
            isGroup = true,
            peerIp = ip,
            peerPort = port
        )
        rooms.add(0, joined)
        saveRooms(context, rooms)
        InternetSignalingClient.subscribeRoom(joined.id)
        return joined
    }

    @Synchronized
    fun incrementUnread(context: Context, roomId: String) {
        val rooms = loadRooms(context)
        val updated = rooms.map { if (it.id == roomId) it.copy(unreadCount = it.unreadCount + 1) else it }
        saveRooms(context, updated)
    }

    @Synchronized
    fun markRoomAsRead(context: Context, roomId: String) {
        val rooms = loadRooms(context)
        val changed = rooms.any { it.id == roomId && it.unreadCount > 0 }
        if (changed) {
            val updated = rooms.map { if (it.id == roomId) it.copy(unreadCount = 0) else it }
            saveRooms(context, updated)
        }
        val allMsgs = loadAllMessages(context)
        var msgChanged = false
        val updatedMsgs = allMsgs.map { m ->
            if (m.roomId == roomId && !m.isOutgoing && m.deliveryState != DeliveryState.READ) {
                msgChanged = true
                m.copy(deliveryState = DeliveryState.READ)
            } else m
        }
        if (msgChanged) saveAllMessages(context, updatedMsgs)
    }

    @Synchronized
    fun loadAllMessages(context: Context): MutableList<ChatMessage> {
        val json = PersistentVaultManager.readDbJson(context, MESSAGES_FILE) ?: "[]"
        val list = mutableListOf<ChatMessage>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val typeStr = obj.optString("mediaType", "TEXT")
                val mType = try { ChatMessageType.valueOf(typeStr) } catch (_: Exception) { ChatMessageType.TEXT }
                val delStr = obj.optString("deliveryState", "SENT")
                val delState = try { DeliveryState.valueOf(delStr) } catch (_: Exception) { DeliveryState.SENT }
                val reactObj = obj.optJSONObject("reactions")
                val reactMap = mutableMapOf<String, Int>()
                if (reactObj != null) {
                    val keys = reactObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        reactMap[k] = reactObj.optInt(k, 1)
                    }
                }
                list.add(
                    ChatMessage(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        roomId = obj.optString("roomId", ""),
                        channelName = obj.optString("channelName", "# عام"),
                        senderId = obj.optString("senderId", ""),
                        senderName = obj.optString("senderName", "مستخدم"),
                        text = obj.optString("text", ""),
                        mediaType = mType,
                        mediaPath = obj.optString("mediaPath", ""),
                        mediaSize = obj.optLong("mediaSize", 0L),
                        timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                        isOutgoing = obj.optBoolean("isOutgoing", true),
                        deliveryState = delState,
                        replyToId = obj.optString("replyToId", ""),
                        replyPreview = obj.optString("replyPreview", ""),
                        reactions = reactMap
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun saveAllMessages(context: Context, messages: List<ChatMessage>) {
        val arr = JSONArray()
        for (m in messages.takeLast(1200)) {
            val obj = JSONObject()
            obj.put("id", m.id)
            obj.put("roomId", m.roomId)
            obj.put("channelName", m.channelName)
            obj.put("senderId", m.senderId)
            obj.put("senderName", m.senderName)
            obj.put("text", m.text)
            obj.put("mediaType", m.mediaType.name)
            obj.put("mediaPath", m.mediaPath)
            obj.put("mediaSize", m.mediaSize)
            obj.put("timestamp", m.timestamp)
            obj.put("isOutgoing", m.isOutgoing)
            obj.put("deliveryState", m.deliveryState.name)
            obj.put("replyToId", m.replyToId)
            obj.put("replyPreview", m.replyPreview)
            val rObj = JSONObject()
            m.reactions.forEach { (k, v) -> rObj.put(k, v) }
            obj.put("reactions", rObj)
            arr.put(obj)
        }
        PersistentVaultManager.saveDbJson(context, MESSAGES_FILE, arr.toString())
        _messagesVersion.value = System.currentTimeMillis()
    }

    fun loadMessages(context: Context, roomId: String, channelName: String? = null): List<ChatMessage> {
        return loadAllMessages(context).filter {
            it.roomId == roomId && (channelName == null || it.channelName == channelName)
        }
    }

    fun getLastMessageForRoom(context: Context, roomId: String): ChatMessage? {
        return loadAllMessages(context).lastOrNull { it.roomId == roomId }
    }

    fun countAllMessages(context: Context): Int = loadAllMessages(context).size

    @Synchronized
    fun addMessage(context: Context, msg: ChatMessage) {
        addMessageIfAbsent(context, msg)
    }

    @Synchronized
    fun addMessageIfAbsent(context: Context, msg: ChatMessage): Boolean {
        val all = loadAllMessages(context)
        if (all.any { it.id == msg.id }) return false
        all.add(msg)
        saveAllMessages(context, all)
        return true
    }

    fun getLastTimestampForRoom(context: Context, roomId: String): Long {
        return loadAllMessages(context)
            .filter { it.roomId == roomId }
            .maxOfOrNull { it.timestamp } ?: 0L
    }

    fun getRecentMessageIdsForRoom(context: Context, roomId: String, limit: Int = 50): List<String> {
        return loadAllMessages(context)
            .filter { it.roomId == roomId }
            .takeLast(limit)
            .map { it.id }
    }

    @Synchronized
    fun addReaction(context: Context, messageId: String, emoji: String) {
        val all = loadAllMessages(context)
        val updated = all.map { m ->
            if (m.id == messageId) {
                val map = m.reactions.toMutableMap()
                map[emoji] = (map[emoji] ?: 0) + 1
                m.copy(reactions = map)
            } else m
        }
        saveAllMessages(context, updated)
    }

    @Synchronized
    fun markOutgoingRead(context: Context, roomId: String) {
        val all = loadAllMessages(context)
        var changed = false
        val updated = all.map { m ->
            if (m.roomId == roomId && m.isOutgoing && m.deliveryState != DeliveryState.READ) {
                changed = true
                m.copy(deliveryState = DeliveryState.READ)
            } else m
        }
        if (changed) saveAllMessages(context, updated)
    }

    @Synchronized
    fun deleteMessage(context: Context, messageId: String) {
        val all = loadAllMessages(context)
        val target = all.firstOrNull { it.id == messageId }
        if (target != null && target.mediaPath.isNotBlank()) {
            try { File(target.mediaPath).delete() } catch (_: Exception) {}
        }
        all.removeAll { it.id == messageId }
        saveAllMessages(context, all)
    }

    @Synchronized
    fun deleteMediaByTypeInRoom(context: Context, roomId: String, targetType: ChatMessageType): Long {
        val all = loadAllMessages(context)
        var freed = 0L
        val updated = all.map { m ->
            if (m.roomId == roomId && m.mediaType == targetType && m.mediaPath.isNotBlank()) {
                val f = File(m.mediaPath)
                if (f.exists()) {
                    freed += f.length()
                    f.delete()
                }
                m.copy(mediaPath = "", mediaSize = 0L, text = "[تم حذف الوسائط لتوفير المساحة]")
            } else m
        }
        saveAllMessages(context, updated)
        return freed
    }

    @Synchronized
    fun clearMessagesAndMediaKeepRoom(context: Context, roomId: String): Long {
        val all = loadAllMessages(context)
        var freed = 0L
        val remaining = mutableListOf<ChatMessage>()
        for (m in all) {
            if (m.roomId == roomId) {
                if (m.mediaPath.isNotBlank()) {
                    val f = File(m.mediaPath)
                    if (f.exists()) {
                        freed += f.length()
                        f.delete()
                    }
                }
            } else {
                remaining.add(m)
            }
        }
        saveAllMessages(context, remaining)
        return freed
    }

    fun saveMediaBytesToVault(context: Context, fileName: String, type: ChatMessageType, data: ByteArray): File {
        val dir = when (type) {
            ChatMessageType.VIDEO -> PersistentVaultManager.getMediaVideosDir(context)
            ChatMessageType.AUDIO -> PersistentVaultManager.getMediaAudioDir(context)
            else -> PersistentVaultManager.getMediaImagesDir(context)
        }
        val safe = fileName.replace("[\\\\/:*?\"<>|]".toRegex(), "_")
        val dest = File(dir, "${System.currentTimeMillis()}_$safe")
        dest.writeBytes(data)
        return dest
    }
}
