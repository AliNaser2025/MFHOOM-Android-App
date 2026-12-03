package com.mfhoom.app

import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatRoomActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOM_ID      = "extra_room_id"
        const val EXTRA_ROOM_NAME    = "extra_room_name"
        const val EXTRA_CHANNEL_NAME = "extra_channel_name"
        const val EXTRA_PEER_IP      = "extra_peer_ip"
        const val EXTRA_PEER_PORT    = "extra_peer_port"
    }

    private lateinit var btnBackChat: Button
    private lateinit var tvChatRoomTitle: TextView
    private lateinit var tvChatChannelSub: TextView
    private lateinit var btnStartVoiceCall: Button
    private lateinit var svChatMessages: ScrollView
    private lateinit var llChatMessages: LinearLayout
    private lateinit var btnAttachMedia: Button
    private lateinit var etChatMessage: EditText
    private lateinit var btnSendMessage: Button

    private var roomId = ""
    private var roomName = ""
    private var channelName = "# عام"
    private var peerIp = ""
    private var peerPort = 8765

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            handlePickedMedia(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat_room)

        roomId      = intent.getStringExtra(EXTRA_ROOM_ID) ?: "general_lobby"
        roomName    = intent.getStringExtra(EXTRA_ROOM_NAME) ?: "غرفة مفهوم"
        channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME) ?: "# عام"
        peerIp      = intent.getStringExtra(EXTRA_PEER_IP) ?: ""
        peerPort    = intent.getIntExtra(EXTRA_PEER_PORT, 8765)

        btnBackChat       = findViewById(R.id.btnBackChat)
        tvChatRoomTitle   = findViewById(R.id.tvChatRoomTitle)
        tvChatChannelSub  = findViewById(R.id.tvChatChannelSub)
        btnStartVoiceCall = findViewById(R.id.btnStartVoiceCall)
        svChatMessages    = findViewById(R.id.svChatMessages)
        llChatMessages    = findViewById(R.id.llChatMessages)
        btnAttachMedia    = findViewById(R.id.btnAttachMedia)
        etChatMessage     = findViewById(R.id.etChatMessage)
        btnSendMessage    = findViewById(R.id.btnSendMessage)

        tvChatRoomTitle.text = roomName
        tvChatChannelSub.text = channelName

        btnBackChat.setOnClickListener { finish() }

        btnStartVoiceCall.setOnClickListener {
            val intent = Intent(this, VoiceCallActivity::class.java).apply {
                putExtra(VoiceCallActivity.EXTRA_ROOM_ID, roomId)
                putExtra(VoiceCallActivity.EXTRA_ROOM_NAME, roomName)
                putExtra(VoiceCallActivity.EXTRA_PEER_IP, peerIp)
                putExtra(VoiceCallActivity.EXTRA_PEER_PORT, peerPort)
            }
            startActivity(intent)
        }

        btnAttachMedia.setOnClickListener {
            pickMediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }

        btnSendMessage.setOnClickListener { sendTextMessage() }

        lifecycleScope.launch {
            ChatRepository.messagesVersion.collect {
                renderMessages()
            }
        }
        renderMessages()
    }

    private fun sendTextMessage() {
        val text = etChatMessage.text.toString().trim()
        if (text.isEmpty()) return
        etChatMessage.setText("")

        val msg = ChatMessage(
            roomId = roomId,
            channelName = channelName,
            senderId = IdentityManager.getDeviceId(this),
            senderName = IdentityManager.getDeviceName(this),
            text = text,
            mediaType = ChatMessageType.TEXT,
            isOutgoing = true
        )
        ChatRepository.addMessage(this, msg)

        val targets = resolveTargets()
        if (targets.isNotEmpty()) {
            LocalTransferServer.sendTextToDevices(targets, text) { _, _ -> }
        }
        if (P2pDirectManager.isConnected()) {
            P2pDirectManager.sendText(text)
        }
    }

    private fun handlePickedMedia(uri: Uri) {
        try {
            val mime = contentResolver.getType(uri) ?: ""
            val isVideo = mime.startsWith("video/")
            val mediaType = if (isVideo) ChatMessageType.VIDEO else ChatMessageType.IMAGE

            var fileName = if (isVideo) "video_${System.currentTimeMillis()}.mp4" else "image_${System.currentTimeMillis()}.jpg"
            contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val idx = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) fileName = it.getString(idx) ?: fileName
                }
            }

            val bytes = contentResolver.openInputStream(uri)?.readBytes() ?: return
            val savedFile = ChatRepository.saveMediaBytesToVault(this, fileName, mediaType, bytes)

            val msg = ChatMessage(
                roomId = roomId,
                channelName = channelName,
                senderId = IdentityManager.getDeviceId(this),
                senderName = IdentityManager.getDeviceName(this),
                text = fileName,
                mediaType = mediaType,
                mediaPath = savedFile.absolutePath,
                mediaSize = savedFile.length(),
                isOutgoing = true
            )
            ChatRepository.addMessage(this, msg)

            val targets = resolveTargets()
            if (targets.isNotEmpty()) {
                LocalTransferServer.sendFilesToDevices(
                    context = this,
                    devices = targets,
                    fileUris = listOf(uri),
                    onProgress = { _, _, _, _ -> },
                    onComplete = { _, _ -> }
                )
            }
            if (P2pDirectManager.isConnected()) {
                P2pDirectManager.sendFile(this, uri) { _, _ -> }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر إرسال الوسائط: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveTargets(): List<DiscoveredDevice> {
        return if (peerIp.isNotBlank()) {
            listOf(DiscoveredDevice(id = roomId, name = roomName, type = "PEER", ip = peerIp, port = peerPort))
        } else {
            LanDiscoveryManager.getDiscoveredDevices()
        }
    }

    private fun renderMessages() {
        llChatMessages.removeAllViews()
        val msgs = ChatRepository.loadMessages(this, roomId, channelName)
        val df = SimpleDateFormat("HH:mm", Locale.getDefault())

        if (msgs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "👋 ابدأ المحادثة هنا! الرسائل والصور والفيديوهات تحفظ تلقائياً في خزنة مفهوم الدائمة."
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(24, 48, 24, 48)
            }
            llChatMessages.addView(empty)
            return
        }

        for (m in msgs) {
            llChatMessages.addView(buildMessageBubble(m, df))
        }
        svChatMessages.post { svChatMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun buildMessageBubble(msg: ChatMessage, df: SimpleDateFormat): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (msg.isOutgoing) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10.dp() }
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(if (msg.isOutgoing) R.drawable.bg_bubble_outgoing else R.drawable.bg_bubble_incoming)
            setPadding(12.dp(), 9.dp(), 12.dp(), 9.dp())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val tvSender = TextView(this).apply {
            text = "${msg.senderName} • ${df.format(Date(msg.timestamp))}"
            setTextColor(if (msg.isOutgoing) Color.parseColor("#E0E7FF") else Color.parseColor("#00E676"))
            textSize = 10f
        }
        bubble.addView(tvSender)

        if (msg.mediaPath.isNotBlank() && File(msg.mediaPath).exists()) {
            val file = File(msg.mediaPath)
            if (msg.mediaType == ChatMessageType.IMAGE) {
                val iv = ImageView(this).apply {
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    setImageBitmap(BitmapFactory.decodeFile(file.absolutePath, opts))
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = LinearLayout.LayoutParams(210.dp(), 150.dp()).apply {
                        topMargin = 6.dp()
                        bottomMargin = 4.dp()
                    }
                    setOnClickListener { showImagePreviewDialog(file) }
                }
                bubble.addView(iv)
            } else if (msg.mediaType == ChatMessageType.VIDEO || msg.mediaType == ChatMessageType.AUDIO) {
                val btnPlay = Button(this).apply {
                    text = "▶ تشغيل (${StorageCleanerManager.formatSize(msg.mediaSize)})"
                    textSize = 12f
                    setBackgroundColor(Color.parseColor("#0D1117"))
                    setTextColor(Color.parseColor("#00E676"))
                    setOnClickListener {
                        val intent = Intent(this@ChatRoomActivity, PlayerActivity::class.java).apply {
                            putExtra(PlayerActivity.EXTRA_FILE_PATH, file.absolutePath)
                            putExtra(PlayerActivity.EXTRA_TITLE, msg.text)
                        }
                        startActivity(intent)
                    }
                }
                bubble.addView(btnPlay)
            }
        }

        if (msg.text.isNotBlank()) {
            val tvBody = TextView(this).apply {
                text = msg.text
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(0, 4.dp(), 0, 0)
            }
            bubble.addView(tvBody)
        }

        outer.addView(bubble)
        return outer
    }

    private fun showImagePreviewDialog(file: File) {
        val iv = ImageView(this).apply {
            setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            adjustViewBounds = true
        }
        AlertDialog.Builder(this)
            .setView(iv)
            .setPositiveButton("إغلاق", null)
            .show()
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()
}
