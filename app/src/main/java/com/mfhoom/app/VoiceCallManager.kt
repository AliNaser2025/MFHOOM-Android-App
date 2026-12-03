package com.mfhoom.app

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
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
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

data class VoiceCallState(
    val isActive: Boolean = false,
    val isIncomingRinging: Boolean = false,
    val roomId: String = "",
    val roomName: String = "",
    val callerName: String = "",
    val statusText: String = "غير متصل",
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = true,
    val durationSeconds: Long = 0L,
    val peerCount: Int = 0
)

object VoiceCallManager {

    private const val TAG = "VoiceCallManager"

    private val _callState = MutableStateFlow(VoiceCallState())
    val callState: StateFlow<VoiceCallState> = _callState

    private var factory: PeerConnectionFactory? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()

    private val callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var timerJob: Job? = null
    private var appContext: Context? = null

    private var pendingOfferSdp: String? = null
    private var activeRingtone: Ringtone? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    fun startVoiceCall(context: Context, roomId: String, roomName: String, peerIp: String = "", peerPort: Int = 8765) {
        appContext = context.applicationContext
        stopRinging()
        configureAudioRouting(context.applicationContext, speakerOn = true)
        initAudioEngine(context.applicationContext)

        _callState.value = VoiceCallState(
            isActive = true,
            isIncomingRinging = false,
            roomId = roomId,
            roomName = roomName,
            statusText = "🔊 جاري الاتصال الصوتي ($roomName)...",
            isMuted = false,
            isSpeakerOn = true,
            durationSeconds = 0L,
            peerCount = peerConnections.size
        )

        VoiceCallService.startService(context, roomName)
        startDurationTimer()

        // 1. Internet 4G/5G Encrypted Call Offer
        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null) {
            callPeerOverInternet(context, room)
        }
        // 2. LAN Turbo Fast-Path Offer (if reachable)
        if (peerIp.isNotBlank()) {
            callPeerOverLan(peerIp, peerPort, roomId)
        }
    }

    fun onIncomingInternetCallOffer(context: Context, roomId: String, roomName: String, callerName: String, sdp: String) {
        if (_callState.value.isActive && !_callState.value.isIncomingRinging) return
        appContext = context.applicationContext
        pendingOfferSdp = sdp

        _callState.value = VoiceCallState(
            isActive = true,
            isIncomingRinging = true,
            roomId = roomId,
            roomName = roomName,
            callerName = callerName,
            statusText = "📞 مكالمة صوتية واردة من $callerName",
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
        val offerSdp = pendingOfferSdp ?: return
        val roomId = _callState.value.roomId
        val roomName = _callState.value.roomName
        stopRinging()
        NotificationHelper.cancelCallNotification(context)

        configureAudioRouting(context.applicationContext, speakerOn = true)
        initAudioEngine(context.applicationContext)

        _callState.value = _callState.value.copy(
            isIncomingRinging = false,
            statusText = "🟢 جاري ربط الصوت...",
            isSpeakerOn = true
        )

        VoiceCallService.startService(context, roomName)
        startDurationTimer()

        callScope.launch {
            val pc = createVoicePeerConnection(roomId) ?: return@launch
            val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
            pc.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    pc.createAnswer(object : SimpleSdpObserver() {
                        override fun onCreateSuccess(ans: SessionDescription?) {
                            if (ans == null) return
                            pc.setLocalDescription(object : SimpleSdpObserver() {
                                override fun onSetSuccess() {
                                    val room = ChatRepository.getRoomById(context, roomId)
                                    if (room != null) {
                                        HybridTransportManager.sendVoiceSignal(context, room, "CALL_ANSWER", ans.description)
                                    }
                                    _callState.value = _callState.value.copy(
                                        statusText = "🟢 متصل صوتياً ($roomName)",
                                        peerCount = peerConnections.size
                                    )
                                }
                            }, ans)
                        }
                    }, MediaConstraints())
                }
            }, remoteDesc)
        }
    }

    fun declineIncomingCall(context: Context) {
        val roomId = _callState.value.roomId
        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null) {
            HybridTransportManager.sendVoiceSignal(context, room, "CALL_DECLINE", "")
        }
        hangUp(context)
    }

    fun onIncomingInternetCallAnswer(roomId: String, sdp: String) {
        val pc = peerConnections[roomId] ?: return
        pc.setRemoteDescription(SimpleSdpObserver(), SessionDescription(SessionDescription.Type.ANSWER, sdp))
        _callState.value = _callState.value.copy(
            statusText = "🟢 متصل صوتياً الآن",
            peerCount = peerConnections.size
        )
    }

    private fun callPeerOverInternet(context: Context, room: ChatRoom) {
        callScope.launch {
            try {
                val pc = createVoicePeerConnection(room.id) ?: return@launch
                var offerSent = false
                pc.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc == null) return
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                if (!offerSent) {
                                    offerSent = true
                                    HybridTransportManager.sendVoiceSignal(context, room, "CALL_OFFER", desc.description)
                                }
                            }
                        }, desc)
                    }
                }, MediaConstraints())
            } catch (e: Exception) {
                Log.w(TAG, "Internet voice offer error: ${e.message}")
            }
        }
    }

    private fun initAudioEngine(ctx: Context) {
        if (factory == null) {
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions()
                )
                val adm = JavaAudioDeviceModule.builder(ctx)
                    .setUseHardwareAcousticEchoCanceler(true)
                    .setUseHardwareNoiseSuppressor(true)
                    .createAudioDeviceModule()
                factory = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(adm)
                    .createPeerConnectionFactory()
            } catch (e: Throwable) {
                Log.e(TAG, "WebRTC Voice init error: ${e.message}")
            }
        }

        if (localAudioTrack == null && factory != null) {
            try {
                val audioConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                }
                localAudioSource = factory?.createAudioSource(audioConstraints)
                localAudioTrack = factory?.createAudioTrack("MFHOOM_MIC_TRACK", localAudioSource)
                localAudioTrack?.setEnabled(true)
            } catch (e: Throwable) {
                Log.e(TAG, "AudioTrack creation failed: ${e.message}")
            }
        }
    }

    private fun configureAudioRouting(ctx: Context, speakerOn: Boolean) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    ).build()
                audioFocusRequest = focusReq
                am.requestAudioFocus(focusReq)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isMicrophoneMute = false
            am.isSpeakerphoneOn = speakerOn
        } catch (e: Exception) {
            Log.w(TAG, "Audio routing error: ${e.message}")
        }
    }

    private fun restoreAudioRouting(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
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

    private fun callPeerOverLan(peerIp: String, peerPort: Int, roomId: String) {
        callScope.launch {
            try {
                val pc = createVoicePeerConnection(peerIp) ?: return@launch
                var offerSent = false
                pc.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription?) {
                        if (desc == null) return
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                if (!offerSent) {
                                    offerSent = true
                                    postVoiceSignal(peerIp, peerPort, roomId, "offer", desc.description)
                                }
                            }
                        }, desc)
                    }
                }, MediaConstraints())
            } catch (e: Exception) {
                Log.w(TAG, "LAN voice call offer error: ${e.message}")
            }
        }
    }

    fun handleIncomingVoiceSignal(context: Context, senderIp: String, jsonBody: String): String {
        appContext = context.applicationContext
        configureAudioRouting(context.applicationContext, speakerOn = true)
        initAudioEngine(context.applicationContext)

        return try {
            val obj = JSONObject(jsonBody)
            val type = obj.optString("type", "")
            val sdp = obj.optString("sdp", "")
            val roomId = obj.optString("roomId", senderIp)

            if (type == "offer" && sdp.isNotBlank()) {
                val pc = createVoicePeerConnection(senderIp) ?: return """{"status":"error"}"""
                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
                var answerSdp = ""
                val latch = java.util.concurrent.CountDownLatch(1)

                pc.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        pc.createAnswer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(ans: SessionDescription?) {
                                if (ans != null) {
                                    pc.setLocalDescription(SimpleSdpObserver(), ans)
                                    answerSdp = ans.description
                                }
                                latch.countDown()
                            }
                            override fun onCreateFailure(err: String?) { latch.countDown() }
                        }, MediaConstraints())
                    }
                    override fun onSetFailure(err: String?) { latch.countDown() }
                }, remoteDesc)

                latch.await(4, java.util.concurrent.TimeUnit.SECONDS)

                if (!_callState.value.isActive) {
                    _callState.value = VoiceCallState(
                        isActive = true,
                        isIncomingRinging = false,
                        roomId = roomId,
                        roomName = "مكالمة LAN ($senderIp)",
                        statusText = "🟢 متصل صوتياً مع $senderIp",
                        isSpeakerOn = true,
                        peerCount = peerConnections.size
                    )
                    VoiceCallService.startService(context, "مكالمة صوتية ($senderIp)")
                    startDurationTimer()
                }
                JSONObject().apply {
                    put("status", "ok")
                    put("type", "answer")
                    put("sdp", answerSdp)
                }.toString()
            } else if (type == "answer" && sdp.isNotBlank()) {
                val pc = peerConnections[senderIp]
                pc?.setRemoteDescription(SimpleSdpObserver(), SessionDescription(SessionDescription.Type.ANSWER, sdp))
                _callState.value = _callState.value.copy(
                    statusText = "🟢 متصل صوتياً ($senderIp)",
                    peerCount = peerConnections.size
                )
                """{"status":"ok"}"""
            } else {
                """{"status":"ignored"}"""
            }
        } catch (e: Exception) {
            """{"status":"error","message":"${e.message}"}"""
        }
    }

    private fun postVoiceSignal(peerIp: String, peerPort: Int, roomId: String, type: String, sdp: String) {
        try {
            val url = URL("http://$peerIp:$peerPort/api/voice_signal")
            val payload = JSONObject().apply {
                put("roomId", roomId)
                put("type", type)
                put("sdp", sdp)
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            conn.outputStream.use { it.write(payload); it.flush() }
            if (conn.responseCode in 200..299) {
                val respStr = conn.inputStream.bufferedReader().readText()
                val respObj = JSONObject(respStr)
                val ansSdp = respObj.optString("sdp", "")
                if (ansSdp.isNotBlank()) {
                    peerConnections[peerIp]?.setRemoteDescription(
                        SimpleSdpObserver(),
                        SessionDescription(SessionDescription.Type.ANSWER, ansSdp)
                    )
                    _callState.value = _callState.value.copy(
                        statusText = "🟢 متصل صوتياً ($peerIp)",
                        peerCount = peerConnections.size
                    )
                }
            }
            conn.disconnect()
        } catch (e: Exception) {
            Log.w(TAG, "postVoiceSignal failed: ${e.message}")
        }
    }

    private fun createVoicePeerConnection(peerKey: String): PeerConnection? {
        val f = factory ?: return null
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers)

        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                if (s == PeerConnection.IceConnectionState.CONNECTED) {
                    _callState.value = _callState.value.copy(
                        statusText = "🟢 صوت فائق الجودة متصل",
                        peerCount = peerConnections.size
                    )
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {
                stream?.audioTracks?.forEach { it.setEnabled(true) }
            }
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: org.webrtc.DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                (receiver?.track() as? AudioTrack)?.setEnabled(true)
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                (transceiver?.receiver?.track() as? AudioTrack)?.setEnabled(true)
            }
        }) ?: return null

        localAudioTrack?.let { track ->
            pc.addTrack(track, listOf("MFHOOM_VOICE_STREAM"))
        }
        peerConnections[peerKey] = pc
        return pc
    }

    fun toggleMute(): Boolean {
        val nextMute = !_callState.value.isMuted
        localAudioTrack?.setEnabled(!nextMute)
        try {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMicrophoneMute = nextMute
        } catch (_: Exception) {}
        _callState.value = _callState.value.copy(isMuted = nextMute)
        return nextMute
    }

    fun toggleSpeaker(context: Context): Boolean {
        val nextSpeaker = !_callState.value.isSpeakerOn
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = nextSpeaker
        } catch (_: Exception) {}
        _callState.value = _callState.value.copy(isSpeakerOn = nextSpeaker)
        return nextSpeaker
    }

    fun hangUp(context: Context) {
        stopRinging()
        NotificationHelper.cancelCallNotification(context)
        val roomId = _callState.value.roomId
        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null && _callState.value.isActive) {
            HybridTransportManager.sendVoiceSignal(context, room, "CALL_HANGUP", "")
        }

        timerJob?.cancel()
        timerJob = null
        pendingOfferSdp = null
        peerConnections.values.forEach {
            try { it.close() } catch (_: Exception) {}
        }
        peerConnections.clear()
        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        localAudioTrack = null
        try { localAudioSource?.dispose() } catch (_: Exception) {}
        localAudioSource = null
        restoreAudioRouting(context.applicationContext)

        _callState.value = VoiceCallState(isActive = false, isIncomingRinging = false, statusText = "تم إنهاء المكالمة")
        VoiceCallService.stopService(context)
    }

    private fun startDurationTimer() {
        timerJob?.cancel()
        timerJob = callScope.launch {
            while (isActive && _callState.value.isActive && !_callState.value.isIncomingRinging) {
                delay(1000L)
                _callState.value = _callState.value.copy(
                    durationSeconds = _callState.value.durationSeconds + 1L
                )
            }
        }
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
