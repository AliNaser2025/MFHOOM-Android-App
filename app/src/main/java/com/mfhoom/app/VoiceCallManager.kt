package com.mfhoom.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

data class VoiceCallState(
    val isActive: Boolean = false,
    val isIncomingRinging: Boolean = false,
    val roomId: String = "",
    val roomName: String = "",
    val callerName: String = "",
    val statusText: String = "غير متصل",
    val safetyCode: String = "",
    val isKeyVerified: Boolean = false,
    val isRemoteAudioConfirmed: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = true,
    val isLoopbackActive: Boolean = false,
    val durationSeconds: Long = 0L,
    val txKb: Long = 0L,
    val rxKb: Long = 0L,
    val latencyMs: Long = 0L,
    val transportPath: String = "Connecting...",
    val localMicRms: Int = 0,
    val remoteRms: Int = 0,
    val isRemoteSpeaking: Boolean = false
)

/**
 * MFHOOM V5 E2EE Voice Call Manager (Zero WebRTC).
 * Coordinates ECDH key exchange, dual TLS-443 + LAN UDP transport, and hardware AudioRecord/AudioTrack.
 */
object VoiceCallManager {

    private val _callState = MutableStateFlow(VoiceCallState())
    val callState: StateFlow<VoiceCallState> = _callState

    private val cryptoEngine = VoiceCryptoEngine()
    private val jitterBuffer = VoiceJitterBuffer(prebufferFrames = 3)
    private val voiceTransport = E2eeVoiceTransport()
    private val voiceEngine = E2eeVoiceEngine(cryptoEngine, voiceTransport, jitterBuffer)

    private val managerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var timerJob: Job? = null
    private var telemetryJob: Job? = null

    private var appContext: Context? = null
    private var pendingRemotePubKeyB64: String? = null
    private var pendingPeerIp: String = ""
    private var activeRingtone: Ringtone? = null

    fun startVoiceCall(context: Context, roomId: String, roomName: String, peerIp: String = "", peerPort: Int = 8765) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        appContext = context.applicationContext
        stopRinging()
        NotificationHelper.cancelCallNotification(context)

        val localPubB64 = cryptoEngine.generateEphemeralKeyPair(roomId)
        val effectiveIp = peerIp.ifBlank { ChatRepository.getRoomById(context, roomId)?.peerIp ?: "" }

        _callState.value = VoiceCallState(
            isActive = true,
            isIncomingRinging = false,
            roomId = roomId,
            roomName = roomName,
            statusText = "جاري الرنين وتبادل مفاتيح التشفير...",
            isMuted = false,
            isSpeakerOn = true,
            isLoopbackActive = false
        )

        VoiceCallService.startService(context, roomName)
        startTransport(context.applicationContext, roomId, effectiveIp)
        startDurationTimer()
        startTelemetryUpdater()

        // Send CALL_OFFER with our ephemeral ECDH P-256 public key
        val offerJson = JSONObject().apply {
            put("ecdhPublicKeyBase64", localPubB64)
            put("lanIp", LanDiscoveryManager.getLocalIpAddress())
        }.toString()

        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null) {
            HybridTransportManager.sendVoiceSignal(context, room, "CALL_OFFER", offerJson)
        }
    }

    fun onIncomingInternetCallOffer(
        context: Context,
        roomId: String,
        roomName: String,
        callerName: String,
        payloadJson: String
    ) {
        if (_callState.value.isActive && !_callState.value.isIncomingRinging) return
        appContext = context.applicationContext

        var peerPub = payloadJson
        var lanIp = ""
        try {
            if (payloadJson.trim().startsWith("{")) {
                val obj = JSONObject(payloadJson)
                peerPub = obj.optString("ecdhPublicKeyBase64", "")
                lanIp = obj.optString("lanIp", "")
            }
        } catch (_: Exception) {}

        if (peerPub.isBlank()) return
        pendingRemotePubKeyB64 = peerPub
        pendingPeerIp = lanIp

        _callState.value = VoiceCallState(
            isActive = true,
            isIncomingRinging = true,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            statusText = "📞 مكالمة صوتية مشفرة واردة من $callerName",
            isSpeakerOn = true
        )

        startRinging(context)
        NotificationHelper.showIncomingCallNotification(context, roomId, roomName, callerName)

        val intent = Intent(context, VoiceCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(VoiceCallActivity.EXTRA_ROOM_ID, roomId)
            putExtra(VoiceCallActivity.EXTRA_ROOM_NAME, roomName)
            putExtra(VoiceCallActivity.EXTRA_CALLER_NAME, callerName)
            putExtra(VoiceCallActivity.EXTRA_INCOMING, true)
        }
        try { context.startActivity(intent) } catch (_: Exception) {}
    }

    fun acceptIncomingCall(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val peerPub = pendingRemotePubKeyB64 ?: return
        val roomId = _callState.value.roomId
        val roomName = _callState.value.roomName
        val room = ChatRepository.getRoomById(context, roomId) ?: return

        stopRinging()
        NotificationHelper.cancelCallNotification(context)

        val localPubB64 = cryptoEngine.generateEphemeralKeyPair(roomId)
        val ok = cryptoEngine.deriveSessionKeys(peerPub, room.roomSecret)
        if (!ok) {
            _callState.value = _callState.value.copy(statusText = "❌ فشل مطابقة مفاتيح التشفير E2EE")
            return
        }

        _callState.value = _callState.value.copy(
            isIncomingRinging = false,
            isKeyVerified = true,
            safetyCode = cryptoEngine.safetyVerificationCode,
            statusText = "🔐 تم تأمين التشفير (E2EE) — جاري فتح مسار الصوت..."
        )

        VoiceCallService.startService(context, roomName)
        startTransport(context.applicationContext, roomId, pendingPeerIp)
        voiceEngine.isSpeakerOn = _callState.value.isSpeakerOn
        voiceEngine.isMuted = _callState.value.isMuted
        voiceEngine.start(context.applicationContext) {}

        val answerJson = JSONObject().apply {
            put("ecdhPublicKeyBase64", localPubB64)
            put("lanIp", LanDiscoveryManager.getLocalIpAddress())
        }.toString()
        HybridTransportManager.sendVoiceSignal(context, room, "CALL_ANSWER", answerJson)

        startDurationTimer()
        startTelemetryUpdater()
    }

    fun onIncomingInternetCallAnswer(context: Context, roomId: String, payloadJson: String) {
        val room = ChatRepository.getRoomById(context, roomId) ?: return
        var peerPub = payloadJson
        var lanIp = ""
        try {
            if (payloadJson.trim().startsWith("{")) {
                val obj = JSONObject(payloadJson)
                peerPub = obj.optString("ecdhPublicKeyBase64", "")
                lanIp = obj.optString("lanIp", "")
            }
        } catch (_: Exception) {}

        if (peerPub.isBlank()) return
        if (lanIp.isNotBlank()) {
            voiceTransport.peerLanIp = lanIp
        }

        val ok = cryptoEngine.deriveSessionKeys(peerPub, room.roomSecret)
        if (!ok) {
            _callState.value = _callState.value.copy(statusText = "❌ فشل اشتقاق مفاتيح التشفير")
            return
        }

        _callState.value = _callState.value.copy(
            isKeyVerified = true,
            safetyCode = cryptoEngine.safetyVerificationCode,
            statusText = "🔐 تم تأمين التشفير (E2EE) — جاري فتح مسار الصوت..."
        )

        voiceEngine.isSpeakerOn = _callState.value.isSpeakerOn
        voiceEngine.isMuted = _callState.value.isMuted
        voiceEngine.start(context.applicationContext) {}
    }

    fun declineIncomingCall(context: Context) {
        val roomId = _callState.value.roomId
        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null) {
            HybridTransportManager.sendVoiceSignal(context, room, "CALL_DECLINE", "")
        }
        hangUp(context)
    }

    /**
     * Toggles Real-Time E2EE Loopback Self-Test:
     * Mic -> ADPCM encode -> AES-256-GCM encrypt -> decrypt -> AudioTrack speaker playback!
     */
    fun toggleLoopbackSelfTest(context: Context) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val nextLoopback = !_callState.value.isLoopbackActive
        val roomId = _callState.value.roomId.ifBlank { "loopback_test" }
        val roomSecret = ChatRepository.getRoomById(context, roomId)?.roomSecret ?: "mfhoom_loopback_secret"

        if (nextLoopback) {
            voiceTransport.loopbackMode = true
            val code = cryptoEngine.initLoopbackSelfKey(roomId, roomSecret)
            if (!_callState.value.isActive) {
                _callState.value = VoiceCallState(
                    isActive = true,
                    roomId = roomId,
                    roomName = "اختبار التشفير والصوت (Loopback)",
                    isKeyVerified = true,
                    safetyCode = code,
                    isLoopbackActive = true,
                    isSpeakerOn = true,
                    statusText = "🔁 تجربة صوتي المشفّر نشطة — تكلم لسماع صوتك"
                )
                startTransport(context.applicationContext, roomId, "")
                startDurationTimer()
                startTelemetryUpdater()
            } else {
                _callState.value = _callState.value.copy(
                    isLoopbackActive = true,
                    isKeyVerified = true,
                    safetyCode = code,
                    statusText = "🔁 تجربة صوتي المشفّر نشطة — تكلم لسماع صوتك"
                )
            }
            voiceTransport.loopbackMode = true
            voiceEngine.isMuted = false
            voiceEngine.isSpeakerOn = true
            voiceEngine.start(context.applicationContext) {}
        } else {
            voiceTransport.loopbackMode = false
            _callState.value = _callState.value.copy(
                isLoopbackActive = false,
                statusText = if (_callState.value.isRemoteAudioConfirmed) {
                    "🟢 متصل صوتياً (E2EE) • ${_callState.value.latencyMs}ms"
                } else {
                    "🔐 تم تأمين التشفير (E2EE) — جاري فتح مسار الصوت..."
                }
            )
        }
    }

    private fun startTransport(ctx: Context, roomId: String, peerIp: String) {
        voiceTransport.start(ctx, roomId, peerIp) { type, senderHash, seq, ts, payload, _ ->
            if (type == E2eeVoiceTransport.PACKET_TYPE_AUDIO && payload.isNotEmpty()) {
                jitterBuffer.push(JitterAudioFrame(seq, senderHash, ts, payload))
            }
        }
    }

    fun toggleMute(): Boolean {
        val next = !_callState.value.isMuted
        voiceEngine.isMuted = next
        _callState.value = _callState.value.copy(isMuted = next)
        return next
    }

    fun toggleSpeaker(context: Context): Boolean {
        val next = !_callState.value.isSpeakerOn
        voiceEngine.setSpeaker(context, next)
        _callState.value = _callState.value.copy(isSpeakerOn = next)
        return next
    }

    fun hangUp(context: Context) {
        stopRinging()
        NotificationHelper.cancelCallNotification(context)
        val roomId = _callState.value.roomId
        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null && _callState.value.isActive && !_callState.value.isLoopbackActive) {
            HybridTransportManager.sendVoiceSignal(context, room, "CALL_HANGUP", "")
        }

        timerJob?.cancel()
        telemetryJob?.cancel()
        timerJob = null
        telemetryJob = null
        pendingRemotePubKeyB64 = null
        pendingPeerIp = ""

        voiceEngine.stop(context)
        voiceTransport.stop()
        cryptoEngine.reset()
        jitterBuffer.clear()

        _callState.value = VoiceCallState(isActive = false, statusText = "تم إنهاء المكالمة")
        VoiceCallService.stopService(context)
    }

    /**
     * Quick 440Hz tone check for Settings hardware diagnostic button.
     */
    fun runAudioSelfTest(context: Context, onUpdate: (String) -> Unit) {
        managerScope.launch {
            try {
                onUpdate("🔊 جاري تشغيل نغمة اختبار 440Hz...")
                val pcm = WidebandVoiceCodec.generateTestTone440Hz(WidebandVoiceCodec.SAMPLE_RATE)
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(WidebandVoiceCodec.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                delay(1100L)
                track.stop()
                track.release()
                onUpdate("✅ السماعة تعمل بنجاح! استخدم زر Loopback لاختبار المايك والتشفير")
            } catch (e: Exception) {
                onUpdate("❌ فشل الاختبار: ${e.message}")
            }
        }
    }

    private fun startDurationTimer() {
        timerJob?.cancel()
        timerJob = managerScope.launch {
            while (isActive && _callState.value.isActive) {
                delay(1000L)
                if (!_callState.value.isIncomingRinging) {
                    _callState.value = _callState.value.copy(
                        durationSeconds = _callState.value.durationSeconds + 1L
                    )
                }
            }
        }
    }

    private fun startTelemetryUpdater() {
        telemetryJob?.cancel()
        telemetryJob = managerScope.launch {
            while (isActive && _callState.value.isActive) {
                delay(150L)
                val remoteCount = voiceTransport.remotePacketCount.get()
                val lat = voiceTransport.lastLatencyMs.get()
                val txKb = voiceTransport.txBytes.get() / 1024L
                val rxKb = voiceTransport.rxBytes.get() / 1024L
                val remRms = voiceEngine.remoteRms
                val locRms = voiceEngine.localRms
                val speaking = remRms > 12
                val path = voiceTransport.getPathLabel()

                val confirmedRemote = remoteCount > 0L && !_callState.value.isLoopbackActive
                val statusStr = when {
                    _callState.value.isIncomingRinging -> _callState.value.statusText
                    _callState.value.isLoopbackActive -> "🔁 تجربة صوتي المشفّر نشطة (Loopback)"
                    confirmedRemote -> "🟢 متصل صوتياً (E2EE) • ${lat}ms"
                    _callState.value.isKeyVerified -> "🔐 تم تأمين التشفير (E2EE) — جاري فتح مسار الصوت..."
                    else -> "جاري الرنين وتبادل مفاتيح التشفير..."
                }

                _callState.value = _callState.value.copy(
                    statusText = statusStr,
                    isRemoteAudioConfirmed = confirmedRemote,
                    txKb = txKb,
                    rxKb = rxKb,
                    latencyMs = lat,
                    transportPath = path,
                    localMicRms = locRms,
                    remoteRms = remRms,
                    isRemoteSpeaking = speaking
                )
            }
        }
    }

    private fun startRinging(ctx: Context) {
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            activeRingtone = RingtoneManager.getRingtone(ctx, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                play()
            }
            val vib = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (vib != null && vib.hasVibrator()) {
                val pattern = longArrayOf(0, 600, 600)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(pattern, 0)
                }
            }
        } catch (_: Exception) {}
    }

    private fun stopRinging() {
        try { activeRingtone?.stop() } catch (_: Exception) {}
        activeRingtone = null
        try {
            val vib = appContext?.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vib?.cancel()
        } catch (_: Exception) {}
    }
}
