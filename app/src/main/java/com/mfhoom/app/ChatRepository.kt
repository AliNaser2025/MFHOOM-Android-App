package com.mfhoom.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class ChatMessageType { TEXT, IMAGE, VIDEO, AUDIO }

data class ChatRoom(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val inviteCode: String = UUID.randomUUID().toString().take(6).uppercase(),
    val isGroup: Boolean = true,
    val peerIp: String = "",
    val peerPort: Int = 8765,
    val channels: List<String> = listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية"),
    val createdAt: Long = System.currentTimeMillis()
)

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
    val isOutgoing: Boolean = true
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
                        id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                        name = obj.optString("name", "غرفة مفهوم"),
                        inviteCode = obj.optString("inviteCode", "MFH001"),
                        isGroup = obj.optBoolean("isGroup", true),
                        peerIp = obj.optString("peerIp", ""),
                        peerPort = obj.optInt("peerPort", 8765),
                        channels = channels,
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {}

        // Ensure at least a default Lobby room exists on first use
        if (list.isEmpty()) {
            val defaultRoom = ChatRoom(
                id = "general_lobby",
                name = "مجتمع مفهوم الرئيسي",
                inviteCode = "MFHOOM",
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
            obj.put("isGroup", r.isGroup)
            obj.put("peerIp", r.peerIp)
            obj.put("peerPort", r.peerPort)
            obj.put("channels", JSONArray(r.channels))
            obj.put("createdAt", r.createdAt)
            arr.put(obj)
        }
        PersistentVaultManager.saveDbJson(context, ROOMS_FILE, arr.toString())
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
            channels = if (isGroup) listOf("# عام", "# وسائط", "🔊 الغرفة الصوتية") else listOf("# محادثة مباشرة", "🔊 مكالمة صوتية")
        )
        rooms.add(0, room)
        saveRooms(context, rooms)
        return room
    }

    @Synchronized
    fun joinRoomByInvite(context: Context, codeOrJson: String): ChatRoom {
        val trimmed = codeOrJson.trim()
        var roomName = "غرفة ($trimmed)"
        var code = trimmed.take(8).uppercase()
        var ip = ""
        var port = 8765
        try {
            if (trimmed.startsWith("{")) {
                val obj = JSONObject(trimmed)
                roomName = obj.optString("name", roomName)
                code = obj.optString("code", code)
                ip = obj.optString("ip", "")
                port = obj.optInt("port", 8765)
            }
        } catch (_: Exception) {}

        val rooms = loadRooms(context)
        val existing = rooms.firstOrNull { it.inviteCode.equals(code, ignoreCase = true) }
        if (existing != null) return existing

        val joined = ChatRoom(
            name = roomName,
            inviteCode = code,
            isGroup = true,
            peerIp = ip,
            peerPort = port
        )
        rooms.add(0, joined)
        saveRooms(context, rooms)
        return joined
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
                        isOutgoing = obj.optBoolean("isOutgoing", true)
                    )
                )
            }
        } catch (_: Exception) {}
        return list
    }

    @Synchronized
    fun saveAllMessages(context: Context, messages: List<ChatMessage>) {
        val arr = JSONArray()
        for (m in messages.takeLast(1000)) {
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

    fun countAllMessages(context: Context): Int = loadAllMessages(context).size

    @Synchronized
    fun addMessage(context: Context, msg: ChatMessage) {
        val all = loadAllMessages(context)
        all.add(msg)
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
