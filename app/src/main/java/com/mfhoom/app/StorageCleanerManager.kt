package com.mfhoom.app

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File
import java.util.Locale

data class StorageOverview(
    val totalVaultBytes: Long,
    val freeDeviceBytes: Long,
    val totalDeviceBytes: Long,
    val videosBytes: Long,
    val imagesBytes: Long,
    val audioBytes: Long,
    val downloadedMediaBytes: Long,
    val tempCacheBytes: Long
)

data class ChatStorageBreakdown(
    val roomId: String,
    val roomName: String,
    val isGroup: Boolean,
    val videosBytes: Long,
    val imagesBytes: Long,
    val audioBytes: Long,
    val messagesCount: Int,
    val totalBytes: Long
)

object StorageCleanerManager {

    enum class MediaCategory { VIDEOS, IMAGES, AUDIO }

    fun getStorageOverview(context: Context): StorageOverview {
        val vaultVideos = dirSize(PersistentVaultManager.getMediaVideosDir(context))
        val vaultImages = dirSize(PersistentVaultManager.getMediaImagesDir(context))
        val vaultAudio  = dirSize(PersistentVaultManager.getMediaAudioDir(context))
        val vaultDb     = dirSize(PersistentVaultManager.getDbDir(context)) +
            dirSize(PersistentVaultManager.getCookiesDir(context))

        val dlMovies   = dirSize(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "MFHOOM"))
        val dlMusic    = dirSize(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "MFHOOM"))
        val dlPictures = dirSize(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "MFHOOM"))
        val dlReceived = dirSize(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MFHOOM"))
        val downloadedTotal = dlMovies + dlMusic + dlPictures + dlReceived

        val cacheBytes = dirSize(context.cacheDir) + (context.externalCacheDir?.let { dirSize(it) } ?: 0L)
        val totalVault = vaultVideos + vaultImages + vaultAudio + vaultDb

        var freeBytes = 0L
        var totalDevice = 0L
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            freeBytes = stat.availableBytes
            totalDevice = stat.totalBytes
        } catch (_: Exception) {}

        return StorageOverview(
            totalVaultBytes = totalVault,
            freeDeviceBytes = freeBytes,
            totalDeviceBytes = totalDevice,
            videosBytes = vaultVideos + dlMovies,
            imagesBytes = vaultImages + dlPictures,
            audioBytes = vaultAudio + dlMusic,
            downloadedMediaBytes = downloadedTotal,
            tempCacheBytes = cacheBytes
        )
    }

    fun getPerChatBreakdown(context: Context): List<ChatStorageBreakdown> {
        val rooms = ChatRepository.loadRooms(context)
        val list = mutableListOf<ChatStorageBreakdown>()
        for (room in rooms) {
            val msgs = ChatRepository.loadMessages(context, room.id)
            var vidBytes = 0L
            var imgBytes = 0L
            var audBytes = 0L
            for (m in msgs) {
                val path = m.mediaPath
                if (path.isNotBlank()) {
                    val f = File(path)
                    if (f.exists()) {
                        val sz = f.length()
                        when (m.mediaType) {
                            ChatMessageType.VIDEO -> vidBytes += sz
                            ChatMessageType.IMAGE -> imgBytes += sz
                            ChatMessageType.AUDIO -> audBytes += sz
                            else -> {}
                        }
                    }
                }
            }
            list.add(
                ChatStorageBreakdown(
                    roomId = room.id,
                    roomName = room.name,
                    isGroup = room.isGroup,
                    videosBytes = vidBytes,
                    imagesBytes = imgBytes,
                    audioBytes = audBytes,
                    messagesCount = msgs.size,
                    totalBytes = vidBytes + imgBytes + audBytes
                )
            )
        }
        return list.sortedByDescending { it.totalBytes }
    }

    fun deleteChatCategory(context: Context, roomId: String, category: MediaCategory): Long {
        val targetType = when (category) {
            MediaCategory.VIDEOS -> ChatMessageType.VIDEO
            MediaCategory.IMAGES -> ChatMessageType.IMAGE
            MediaCategory.AUDIO  -> ChatMessageType.AUDIO
        }
        return ChatRepository.deleteMediaByTypeInRoom(context, roomId, targetType)
    }

    /**
     * Deletes all local media files and message cache for a specific chat/room
     * WHILE strictly preserving room/group membership, peer keys, and channels.
     */
    fun clearChatDataKeepGroup(context: Context, roomId: String): Long {
        return ChatRepository.clearMessagesAndMediaKeepRoom(context, roomId)
    }

    fun deleteCategoryAcrossAllChats(context: Context, category: MediaCategory): Long {
        var freed = 0L
        for (room in ChatRepository.loadRooms(context)) {
            freed += deleteChatCategory(context, room.id, category)
        }
        return freed
    }

    fun cleanTempCache(context: Context): Long {
        val before = dirSize(context.cacheDir) + (context.externalCacheDir?.let { dirSize(it) } ?: 0L)
        deleteChildren(context.cacheDir)
        context.externalCacheDir?.let { deleteChildren(it) }
        return before
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "0 MB"
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 0.1 -> String.format(Locale.US, "%.1f MB", mb)
            else -> String.format(Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
        }
    }

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var total = 0L
        dir.listFiles()?.forEach { child ->
            total += if (child.isDirectory) dirSize(child) else child.length()
        }
        return total
    }

    private fun deleteChildren(dir: File) {
        if (!dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                deleteChildren(child)
            }
            child.delete()
        }
    }
}
