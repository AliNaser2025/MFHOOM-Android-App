package com.mfhoom.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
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

    private lateinit var tvDiagnosticStatus: TextView
    private lateinit var tvAudioDiagnostics: TextView
    private lateinit var tvVoiceRoomName: TextView
    private lateinit var tvVoiceStatus: TextView
    private lateinit var tvVoiceTimer: TextView
    private lateinit var flSpeakingRing: FrameLayout
    private lateinit var eqBars: List<View>
    private lateinit var tvLocalMicLabel: TextView
    private lateinit var pbLocalMicLevel: ProgressBar
    private lateinit var btnAudioSelfTest: Button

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
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        setContentView(R.layout.activity_voice_call)

        tvDiagnosticStatus    = findViewById(R.id.tvDiagnosticStatus)
        tvAudioDiagnostics    = findViewById(R.id.tvAudioDiagnostics)
        tvVoiceRoomName       = findViewById(R.id.tvVoiceRoomName)
        tvVoiceStatus         = findViewById(R.id.tvVoiceStatus)
        tvVoiceTimer          = findViewById(R.id.tvVoiceTimer)
        flSpeakingRing        = findViewById(R.id.flSpeakingRing)
        eqBars = listOf(
            findViewById(R.id.eqBar1),
            findViewById(R.id.eqBar2),
            findViewById(R.id.eqBar3),
            findViewById(R.id.eqBar4),
            findViewById(R.id.eqBar5)
        )
        tvLocalMicLabel       = findViewById(R.id.tvLocalMicLabel)
        pbLocalMicLevel       = findViewById(R.id.pbLocalMicLevel)
        btnAudioSelfTest      = findViewById(R.id.btnAudioSelfTest)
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

        btnAudioSelfTest.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                VoiceCallManager.toggleLoopbackSelfTest(this)
            } else {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            }
        }

        lifecycleScope.launch {
            VoiceCallManager.callState.collect { st ->
                tvVoiceStatus.text = if (st.isRemoteSpeaking && !st.isLoopbackActive) {
                    "يتحدث الآن 🔊"
                } else {
                    st.statusText
                }

                val mins = st.durationSeconds / 60
                val secs = st.durationSeconds % 60
                tvVoiceTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)

                // Safety Verification Badge (4-digit + 3 Emojis)
                if (st.isKeyVerified && st.safetyCode.isNotBlank()) {
                    tvDiagnosticStatus.text = st.safetyCode
                    tvDiagnosticStatus.setTextColor(Color.parseColor("#25D366"))
                } else {
                    tvDiagnosticStatus.text = "🔐 جاري تبادل مفاتيح ECDH P-256..."
                    tvDiagnosticStatus.setTextColor(Color.parseColor("#F59E0B"))
                }

                // Live Telemetry Pill
                tvAudioDiagnostics.text =
                    "E2EE: AES-256-GCM | ↑ ${st.txKb} KB | ↓ ${st.rxKb} KB | ${st.transportPath}"

                // Loopback button appearance
                if (st.isLoopbackActive) {
                    btnAudioSelfTest.text = "⏹ إيقاف تجربة صوتي المشفّر (Loopback)"
                    btnAudioSelfTest.setBackgroundColor(Color.parseColor("#0B3B2D"))
                    btnAudioSelfTest.setTextColor(Color.parseColor("#25D366"))
                } else {
                    btnAudioSelfTest.text = "🔁 تجربة صوتي المشفّر (Loopback)"
                    btnAudioSelfTest.setBackgroundColor(Color.parseColor("#11161D"))
                    btnAudioSelfTest.setTextColor(Color.parseColor("#53BDEB"))
                }

                // Remote Speaking Ring & Equalizer Animation
                flSpeakingRing.setBackgroundResource(
                    if (st.isRemoteSpeaking) R.drawable.bg_voice_pill else R.drawable.bg_card_elevated
                )
                updateEqualizerBars(st.isRemoteSpeaking, st.remoteRms)

                // Local Mic Bar
                if (st.isMuted) {
                    tvLocalMicLabel.text = "🔇 الميكروفون مكتوم"
                    pbLocalMicLevel.progress = 0
                    pbLocalMicLevel.progressTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                } else {
                    val pct = st.localMicRms.coerceIn(2, 100)
                    tvLocalMicLabel.text = "🎙️ الميكروفون نشط ($pct%)"
                    pbLocalMicLevel.progress = pct
                    pbLocalMicLevel.progressTintList = ColorStateList.valueOf(Color.parseColor("#25D366"))
                }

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

    private fun updateEqualizerBars(speaking: Boolean, rms: Int) {
        val density = resources.displayMetrics.density
        val multipliers = listOf(0.55f, 0.85f, 1.15f, 0.8f, 0.5f)
        eqBars.forEachIndexed { idx, bar ->
            val lp = bar.layoutParams
            val targetDp = if (speaking) {
                (7f + (rms * 0.24f * multipliers[idx])).coerceIn(7f, 28f)
            } else {
                5f
            }
            lp.height = (targetDp * density).toInt()
            bar.layoutParams = lp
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
