package com.mfhoom.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

data class PendingNotifMessage(
    val roomId: String,
    val roomName: String,
    val senderName: String,
    val text: String,
    val timestamp: Long
)

object NotificationHelper {

    const val MSG_CHANNEL_ID = "mfhoom_messages_v4"
    private const val CALL_CHANNEL_ID = "mfhoom_incoming_calls_v4"
    private const val CALL_NOTIFICATION_ID = 5001
    private const val SUMMARY_NOTIFICATION_ID = 5999
    private const val MESSAGES_GROUP = "com.mfhoom.app.MESSAGES_GROUP"
    private const val WHATSAPP_EMERALD_ACCENT = 0xFF25D366.toInt()

    const val KEY_TEXT_REPLY = "key_text_reply"
    const val ACTION_REPLY = "com.mfhoom.app.ACTION_INLINE_REPLY"
    const val ACTION_MARK_READ = "com.mfhoom.app.ACTION_MARK_AS_READ"
    const val EXTRA_ROOM_ID = "extra_room_id"
    const val EXTRA_NOTIF_ID = "extra_notif_id"

    private val roomUnreadHistory = ConcurrentHashMap<String, CopyOnWriteArrayList<PendingNotifMessage>>()
    private val globalUnreadHistory = CopyOnWriteArrayList<PendingNotifMessage>()

    fun ensureAllChannels(context: Context) {
        ensureMessageChannel(context)
        ensureCallChannel(context)
    }

    fun showIncomingMessageNotification(
        context: Context,
        roomId: String,
        roomName: String,
        senderName: String,
        messageText: String,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        // Strict In-Chat Suppression
        if (ActiveSessionTracker.isViewingRoom(roomId)) return

        ensureMessageChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifId = abs(roomId.hashCode()) % 10000 + 6000

        val item = PendingNotifMessage(roomId, roomName, senderName, messageText, timestampMs)
        val list = roomUnreadHistory.getOrPut(roomId) { CopyOnWriteArrayList() }
        list.add(item)
        while (list.size > 6) list.removeAt(0)

        globalUnreadHistory.add(item)
        while (globalUnreadHistory.size > 30) globalUnreadHistory.removeAt(0)

        val mePerson = Person.Builder()
            .setName(IdentityManager.getDeviceName(context))
            .build()

        val style = NotificationCompat.MessagingStyle(mePerson)
            .setConversationTitle(roomName)
            .setGroupConversation(true)

        for (m in list) {
            val avatar = createAvatarBitmap(m.senderName)
            val senderPerson = Person.Builder()
                .setName(m.senderName)
                .setIcon(IconCompat.createWithBitmap(avatar))
                .build()
            style.addMessage(m.text, m.timestamp, senderPerson)
        }

        val openIntent = Intent(context, ChatRoomActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ChatRoomActivity.EXTRA_ROOM_ID, roomId)
            putExtra(ChatRoomActivity.EXTRA_ROOM_NAME, roomName)
        }
        val openPi = PendingIntent.getActivity(
            context,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("رد")
            .build()

        val replyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_REPLY
            putExtra(EXTRA_ROOM_ID, roomId)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val replyPi = PendingIntent.getBroadcast(
            context,
            notifId + 1,
            replyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        )
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_notification_mfhoom,
            "رد",
            replyPi
        ).addRemoteInput(remoteInput).build()

        val readIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_MARK_READ
            putExtra(EXTRA_ROOM_ID, roomId)
            putExtra(EXTRA_NOTIF_ID, notifId)
        }
        val readPi = PendingIntent.getBroadcast(
            context,
            notifId + 2,
            readIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val readAction = NotificationCompat.Action.Builder(
            android.R.drawable.checkbox_on_background,
            "تحديد كمقروء",
            readPi
        ).build()

        val notification = NotificationCompat.Builder(context, MSG_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_mfhoom)
            .setColor(WHATSAPP_EMERALD_ACCENT)
            .setStyle(style)
            .setGroup(MESSAGES_GROUP)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(replyAction)
            .addAction(readAction)
            .build()

        nm.notify(notifId, notification)
        updateBundledSummaryNotification(context, nm)
    }

    /**
     * Triggered after offline reconnect catch-up sync to bundle missed messages nicely.
     */
    fun showMissedMessagesSummary(context: Context, recovered: List<ChatMessage>) {
        val visible = recovered.filter { !ActiveSessionTracker.isViewingRoom(it.roomId) }
        if (visible.isEmpty()) return

        ensureMessageChannel(context)
        for (m in visible) {
            val room = ChatRepository.getRoomById(context, m.roomId)
            val preview = if (m.mediaType == ChatMessageType.TEXT) m.text else "📎 ${m.text}"
            showIncomingMessageNotification(
                context = context,
                roomId = m.roomId,
                roomName = room?.name ?: m.senderName,
                senderName = m.senderName,
                messageText = preview,
                timestampMs = m.timestamp
            )
        }
    }

    private fun updateBundledSummaryNotification(context: Context, nm: NotificationManager) {
        if (globalUnreadHistory.size < 2) return

        val totalCount = globalUnreadHistory.size
        val inboxStyle = NotificationCompat.InboxStyle()
            .setBigContentTitle("مفهوم • لديك $totalCount رسائل جديدة")
        val latest5 = globalUnreadHistory.takeLast(5)
        for (m in latest5) {
            inboxStyle.addLine("${m.senderName} (${m.roomName}): ${m.text.take(60)}")
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            SUMMARY_NOTIFICATION_ID,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summary = NotificationCompat.Builder(context, MSG_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_mfhoom)
            .setColor(WHATSAPP_EMERALD_ACCENT)
            .setContentTitle("مفهوم • لديك $totalCount رسائل جديدة")
            .setContentText("لديك $totalCount رسائل غير مقروءة عبر الغرف")
            .setNumber(totalCount)
            .setStyle(inboxStyle)
            .setGroup(MESSAGES_GROUP)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()

        nm.notify(SUMMARY_NOTIFICATION_ID, summary)
    }

    fun showIncomingCallNotification(context: Context, roomId: String, roomName: String, callerName: String) {
        ensureCallChannel(context)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val fullScreenIntent = Intent(context, VoiceCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(VoiceCallActivity.EXTRA_ROOM_ID, roomId)
            putExtra(VoiceCallActivity.EXTRA_ROOM_NAME, roomName)
            putExtra(VoiceCallActivity.EXTRA_CALLER_NAME, callerName)
            putExtra(VoiceCallActivity.EXTRA_INCOMING, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            CALL_NOTIFICATION_ID,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CALL_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_mfhoom)
            .setColor(WHATSAPP_EMERALD_ACCENT)
            .setContentTitle("📞 مكالمة صوتية مشفرة واردة")
            .setContentText("$callerName • $roomName")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(pi, true)
            .setAutoCancel(true)
            .build()

        nm.notify(CALL_NOTIFICATION_ID, notif)
    }

    fun cancelCallNotification(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(CALL_NOTIFICATION_ID)
    }

    fun cancelMessageNotification(context: Context, roomId: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifId = abs(roomId.hashCode()) % 10000 + 6000
        nm.cancel(notifId)
        roomUnreadHistory.remove(roomId)
        globalUnreadHistory.removeAll { it.roomId == roomId }
        if (globalUnreadHistory.size < 2) {
            nm.cancel(SUMMARY_NOTIFICATION_ID)
        } else {
            updateBundledSummaryNotification(context, nm)
        }
    }

    private fun createAvatarBitmap(name: String): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val colors = intArrayOf(
            Color.parseColor("#5865F2"),
            Color.parseColor("#25D366"),
            Color.parseColor("#00B0FF"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#EC4899")
        )
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colors[abs(name.hashCode()) % colors.size]
        }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val letter = name.trim().take(1).uppercase().ifEmpty { "M" }
        val yPos = (canvas.height / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
        canvas.drawText(letter, size / 2f, yPos, textPaint)
        return bmp
    }

    private fun ensureMessageChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                MSG_CHANNEL_ID,
                context.getString(R.string.msg_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.msg_channel_desc)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 180, 100, 180)
                setShowBadge(true)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun ensureCallChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CALL_CHANNEL_ID,
                context.getString(R.string.voice_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.voice_channel_desc)
                enableVibration(true)
            }
            nm.createNotificationChannel(ch)
        }
    }
}
