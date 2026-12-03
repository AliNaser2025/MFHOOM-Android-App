package com.mfhoom.app

/**
 * Thread-safe tracker of the currently open chat room so notifications
 * are strictly suppressed when the user is actively viewing that room.
 */
object ActiveSessionTracker {
    @Volatile
    var currentOpenRoomId: String? = null

    fun isViewingRoom(roomId: String): Boolean {
        val current = currentOpenRoomId ?: return false
        return current == roomId
    }
}
