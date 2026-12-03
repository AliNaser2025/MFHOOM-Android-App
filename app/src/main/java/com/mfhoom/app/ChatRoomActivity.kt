package com.mfhoom.app

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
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
        private const val REQ_MIC    = 4102
    }

    private lateinit var btnBackChat: Button
    private lateinit var tvChatAvatar: TextView
    private lateinit var tvChatRoomTitle: TextView
    private lateinit var tvChatChannelSub: TextView
    private lateinit var btnStartVoiceCall: Button
    private lateinit var btnRoomMenu: Button
    private lateinit var svChatMessages: ScrollView
    private lateinit var llChatMessages: LinearLayout
    private lateinit var llActiveReplyBanner: LinearLayout
    private lateinit var tvActiveReplyText: TextView
    private lateinit var btnCancelReply: Button
    private lateinit var btnAttachMedia: Button
    private lateinit var etChatMessage: EditText
    private lateinit var btnVoiceNoteRecord: Button
    private lateinit var btnSendMessage: Button

    private var roomId = ""
    private var roomName = ""
    private var channelName = "# عام"
    private var peerIp = ""
    private var peerPort = 8765

    private var replyToMessage: ChatMessage? = null
    private var lastTypingSentAt = 0L

    private var mediaRecorder: MediaRecorder? = null
    private var voiceRecordingFile: File? = null
    private var isRecordingVoice = false
    private var activeVoicePlayer: MediaPlayer? = null

    private val pickMediaLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) handlePickedMedia(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat_room)

        roomId      = intent.getStringExtra(EXTRA_ROOM_ID) ?: "general_lobby"
        roomName    = intent.getStringExtra(EXTRA_ROOM_NAME) ?: "غرفة مفهوم"
        channelName = intent.getStringExtra(EXTRA_CHANNEL_NAME) ?: "# عام"
        peerIp      = intent.getStringExtra(EXTRA_PEER_IP) ?: ""
        peerPort    = intent.getIntExtra(EXTRA_PEER_PORT, 8765)

        btnBackChat         = findViewById(R.id.btnBackChat)
        tvChatAvatar        = findViewById(R.id.tvChatAvatar)
        tvChatRoomTitle     = findViewById(R.id.tvChatRoomTitle)
        tvChatChannelSub    = findViewById(R.id.tvChatChannelSub)
        btnStartVoiceCall   = findViewById(R.id.btnStartVoiceCall)
        btnRoomMenu         = findViewById(R.id.btnRoomMenu)
        svChatMessages      = findViewById(R.id.svChatMessages)
        llChatMessages      = findViewById(R.id.llChatMessages)
        llActiveReplyBanner = findViewById(R.id.llActiveReplyBanner)
        tvActiveReplyText   = findViewById(R.id.tvActiveReplyText)
        btnCancelReply      = findViewById(R.id.btnCancelReply)
        btnAttachMedia      = findViewById(R.id.btnAttachMedia)
        etChatMessage       = findViewById(R.id.etChatMessage)
        btnVoiceNoteRecord  = findViewById(R.id.btnVoiceNoteRecord)
        btnSendMessage      = findViewById(R.id.btnSendMessage)

        tvChatAvatar.text = roomName.take(2).uppercase()
        tvChatRoomTitle.text = roomName
        tvChatChannelSub.text = "متصل الآن • 4G/5G + LAN"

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

        btnRoomMenu.setOnClickListener { showRoomOptionsMenu() }

        btnCancelReply.setOnClickListener {
            replyToMessage = null
            llActiveReplyBanner.visibility = View.GONE
        }

        btnAttachMedia.setOnClickListener {
            pickMediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        }

        btnSendMessage.setOnClickListener { sendTextMessage() }

        btnVoiceNoteRecord.setOnClickListener { toggleVoiceNoteRecording() }

        etChatMessage.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val now = System.currentTimeMillis()
                if (!s.isNullOrBlank() && now - lastTypingSentAt > 2000L) {
                    lastTypingSentAt = now
                    ChatRepository.getRoomById(this@ChatRoomActivity, roomId)?.let { room ->
                        HybridTransportManager.sendTyping(this@ChatRoomActivity, room)
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        lifecycleScope.launch {
            ChatRepository.messagesVersion.collect { renderMessages() }
        }
        lifecycleScope.launch {
            HybridTransportManager.status.collect { st ->
                tvChatChannelSub.text = if (st.typingRoomIds.contains(roomId)) {
                    "يكتب الآن..."
                } else if (st.internetOnline) {
                    "🟢 متصل عبر الإنترنت + LAN"
                } else {
                    "🟡 متصل بالشبكة المحلية"
                }
            }
        }
        renderMessages()
    }

    override fun onResume() {
        super.onResume()
        ActiveSessionTracker.currentOpenRoomId = roomId
        NotificationHelper.cancelMessageNotification(this, roomId)
        ChatRepository.markRoomAsRead(this, roomId)
        ChatRepository.getRoomById(this, roomId)?.let { room ->
            HybridTransportManager.sendReadReceipt(this, room)
        }
    }

    override fun onPause() {
        if (ActiveSessionTracker.currentOpenRoomId == roomId) {
            ActiveSessionTracker.currentOpenRoomId = null
        }
        stopVoiceRecording(send = false)
        activeVoicePlayer?.release()
        activeVoicePlayer = null
        super.onPause()
    }

    private fun toggleVoiceNoteRecording() {
        if (isRecordingVoice) {
            stopVoiceRecording(send = true)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        try {
            val outFile = File(PersistentVaultManager.getMediaAudioDir(this), "voice_${System.currentTimeMillis()}.m4a")
            voiceRecordingFile = outFile
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(16000)
            rec.setAudioEncodingBitRate(32000)
            rec.setOutputFile(outFile.absolutePath)
            rec.prepare()
            rec.start()
            mediaRecorder = rec
            isRecordingVoice = true
            btnVoiceNoteRecord.text = "⏹️"
            btnVoiceNoteRecord.setBackgroundColor(Color.parseColor("#EF4444"))
            Toast.makeText(this, "🎙️ جاري تسجيل رسالة صوتية... اضغط للإرسال", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر بدء التسجيل: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopVoiceRecording(send: Boolean) {
        if (!isRecordingVoice) return
        isRecordingVoice = false
        btnVoiceNoteRecord.text = "🎙️"
        btnVoiceNoteRecord.setBackgroundColor(Color.parseColor("#19222E"))
        try {
            mediaRecorder?.stop()
            mediaRecorder?.release()
        } catch (_: Exception) {}
        mediaRecorder = null

        val f = voiceRecordingFile
        if (send && f != null && f.exists() && f.length() > 500) {
            val bytes = f.readBytes()
            val msg = ChatMessage(
                roomId = roomId,
                channelName = channelName,
                senderId = IdentityManager.getDeviceId(this),
                senderName = IdentityManager.getDeviceName(this),
                text = "رسالة صوتية (${StorageCleanerManager.formatSize(f.length())})",
                mediaType = ChatMessageType.AUDIO,
                mediaPath = f.absolutePath,
                mediaSize = f.length(),
                isOutgoing = true
            )
            ChatRepository.addMessage(this, msg)
            ChatRepository.getRoomById(this, roomId)?.let { room ->
                HybridTransportManager.sendChatMessage(this, room, msg, rawBytesForInternet = bytes)
            }
        }
    }

    private fun sendTextMessage() {
        val text = etChatMessage.text.toString().trim()
        if (text.isEmpty()) return
        etChatMessage.setText("")

        val reply = replyToMessage
        replyToMessage = null
        llActiveReplyBanner.visibility = View.GONE

        val msg = ChatMessage(
            roomId = roomId,
            channelName = channelName,
            senderId = IdentityManager.getDeviceId(this),
            senderName = IdentityManager.getDeviceName(this),
            text = text,
            mediaType = ChatMessageType.TEXT,
            isOutgoing = true,
            replyToId = reply?.id ?: "",
            replyPreview = reply?.let { "${it.senderName}: ${it.text.take(45)}" } ?: ""
        )
        ChatRepository.addMessage(this, msg)

        // 1. 4G/5G Encrypted Internet Delivery
        ChatRepository.getRoomById(this, roomId)?.let { room ->
            HybridTransportManager.sendChatMessage(this, room, msg)
        }
        // 2. LAN Turbo Fast-Path
        val targets = resolveLanTargets()
        if (targets.isNotEmpty()) {
            LocalTransferServer.sendTextToDevices(targets, text) { _, _ -> }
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

            ChatRepository.getRoomById(this, roomId)?.let { room ->
                HybridTransportManager.sendChatMessage(this, room, msg, rawBytesForInternet = bytes)
            }
            val targets = resolveLanTargets()
            if (targets.isNotEmpty()) {
                LocalTransferServer.sendFilesToDevices(this, targets, listOf(uri), { _, _, _, _ -> }, { _, _ -> })
            }
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر إرسال الوسائط: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveLanTargets(): List<DiscoveredDevice> {
        return if (peerIp.isNotBlank()) {
            listOf(DiscoveredDevice(id = roomId, name = roomName, type = "PEER", ip = peerIp, port = peerPort))
        } else {
            LanDiscoveryManager.getDiscoveredDevices()
        }
    }

    private fun renderMessages() {
        llChatMessages.removeAllViews()
        val msgs = ChatRepository.loadMessages(this, roomId)
        val df = SimpleDateFormat("HH:mm", Locale.getDefault())
        val inflater = LayoutInflater.from(this)

        if (msgs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "🔐 الرسائل والمكالمات مشفرة وتعمل عبر 4G/5G والواي فاي.\nاضغط مطولاً على أي رسالة للرد أو التفاعل."
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(24, 48, 24, 48)
            }
            llChatMessages.addView(empty)
            return
        }

        for (m in msgs) {
            val itemView = inflater.inflate(R.layout.item_chat_message, llChatMessages, false)
            bindMessageView(itemView, m, df)
            llChatMessages.addView(itemView)
        }
        svChatMessages.post { svChatMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bindMessageView(view: View, msg: ChatMessage, df: SimpleDateFormat) {
        val outer     = view.findViewById<LinearLayout>(R.id.llMessageOuter)
        val bubble    = view.findViewById<LinearLayout>(R.id.llMessageBubble)
        val tvSender  = view.findViewById<TextView>(R.id.tvMsgSender)
        val llReply   = view.findViewById<LinearLayout>(R.id.llReplyPreview)
        val tvReply   = view.findViewById<TextView>(R.id.tvReplyPreviewText)
        val ivImg     = view.findViewById<ImageView>(R.id.ivMsgImage)
        val btnVideo  = view.findViewById<Button>(R.id.btnPlayVideoMsg)
        val llVoice   = view.findViewById<LinearLayout>(R.id.llVoiceNotePlayer)
        val btnVoice  = view.findViewById<Button>(R.id.btnPlayVoiceNote)
        val pbVoice   = view.findViewById<ProgressBar>(R.id.pbVoiceNote)
        val tvBody    = view.findViewById<TextView>(R.id.tvMsgText)
        val tvTime    = view.findViewById<TextView>(R.id.tvMsgTime)
        val tvTicks   = view.findViewById<TextView>(R.id.tvMsgTicks)
        val llReact   = view.findViewById<LinearLayout>(R.id.llReactionsRow)

        outer.gravity = if (msg.isOutgoing) Gravity.END else Gravity.START
        bubble.setBackgroundResource(if (msg.isOutgoing) R.drawable.bg_bubble_outgoing else R.drawable.bg_bubble_incoming)

        if (msg.isOutgoing) {
            tvSender.visibility = View.GONE
            tvTicks.visibility = View.VISIBLE
            when (msg.deliveryState) {
                DeliveryState.SENT -> {
                    tvTicks.text = " ✓"
                    tvTicks.setTextColor(Color.parseColor("#9CA3AF"))
                }
                DeliveryState.DELIVERED -> {
                    tvTicks.text = " ✓✓"
                    tvTicks.setTextColor(Color.parseColor("#9CA3AF"))
                }
                DeliveryState.READ -> {
                    tvTicks.text = " ✓✓"
                    tvTicks.setTextColor(Color.parseColor("#53BDEB"))
                }
            }
        } else {
            tvSender.visibility = View.VISIBLE
            tvSender.text = msg.senderName
            tvTicks.visibility = View.GONE
        }

        if (msg.replyPreview.isNotBlank()) {
            llReply.visibility = View.VISIBLE
            tvReply.text = msg.replyPreview
        }

        if (msg.mediaPath.isNotBlank() && File(msg.mediaPath).exists()) {
            val file = File(msg.mediaPath)
            when (msg.mediaType) {
                ChatMessageType.IMAGE -> {
                    ivImg.visibility = View.VISIBLE
                    val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                    ivImg.setImageBitmap(BitmapFactory.decodeFile(file.absolutePath, opts))
                    ivImg.setOnClickListener { showImagePreviewDialog(file) }
                }
                ChatMessageType.VIDEO -> {
                    btnVideo.visibility = View.VISIBLE
                    btnVideo.text = "▶ فيديو (${StorageCleanerManager.formatSize(msg.mediaSize)})"
                    btnVideo.setOnClickListener {
                        startActivity(Intent(this, PlayerActivity::class.java).apply {
                            putExtra(PlayerActivity.EXTRA_FILE_PATH, file.absolutePath)
                            putExtra(PlayerActivity.EXTRA_TITLE, msg.text)
                        })
                    }
                }
                ChatMessageType.AUDIO -> {
                    llVoice.visibility = View.VISIBLE
                    btnVoice.setOnClickListener { playInlineVoiceNote(file, btnVoice, pbVoice) }
                }
                else -> {}
            }
        }

        tvBody.text = msg.text
        tvTime.text = df.format(Date(msg.timestamp))

        if (msg.reactions.isNotEmpty()) {
            llReact.visibility = View.VISIBLE
            llReact.removeAllViews()
            for ((emoji, count) in msg.reactions) {
                val chip = TextView(this).apply {
                    text = "$emoji $count"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#19222E"))
                    setPadding(8, 3, 8, 3)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = 4 }
                }
                llReact.addView(chip)
            }
        }

        bubble.setOnLongClickListener {
            showMessageContextMenu(msg)
            true
        }
    }

    private fun playInlineVoiceNote(file: File, btn: Button, pb: ProgressBar) {
        try {
            activeVoicePlayer?.release()
            val mp = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
            activeVoicePlayer = mp
            btn.text = "⏸"
            pb.progress = 100
            mp.setOnCompletionListener {
                btn.text = "▶"
                pb.progress = 0
                mp.release()
                if (activeVoicePlayer === mp) activeVoicePlayer = null
            }
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل الصوت: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMessageContextMenu(msg: ChatMessage) {
        val options = arrayOf("↩️ رد على الرسالة", "❤️ تفاعل", "👍 تفاعل", "🔥 تفاعل", "📋 نسخ النص", "🗑 حذف")
        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        replyToMessage = msg
                        tvActiveReplyText.text = "رد على ${msg.senderName}: ${msg.text.take(45)}"
                        llActiveReplyBanner.visibility = View.VISIBLE
                    }
                    1, 2, 3 -> {
                        val emoji = when (which) { 1 -> "❤️"; 2 -> "👍"; else -> "🔥" }
                        ChatRepository.addReaction(this, msg.id, emoji)
                        ChatRepository.getRoomById(this, roomId)?.let { room ->
                            HybridTransportManager.sendReaction(this, room, msg.id, emoji)
                        }
                    }
                    4 -> {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Message", msg.text))
                        Toast.makeText(this, "تم النسخ", Toast.LENGTH_SHORT).show()
                    }
                    5 -> ChatRepository.deleteMessage(this, msg.id)
                }
            }
            .show()
    }

    private fun showRoomOptionsMenu() {
        val room = ChatRepository.getRoomById(this, roomId) ?: return
        val options = arrayOf(
            "🔗 مشاركة كود ورابط الدعوة (4G/5G QR)",
            "🧹 حذف داتا المحادثة (مع البقاء في الغرفة)"
        )
        AlertDialog.Builder(this)
            .setTitle(room.name)
            .setItems(options) { _, which ->
                if (which == 0) {
                    val link = room.buildInviteUri()
                    val iv = ImageView(this).apply {
                        setImageBitmap(QrCodeGenerator.generateQrBitmap(link, 440))
                        setBackgroundColor(Color.WHITE)
                        setPadding(16, 16, 16, 16)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("🔗 دعوة عبر الإنترنت (4G/5G)")
                        .setMessage("الكود: ${room.inviteCode}\n$link")
                        .setView(iv)
                        .setPositiveButton("نسخ الرابط") { _, _ ->
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Invite", link))
                            Toast.makeText(this, "تم نسخ رابط الدعوة", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("إغلاق", null)
                        .show()
                } else {
                    val freed = StorageCleanerManager.clearChatDataKeepGroup(this, roomId)
                    Toast.makeText(this, "✅ تم تحرير ${StorageCleanerManager.formatSize(freed)} مع البقاء في الغرفة", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun showImagePreviewDialog(file: File) {
        val iv = ImageView(this).apply {
            setImageBitmap(BitmapFactory.decodeFile(file.absolutePath))
            adjustViewBounds = true
        }
        AlertDialog.Builder(this).setView(iv).setPositiveButton("إغلاق", null).show()
    }
}
