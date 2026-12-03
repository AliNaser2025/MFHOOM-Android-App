package com.mfhoom.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class RoomsFragment : Fragment() {

    private lateinit var llActiveStageRail: LinearLayout
    private lateinit var llConversationsList: LinearLayout
    private lateinit var fabNewChat: FloatingActionButton

    private var onlineLanPeers: List<DiscoveredDevice> = emptyList()
    private var transportStatus = TransportStatus()

    private val joinQrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val scanned = res.data?.getStringExtra(QrScanActivity.EXTRA_RESULT) ?: return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            val joined = ChatRepository.joinRoomByInvite(ctx, scanned)
            renderAll()
            Toast.makeText(ctx, "✅ تم الانضمام إلى: ${joined.name}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_rooms, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        llActiveStageRail   = view.findViewById(R.id.llActiveStageRail)
        llConversationsList = view.findViewById(R.id.llConversationsList)
        fabNewChat          = view.findViewById(R.id.fabNewChat)

        fabNewChat.setOnClickListener { showFabMenu() }

        viewLifecycleOwner.lifecycleScope.launch {
            ChatRepository.messagesVersion.collect { renderAll() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            HybridTransportManager.status.collect { st ->
                transportStatus = st
                renderAll()
            }
        }
        renderAll()
    }

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        LanDiscoveryManager.start(ctx) { peers ->
            activity?.runOnUiThread {
                onlineLanPeers = peers
                renderAll()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        renderAll()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) renderAll()
    }

    private fun renderAll() {
        val ctx = context ?: return
        val rooms = ChatRepository.loadRooms(ctx)
        renderStageRail(ctx, rooms)
        renderConversations(ctx, rooms)
    }

    private fun renderStageRail(ctx: android.content.Context, rooms: List<ChatRoom>) {
        llActiveStageRail.removeAllViews()

        // Active Voice / Internet Rooms
        for (room in rooms.take(8)) {
            val activePeer = transportStatus.activeVoicePeers[room.id]
            val isInVoice = activePeer != null || (VoiceCallManager.callState.value.isActive && VoiceCallManager.callState.value.roomId == room.id)

            val item = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(8.dp(ctx), 4.dp(ctx), 8.dp(ctx), 4.dp(ctx))
                setOnClickListener { openVoiceCall(room) }
            }

            val ring = FrameLayout(ctx).apply {
                setBackgroundResource(if (isInVoice) R.drawable.bg_voice_pill else R.drawable.bg_card_elevated)
                setPadding(3.dp(ctx), 3.dp(ctx), 3.dp(ctx), 3.dp(ctx))
            }
            val avatar = TextView(ctx).apply {
                text = room.name.take(2).uppercase()
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_circle_avatar)
                background.setTint(pickAvatarColor(room.name))
                val sz = 50.dp(ctx)
                layoutParams = FrameLayout.LayoutParams(sz, sz)
            }
            ring.addView(avatar)
            item.addView(ring)

            val lbl = TextView(ctx).apply {
                text = if (isInVoice) "🔊 ${room.name.take(8)}" else room.name.take(10)
                setTextColor(if (isInVoice) Color.parseColor("#25D366") else Color.parseColor("#9CA3AF"))
                textSize = 11f
                maxLines = 1
                setPadding(0, 4.dp(ctx), 0, 0)
            }
            item.addView(lbl)

            llActiveStageRail.addView(item)
        }

        // Online LAN Peers
        for (peer in onlineLanPeers) {
            val item = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(8.dp(ctx), 4.dp(ctx), 8.dp(ctx), 4.dp(ctx))
                setOnClickListener {
                    val dm = ChatRepository.createRoom(ctx, peer.name, isGroup = false, peerIp = peer.ip, peerPort = peer.port)
                    openVoiceCall(dm)
                }
            }
            val ring = FrameLayout(ctx).apply {
                setBackgroundResource(R.drawable.bg_voice_pill)
                setPadding(3.dp(ctx), 3.dp(ctx), 3.dp(ctx), 3.dp(ctx))
            }
            val avatar = TextView(ctx).apply {
                text = peer.name.take(1).uppercase()
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_circle_avatar)
                background.setTint(Color.parseColor("#25D366"))
                val sz = 50.dp(ctx)
                layoutParams = FrameLayout.LayoutParams(sz, sz)
            }
            ring.addView(avatar)
            item.addView(ring)
            item.addView(TextView(ctx).apply {
                text = "📞 ${peer.name.take(8)}"
                setTextColor(Color.parseColor("#25D366"))
                textSize = 11f
                maxLines = 1
                setPadding(0, 4.dp(ctx), 0, 0)
            })
            llActiveStageRail.addView(item)
        }
    }

    private fun renderConversations(ctx: android.content.Context, rooms: List<ChatRoom>) {
        llConversationsList.removeAllViews()
        val df = SimpleDateFormat("HH:mm", Locale.getDefault())

        for (room in rooms) {
            val lastMsg = ChatRepository.getLastMessageForRoom(ctx, room.id)
            val isTyping = transportStatus.typingRoomIds.contains(room.id)
            val inVoice = transportStatus.activeVoicePeers.containsKey(room.id)

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_rounded)
                setPadding(12.dp(ctx), 12.dp(ctx), 12.dp(ctx), 12.dp(ctx))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8.dp(ctx) }
                setOnClickListener { openChatRoom(room) }
            }

            val avatar = TextView(ctx).apply {
                text = room.name.take(2).uppercase()
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_circle_avatar)
                background.setTint(pickAvatarColor(room.name))
                val sz = 48.dp(ctx)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = 12.dp(ctx) }
            }
            card.addView(avatar)

            val center = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(ctx).apply {
                text = (if (room.isGroup) "🏠 " else "💬 ") + room.name
                setTextColor(Color.WHITE)
                textSize = 15f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (lastMsg != null) {
                topRow.addView(TextView(ctx).apply {
                    text = df.format(Date(lastMsg.timestamp))
                    setTextColor(if (room.unreadCount > 0) Color.parseColor("#25D366") else Color.parseColor("#6B7280"))
                    textSize = 11f
                })
            }
            center.addView(topRow)

            val bottomRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 4.dp(ctx), 0, 0)
            }
            val subText = when {
                isTyping -> "يكتب الآن..."
                inVoice -> "🔊 مكالمة صوتية نشطة الآن"
                lastMsg != null -> "${lastMsg.senderName}: ${lastMsg.text}"
                else -> "كود الدعوة: ${room.inviteCode} • اضغط للمحادثة"
            }
            bottomRow.addView(TextView(ctx).apply {
                text = subText
                setTextColor(if (isTyping || inVoice) Color.parseColor("#25D366") else Color.parseColor("#9CA3AF"))
                textSize = 12f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })

            if (room.unreadCount > 0) {
                val badge = TextView(ctx).apply {
                    text = room.unreadCount.toString()
                    gravity = Gravity.CENTER
                    textSize = 11f
                    setTextColor(Color.parseColor("#041A0D"))
                    setBackgroundResource(R.drawable.bg_unread_badge)
                    val bsz = 22.dp(ctx)
                    layoutParams = LinearLayout.LayoutParams(bsz, bsz).apply { marginStart = 8.dp(ctx) }
                }
                bottomRow.addView(badge)
            }
            center.addView(bottomRow)
            card.addView(center)
            llConversationsList.addView(card)
        }
    }

    private fun showFabMenu() {
        val ctx = context ?: return
        val options = arrayOf(
            "🏠 إنشاء غرفة / مجموعة جديدة (4G/5G + LAN)",
            "📷 الانضمام لغرفة عبر QR أو كود الدعوة",
            "💬 بدء محادثة مباشرة (DM)"
        )
        AlertDialog.Builder(ctx)
            .setTitle("محادثة أو غرفة جديدة")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showCreateRoomDialog(isGroup = true)
                    1 -> showJoinDialog()
                    2 -> showCreateRoomDialog(isGroup = false)
                }
            }
            .show()
    }

    private fun showCreateRoomDialog(isGroup: Boolean) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = if (isGroup) "اسم الغرفة / الجروب" else "اسم الصديق / المحادثة"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setPadding(20, 20, 20, 20)
        }
        AlertDialog.Builder(ctx)
            .setTitle(if (isGroup) "🏠 إنشاء غرفة جديدة" else "💬 محادثة مباشرة")
            .setView(input)
            .setPositiveButton("إنشاء") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "غرفة مفهوم" }
                val room = ChatRepository.createRoom(ctx, name, isGroup = isGroup)
                renderAll()
                openChatRoom(room)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun showJoinDialog() {
        val ctx = context ?: return
        val options = arrayOf("📷 مسح QR الدعوة", "🔗 لصق رابط أو كود الدعوة")
        AlertDialog.Builder(ctx)
            .setTitle("الانضمام إلى غرفة")
            .setItems(options) { _, which ->
                if (which == 0) {
                    joinQrLauncher.launch(Intent(ctx, QrScanActivity::class.java))
                } else {
                    val input = EditText(ctx).apply {
                        hint = "mfhoom://join?room=... أو كود الدعوة"
                        setTextColor(Color.WHITE)
                        setHintTextColor(Color.GRAY)
                        setPadding(20, 20, 20, 20)
                    }
                    AlertDialog.Builder(ctx)
                        .setTitle("أدخل رابط أو كود الدعوة")
                        .setView(input)
                        .setPositiveButton("انضمام") { _, _ ->
                            val raw = input.text.toString().trim()
                            if (raw.isNotEmpty()) {
                                val joined = ChatRepository.joinRoomByInvite(ctx, raw)
                                renderAll()
                                openChatRoom(joined)
                            }
                        }
                        .setNegativeButton(getString(R.string.cancel), null)
                        .show()
                }
            }
            .show()
    }

    private fun openChatRoom(room: ChatRoom) {
        val intent = Intent(requireContext(), ChatRoomActivity::class.java).apply {
            putExtra(ChatRoomActivity.EXTRA_ROOM_ID, room.id)
            putExtra(ChatRoomActivity.EXTRA_ROOM_NAME, room.name)
            putExtra(ChatRoomActivity.EXTRA_PEER_IP, room.peerIp)
            putExtra(ChatRoomActivity.EXTRA_PEER_PORT, room.peerPort)
        }
        startActivity(intent)
    }

    private fun openVoiceCall(room: ChatRoom) {
        val intent = Intent(requireContext(), VoiceCallActivity::class.java).apply {
            putExtra(VoiceCallActivity.EXTRA_ROOM_ID, room.id)
            putExtra(VoiceCallActivity.EXTRA_ROOM_NAME, room.name)
            putExtra(VoiceCallActivity.EXTRA_PEER_IP, room.peerIp)
            putExtra(VoiceCallActivity.EXTRA_PEER_PORT, room.peerPort)
        }
        startActivity(intent)
    }

    private fun pickAvatarColor(name: String): Int {
        val palette = intArrayOf(
            Color.parseColor("#5865F2"),
            Color.parseColor("#25D366"),
            Color.parseColor("#00B0FF"),
            Color.parseColor("#F59E0B"),
            Color.parseColor("#EC4899")
        )
        return palette[abs(name.hashCode()) % palette.size]
    }

    private fun Int.dp(ctx: android.content.Context): Int = (this * ctx.resources.displayMetrics.density).toInt()
}
