package com.mfhoom.app

import java.io.File

data class PlaylistEntry(
    val title: String,
    val filePath: String
)

object PlaylistManager {

    private val queue = mutableListOf<PlaylistEntry>()
    var currentIndex: Int = 0
        private set

    @Synchronized
    fun setSingle(title: String, filePath: String) {
        queue.clear()
        queue.add(PlaylistEntry(title, filePath))
        currentIndex = 0
    }

    @Synchronized
    fun setQueue(entries: List<PlaylistEntry>, startIndex: Int = 0) {
        queue.clear()
        queue.addAll(entries.filter { File(it.filePath).exists() })
        currentIndex = if (queue.isEmpty()) 0 else startIndex.coerceIn(0, queue.size - 1)
    }

    @Synchronized
    fun addToQueue(entry: PlaylistEntry) {
        if (queue.none { it.filePath == entry.filePath }) {
            queue.add(entry)
        }
    }

    @Synchronized
    fun getQueue(): List<PlaylistEntry> = queue.toList()

    @Synchronized
    fun current(): PlaylistEntry? = queue.getOrNull(currentIndex)

    @Synchronized
    fun hasNext(): Boolean = currentIndex + 1 < queue.size

    @Synchronized
    fun hasPrevious(): Boolean = currentIndex - 1 >= 0

    @Synchronized
    fun next(): PlaylistEntry? {
        if (hasNext()) {
            currentIndex++
            return queue[currentIndex]
        }
        return null
    }

    @Synchronized
    fun previous(): PlaylistEntry? {
        if (hasPrevious()) {
            currentIndex--
            return queue[currentIndex]
        }
        return null
    }
}
