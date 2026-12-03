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
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import org.json.JSONObject

class RoomsFragment : Fragment() {

    private lateinit var llServerRail: LinearLayout
    private lateinit var tvSelectedRoomName: TextView
    private lateinit var tvSelectedRoomCode: TextView
    private lateinit var btnShareRoomQr: Button
    private lateinit var btnCreateRoom: Button
    private lateinit var btnJoinRoom: Button
    private lateinit var llChannelsList: LinearLayout
    private lateinit var llDirectMessagesList: LinearLayout

    private var rooms = mutableListOf<ChatRoom>()
    private var selectedRoom: ChatRoom? = null
    private var onlinePeers: List<DiscoveredDevice> = emptyList()

    private val joinQrLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val scanned = res.data?.getStringExtra(QrScanActivity.EXTRA_RESULT) ?: return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            val joined = ChatRepository.joinRoomByInvite(ctx, scanned)
            selectedRoom = joined
            reloadRooms()
            Toast.makeText(ctx, "✅ تم الانضمام إلى: ${joined.name}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return inflater.inflate(R.layout.fragment_rooms, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        llServerRail         = view.findViewById(R.id.llServerRail)
        tvSelectedRoomName   = view.findViewById(R.id.tvSelectedRoomName)
        tvSelectedRoomCode   = view.findViewById(R.id.tvSelectedRoomCode)
        btnShareRoomQr       = view.findViewById(R.id.btnShareRoomQr)
        btnCreateRoom        = view.findViewById(R.id.btnCreateRoom)
        btnJoinRoom          = view.findViewById(R.id.btnJoinRoom)
        llChannelsList       = view.findViewById(R.id.llChannelsList)
        llDirectMessagesList = view.findViewById(R.id.llDirectMessagesList)

        btnCreateRoom.setOnClickListener { showCreateRoomDialog() }
        btnJoinRoom.setOnClickListener { showJoinRoomDialog() }
        btnShareRoomQr.setOnClickListener { showRoomInviteQrDialog() }

        reloadRooms()
    }

    override fun onStart() {
        super.onStart()
        val ctx = context ?: return
        LanDiscoveryManager.start(ctx) { peers ->
            activity?.runOnUiThread {
                onlinePeers = peers
                renderDirectMessages()
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) reloadRooms()
    }

    private fun reloadRooms() {
        val ctx = context ?: return
        rooms = ChatRepository.loadRooms(ctx)
        if (selectedRoom == null || rooms.none { it.id == selectedRoom?.id }) {
            selectedRoom = rooms.firstOrNull()
        }
        renderServerRail()
        renderSelectedRoomChannels()
        renderDirectMessages()
    }

    private fun renderServerRail() {
        val ctx = context ?: return
        llServerRail.removeAllViews()

        for (room in rooms.filter { it.isGroup }) {
            val isSelected = room.id == selectedRoom?.id
            val btn = TextView(ctx).apply {
                text = room.name.take(2).uppercase()
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(Color.WHITE)
                setBackgroundResource(R.drawable.bg_circle_avatar)
                background.setTint(if (isSelected) Color.parseColor("#5865F2") else Color.parseColor("#1F2937"))
                val sz = 48.dp(ctx)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply { bottomMargin = 10.dp(ctx) }
                setOnClickListener {
                    selectedRoom = room
                    renderServerRail()
                    renderSelectedRoomChannels()
                }
            }
            llServerRail.addView(btn)
        }
    }

    private fun renderSelectedRoomChannels() {
        val ctx = context ?: return
        val room = selectedRoom ?: return
        tvSelectedRoomName.text = room.name
        tvSelectedRoomCode.text = "كود الدعوة: ${room.inviteCode}"

        llChannelsList.removeAllViews()
        for (channel in room.channels) {
            val isVoice = channel.contains("🔊") || channel.contains("صوت")
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_card_elevated)
                setPadding(12.dp(ctx), 11.dp(ctx), 12.dp(ctx), 11.dp(ctx))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dp(ctx) }
                setOnClickListener {
                    if (isVoice) {
                        openVoiceRoom(room, channel)
                    } else {
                        openChatRoom(room, channel)
                    }
                }
            }

            val tvChan = TextView(ctx).apply {
                text = channel
                setTextColor(if (isVoice) Color.parseColor("#00E676") else Color.WHITE)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(tvChan)

            val tvAction = TextView(ctx).apply {
                text = if (isVoice) "انضمام 📞" else "فتح 💬"
                setTextColor(Color.parseColor("#9CA3AF"))
                textSize = 11f
            }
            row.addView(tvAction)

            llChannelsList.addView(row)
        }
    }

    private fun renderDirectMessages() {
        val ctx = context ?: return
        llDirectMessagesList.removeAllViews()

        val dmRooms = rooms.filter { !it.isGroup }
        if (onlinePeers.isEmpty() && dmRooms.isEmpty()) {
            val tv = TextView(ctx).apply {
                text = "لا توجد أجهزة متصلة حالياً — سيظهر الأصدقاء على نفس الشبكة تلقائياً"
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 12f
                setPadding(4.dp(ctx), 8.dp(ctx), 4.dp(ctx), 8.dp(ctx))
            }
            llDirectMessagesList.addView(tv)
            return
        }

        // Online LAN Peers
        for (peer in onlinePeers) {
            val row = buildPeerDmCard(ctx, peer.name, peer.ip, peer.port, isOnline = true)
            llDirectMessagesList.addView(row)
        }

        // Offline saved DMs
        for (dm in dmRooms) {
            if (onlinePeers.none { it.ip == dm.peerIp }) {
                val row = buildPeerDmCard(ctx, dm.name, dm.peerIp, dm.peerPort, isOnline = false)
                llDirectMessagesList.addView(row)
            }
        }
    }

    private fun buildPeerDmCard(ctx: android.content.Context, name: String, ip: String, port: Int, isOnline: Boolean): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_card_elevated)
            setPadding(10.dp(ctx), 10.dp(ctx), 10.dp(ctx), 10.dp(ctx))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6.dp(ctx) }
        }

        val avatar = TextView(ctx).apply {
            text = name.take(1).uppercase()
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_circle_avatar)
            background.setTint(if (isOnline) Color.parseColor("#23A55A") else Color.parseColor("#374151"))
            val sz = 36.dp(ctx)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = 10.dp(ctx) }
        }
        card.addView(avatar)

        val info = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        info.addView(TextView(ctx).apply {
            text = name
            setTextColor(Color.WHITE)
            textSize = 13f
        })
        info.addView(TextView(ctx).apply {
            text = if (isOnline) "🟢 متصل ($ip)" else "⚪ غير متصل ($ip)"
            setTextColor(Color.parseColor("#9CA3AF"))
            textSize = 11f
        })
        card.addView(info)

        val btnVoice = Button(ctx).apply {
            text = "📞"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#1B3B2B"))
            setTextColor(Color.parseColor("#00E676"))
            layoutParams = LinearLayout.LayoutParams(42.dp(ctx), 36.dp(ctx)).apply { marginEnd = 6.dp(ctx) }
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                val room = ChatRepository.createRoom(ctx, name, isGroup = false, peerIp = ip, peerPort = port)
                openVoiceRoom(room, "مكالمة صوتية")
            }
        }
        card.addView(btnVoice)

        val btnChat = Button(ctx).apply {
            text = "💬"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#5865F2"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(42.dp(ctx), 36.dp(ctx))
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                val room = ChatRepository.createRoom(ctx, name, isGroup = false, peerIp = ip, peerPort = port)
                openChatRoom(room, "# محادثة مباشرة")
            }
        }
        card.addView(btnChat)

        return card
    }

    private fun openChatRoom(room: ChatRoom, channel: String) {
        val intent = Intent(requireContext(), ChatRoomActivity::class.java).apply {
            putExtra(ChatRoomActivity.EXTRA_ROOM_ID, room.id)
            putExtra(ChatRoomActivity.EXTRA_ROOM_NAME, room.name)
            putExtra(ChatRoomActivity.EXTRA_CHANNEL_NAME, channel)
            putExtra(ChatRoomActivity.EXTRA_PEER_IP, room.peerIp)
            putExtra(ChatRoomActivity.EXTRA_PEER_PORT, room.peerPort)
        }
        startActivity(intent)
    }

    private fun openVoiceRoom(room: ChatRoom, channel: String) {
        val intent = Intent(requireContext(), VoiceCallActivity::class.java).apply {
            putExtra(VoiceCallActivity.EXTRA_ROOM_ID, room.id)
            putExtra(VoiceCallActivity.EXTRA_ROOM_NAME, "${room.name} • $channel")
            putExtra(VoiceCallActivity.EXTRA_PEER_IP, room.peerIp)
            putExtra(VoiceCallActivity.EXTRA_PEER_PORT, room.peerPort)
        }
        startActivity(intent)
    }

    private fun showCreateRoomDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "اسم الغرفة / السيرفر (مثال: شلة الجيمرز)"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            setPadding(20, 20, 20, 20)
        }
        AlertDialog.Builder(ctx)
            .setTitle("🏠 إنشاء غرفة جديدة")
            .setView(input)
            .setPositiveButton("إنشاء") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "غرفة جديدة" }
                selectedRoom = ChatRepository.createRoom(ctx, name, isGroup = true)
                reloadRooms()
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .show()
    }

    private fun showJoinRoomDialog() {
        val ctx = context ?: return
        val options = arrayOf("📷 مسح QR الدعوة", "⌨️ إدخال كود الدعوة يدوياً")
        AlertDialog.Builder(ctx)
            .setTitle("الانضمام إلى غرفة")
            .setItems(options) { _, which ->
                if (which == 0) {
                    joinQrLauncher.launch(Intent(ctx, QrScanActivity::class.java))
                } else {
                    val input = EditText(ctx).apply {
                        hint = "كود الدعوة (مثال: MFHOOM)"
                        setTextColor(Color.WHITE)
                        setHintTextColor(Color.GRAY)
                        setPadding(20, 20, 20, 20)
                    }
                    AlertDialog.Builder(ctx)
                        .setTitle("أدخل كود الغرفة")
                        .setView(input)
                        .setPositiveButton("انضمام") { _, _ ->
                            val code = input.text.toString().trim()
                            if (code.isNotEmpty()) {
                                selectedRoom = ChatRepository.joinRoomByInvite(ctx, code)
                                reloadRooms()
                            }
                        }
                        .setNegativeButton(getString(R.string.cancel), null)
                        .show()
                }
            }
            .show()
    }

    private fun showRoomInviteQrDialog() {
        val ctx = context ?: return
        val room = selectedRoom ?: return
        val payload = JSONObject().apply {
            put("name", room.name)
            put("code", room.inviteCode)
            put("ip", LanDiscoveryManager.getLocalIpAddress())
            put("port", LocalTransferServer.SERVER_PORT)
        }.toString()

        val iv = ImageView(ctx).apply {
            setImageBitmap(QrCodeGenerator.generateQrBitmap(payload, 420))
            setBackgroundColor(Color.WHITE)
            setPadding(16, 16, 16, 16)
        }
        AlertDialog.Builder(ctx)
            .setTitle("🔗 دعوة إلى ${room.name}")
            .setMessage("كود الدعوة: ${room.inviteCode}")
            .setView(iv)
            .setPositiveButton("إغلاق", null)
            .show()
    }

    private fun Int.dp(ctx: android.content.Context): Int = (this * ctx.resources.displayMetrics.density).toInt()
}
