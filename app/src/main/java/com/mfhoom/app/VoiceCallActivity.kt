package com.mfhoom.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale

class VoiceCallActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_ROOM_ID     = "extra_room_id"
        const val EXTRA_ROOM_NAME   = "extra_room_name"
        const val EXTRA_CALLER_NAME = "extra_caller_name"
        const val EXTRA_PEER_IP     = "extra_peer_ip"
        const val EXTRA_PEER_PORT   = "extra_peer_port"
        const val EXTRA_INCOMING    = "extra_incoming"
        private const val REQ_AUDIO = 4001
    }

    private lateinit var tvVoiceRoomName: TextView
    private lateinit var tvVoiceStatus: TextView
    private lateinit var tvVoiceTimer: TextView
    private lateinit var llIncomingCallActions: LinearLayout
    private lateinit var llActiveCallControls: LinearLayout
    private lateinit var btnAcceptCall: Button
    private lateinit var btnDeclineCall: Button
    private lateinit var btnVoiceMute: Button
    private lateinit var btnVoiceSpeaker: Button
    private lateinit var btnVoiceMinimize: Button
    private lateinit var btnVoiceHangup: Button

    private var roomId = ""
    private var roomName = ""
    private var peerIp = ""
    private var peerPort = 8765
    private var isIncoming = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_call)

        tvVoiceRoomName       = findViewById(R.id.tvVoiceRoomName)
        tvVoiceStatus         = findViewById(R.id.tvVoiceStatus)
        tvVoiceTimer          = findViewById(R.id.tvVoiceTimer)
        llIncomingCallActions = findViewById(R.id.llIncomingCallActions)
        llActiveCallControls  = findViewById(R.id.llActiveCallControls)
        btnAcceptCall         = findViewById(R.id.btnAcceptCall)
        btnDeclineCall        = findViewById(R.id.btnDeclineCall)
        btnVoiceMute          = findViewById(R.id.btnVoiceMute)
        btnVoiceSpeaker       = findViewById(R.id.btnVoiceSpeaker)
        btnVoiceMinimize      = findViewById(R.id.btnVoiceMinimize)
        btnVoiceHangup        = findViewById(R.id.btnVoiceHangup)

        roomId     = intent.getStringExtra(EXTRA_ROOM_ID) ?: "voice_room"
        roomName   = intent.getStringExtra(EXTRA_ROOM_NAME) ?: VoiceCallManager.callState.value.roomName.ifBlank { "الغرفة الصوتية" }
        peerIp     = intent.getStringExtra(EXTRA_PEER_IP) ?: ""
        peerPort   = intent.getIntExtra(EXTRA_PEER_PORT, 8765)
        isIncoming = intent.getBooleanExtra(EXTRA_INCOMING, false)

        tvVoiceRoomName.text = roomName

        btnAcceptCall.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                VoiceCallManager.acceptIncomingCall(this)
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            }
        }

        btnDeclineCall.setOnClickListener {
            VoiceCallManager.declineIncomingCall(this)
            finish()
        }

        btnVoiceMute.setOnClickListener { VoiceCallManager.toggleMute() }
        btnVoiceSpeaker.setOnClickListener { VoiceCallManager.toggleSpeaker(this) }
        btnVoiceMinimize.setOnClickListener { finish() }
        btnVoiceHangup.setOnClickListener {
            VoiceCallManager.hangUp(this)
            finish()
        }

        lifecycleScope.launch {
            VoiceCallManager.callState.collect { st ->
                tvVoiceStatus.text = st.statusText
                val mins = st.durationSeconds / 60
                val secs = st.durationSeconds % 60
                tvVoiceTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)

                if (st.isIncomingRinging) {
                    llIncomingCallActions.visibility = View.VISIBLE
                    llActiveCallControls.visibility = View.GONE
                } else {
                    llIncomingCallActions.visibility = View.GONE
                    llActiveCallControls.visibility = View.VISIBLE
                }

                btnVoiceMute.text = if (st.isMuted) "🔇 مكتوم" else "🎙️ كتم"
                btnVoiceMute.setBackgroundColor(
                    if (st.isMuted) Color.parseColor("#7F1D1D") else Color.parseColor("#19222E")
                )

                btnVoiceSpeaker.text = if (st.isSpeakerOn) "🔊 السماعة: خارجي" else "🎧 السماعة: أذن"
                btnVoiceSpeaker.setBackgroundColor(
                    if (st.isSpeakerOn) Color.parseColor("#0B3B2D") else Color.parseColor("#19222E")
                )
            }
        }

        if (!isIncoming) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                if (!VoiceCallManager.callState.value.isActive) {
                    VoiceCallManager.startVoiceCall(this, roomId, roomName, peerIp, peerPort)
                }
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (isIncoming || VoiceCallManager.callState.value.isIncomingRinging) {
                VoiceCallManager.acceptIncomingCall(this)
            } else {
                VoiceCallManager.startVoiceCall(this, roomId, roomName, peerIp, peerPort)
            }
        } else {
            Toast.makeText(this, "يجب منح إذن الميكروفون لإجراء المكالمة الصوتية", Toast.LENGTH_LONG).show()
            finish()
        }
    }
}
