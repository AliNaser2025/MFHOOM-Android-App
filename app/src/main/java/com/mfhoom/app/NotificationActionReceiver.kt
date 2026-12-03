package com.mfhoom.app

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val roomId = intent.getStringExtra(NotificationHelper.EXTRA_ROOM_ID) ?: return
        val notifId = intent.getIntExtra(NotificationHelper.EXTRA_NOTIF_ID, 0)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        when (intent.action) {
            NotificationHelper.ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val replyText = results?.getCharSequence(NotificationHelper.KEY_TEXT_REPLY)?.toString()?.trim()
                if (!replyText.isNullOrEmpty()) {
                    val msg = ChatMessage(
                        roomId = roomId,
                        channelName = "# عام",
                        senderId = IdentityManager.getDeviceId(context),
                        senderName = IdentityManager.getDeviceName(context),
                        text = replyText,
                        mediaType = ChatMessageType.TEXT,
                        isOutgoing = true
                    )
                    ChatRepository.addMessage(context, msg)
                    ChatRepository.markRoomAsRead(context, roomId)
                    val room = ChatRepository.getRoomById(context, roomId)
                    if (room != null) {
                        HybridTransportManager.sendChatMessage(context, room, msg)
                        HybridTransportManager.sendReadReceipt(context, room)
                    }
                }
                if (notifId != 0) nm.cancel(notifId)
            }
            NotificationHelper.ACTION_MARK_READ -> {
                ChatRepository.markRoomAsRead(context, roomId)
                val room = ChatRepository.getRoomById(context, roomId)
                if (room != null) {
                    HybridTransportManager.sendReadReceipt(context, room)
                }
                if (notifId != 0) nm.cancel(notifId)
            }
        }
    }
}
