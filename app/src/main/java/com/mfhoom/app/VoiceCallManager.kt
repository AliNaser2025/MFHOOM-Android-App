package com.mfhoom.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack as AndroidAudioTrack
import android.media.MediaRecorder
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sin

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
    val peerCount: Int = 0,
    val iceState: String = "NEW",
    val txKb: Long = 0L,
    val rxKb: Long = 0L,
    val localAudioLevel: Float = 0f,
    val remoteAudioLevel: Float = 0f,
    val isRemoteSpeaking: Boolean = false,
    val diagnosticMessage: String = "",
    val isDiagnosticHealthy: Boolean = false
)

object VoiceCallManager {

    private const val TAG = "VoiceCallManager"

    private val _callState = MutableStateFlow(VoiceCallState())
    val callState: StateFlow<VoiceCallState> = _callState

    private var factory: PeerConnectionFactory? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val pendingRemoteIceCandidates = ConcurrentHashMap<String, MutableList<IceCandidate>>()

    private val callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var timerJob: Job? = null
    private var statsJob: Job? = null
    private var appContext: Context? = null

    private var pendingOfferSdp: String? = null
    private var activeRingtone: Ringtone? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var lastRemoteAudioEnergy = 0.0
    private var zeroRxSecondsCount = 0
    private var iceRestartAttempted = false

    private fun sdpAudioConstraints(iceRestart: Boolean = false): MediaConstraints {
        return MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
    }

    fun startVoiceCall(context: Context, roomId: String, roomName: String, peerIp: String = "", peerPort: Int = 8765) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        appContext = context.applicationContext
        stopRinging()
        zeroRxSecondsCount = 0
        iceRestartAttempted = false
        lastRemoteAudioEnergy = 0.0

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
            peerCount = peerConnections.size,
            iceState = "CHECKING"
        )

        VoiceCallService.startService(context, roomName)
        startDurationTimer()
        startStatsPolling(context.applicationContext)

        val room = ChatRepository.getRoomById(context, roomId)
        if (room != null) {
            callPeerOverInternet(context.applicationContext, room, iceRestart = false)
        }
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
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val offerSdp = pendingOfferSdp ?: return
        val roomId = _callState.value.roomId
        val roomName = _callState.value.roomName
        stopRinging()
        NotificationHelper.cancelCallNotification(context)
        zeroRxSecondsCount = 0
        iceRestartAttempted = false

        configureAudioRouting(context.applicationContext, speakerOn = true)
        initAudioEngine(context.applicationContext)

        _callState.value = _callState.value.copy(
            isIncomingRinging = false,
            statusText = "🟢 جاري ربط الصوت...",
            isSpeakerOn = true,
            iceState = "CHECKING"
        )

        VoiceCallService.startService(context, roomName)
        startDurationTimer()
        startStatsPolling(context.applicationContext)

        callScope.launch {
            val pc = createVoicePeerConnection(context.applicationContext, roomId) ?: return@launch
            val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
            pc.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    drainPendingIceCandidates(roomId, pc)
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
                    }, sdpAudioConstraints())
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
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                drainPendingIceCandidates(roomId, pc)
                _callState.value = _callState.value.copy(
                    statusText = "🟢 متصل صوتياً الآن",
                    peerCount = peerConnections.size
                )
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun onIncomingInternetIceCandidate(roomId: String, iceJson: String) {
        try {
            val obj = JSONObject(iceJson)
            val candidate = IceCandidate(
                obj.optString("sdpMid"),
                obj.optInt("sdpMLineIndex"),
                obj.optString("candidate")
            )
            val pc = peerConnections[roomId]
            if (pc == null || pc.remoteDescription == null) {
                val queue = pendingRemoteIceCandidates.getOrPut(roomId) {
                    Collections.synchronizedList(mutableListOf())
                }
                queue.add(candidate)
            } else {
                pc.addIceCandidate(candidate)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse remote ICE candidate: ${e.message}")
        }
    }

    private fun drainPendingIceCandidates(peerKey: String, pc: PeerConnection) {
        val queue = pendingRemoteIceCandidates.remove(peerKey) ?: return
        synchronized(queue) {
            for (c in queue) {
                try { pc.addIceCandidate(c) } catch (_: Exception) {}
            }
        }
    }

    private fun callPeerOverInternet(context: Context, room: ChatRoom, iceRestart: Boolean) {
        callScope.launch {
            try {
                val pc = peerConnections[room.id] ?: createVoicePeerConnection(context, room.id) ?: return@launch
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
                }, sdpAudioConstraints(iceRestart))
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
                localAudioTrack = factory?.createAudioTrack("MFHOOM_AUDIO_0", localAudioSource)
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

            // Raise call volume if muted at 0
            val curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            if (curVol == 0) {
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (maxVol * 0.7f).toInt().coerceAtLeast(1), 0)
            }

            applySpeakerRoute(am, speakerOn)
        } catch (e: Exception) {
            Log.w(TAG, "Audio routing error: ${e.message}")
        }
    }

    private fun applySpeakerRoute(am: AudioManager, speakerOn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val targetType = if (speakerOn) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                val device = am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                if (device != null) {
                    am.setCommunicationDevice(device)
                }
            } catch (_: Exception) {}
        }
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = speakerOn
    }

    private fun restoreAudioRouting(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { am.clearCommunicationDevice() } catch (_: Exception) {}
            }
            @Suppress("DEPRECATION")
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
        val ctx = appContext ?: return
        callScope.launch {
            try {
                val pc = createVoicePeerConnection(ctx, peerIp) ?: return@launch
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
                }, sdpAudioConstraints())
            } catch (e: Exception) {
                Log.w(TAG, "LAN voice call offer error: ${e.message}")
            }
        }
    }

    fun handleIncomingVoiceSignal(context: Context, senderIp: String, jsonBody: String): String {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return """{"status":"error","message":"missing_record_audio"}"""
        }
        appContext = context.applicationContext
        configureAudioRouting(context.applicationContext, speakerOn = true)
        initAudioEngine(context.applicationContext)

        return try {
            val obj = JSONObject(jsonBody)
            val type = obj.optString("type", "")
            val sdp = obj.optString("sdp", "")
            val roomId = obj.optString("roomId", senderIp)

            if (type == "offer" && sdp.isNotBlank()) {
                val pc = createVoicePeerConnection(context.applicationContext, senderIp) ?: return """{"status":"error"}"""
                val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, sdp)
                var answerSdp = ""
                val latch = java.util.concurrent.CountDownLatch(1)

                pc.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        drainPendingIceCandidates(senderIp, pc)
                        pc.createAnswer(object : SimpleSdpObserver() {
                            override fun onCreateSuccess(ans: SessionDescription?) {
                                if (ans != null) {
                                    pc.setLocalDescription(SimpleSdpObserver(), ans)
                                    answerSdp = ans.description
                                }
                                latch.countDown()
                            }
                            override fun onCreateFailure(err: String?) { latch.countDown() }
                        }, sdpAudioConstraints())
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
                    startStatsPolling(context.applicationContext)
                }
                JSONObject().apply {
                    put("status", "ok")
                    put("type", "answer")
                    put("sdp", answerSdp)
                }.toString()
            } else if (type == "answer" && sdp.isNotBlank()) {
                val pc = peerConnections[senderIp]
                pc?.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        drainPendingIceCandidates(senderIp, pc)
                    }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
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
                    val pc = peerConnections[peerIp]
                    pc?.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            drainPendingIceCandidates(peerIp, pc)
                        }
                    }, SessionDescription(SessionDescription.Type.ANSWER, ansSdp))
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

    private fun createVoicePeerConnection(ctx: Context, peerKey: String): PeerConnection? {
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
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp")
                .setUsername("openrelayproject")
                .setPassword("openrelayproject")
                .createIceServer()
        )
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = f.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                val stateStr = s?.name ?: "UNKNOWN"
                _callState.value = _callState.value.copy(iceState = stateStr)
                when (s) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        _callState.value = _callState.value.copy(
                            statusText = "🟢 مسار الصوت متصل",
                            peerCount = peerConnections.size
                        )
                    }
                    PeerConnection.IceConnectionState.FAILED -> {
                        _callState.value = _callState.value.copy(
                            diagnosticMessage = "⚠️ جاري إعادة ربط مسار الصوت...",
                            isDiagnosticHealthy = false
                        )
                        if (!iceRestartAttempted) {
                            iceRestartAttempted = true
                            val room = ChatRepository.getRoomById(ctx, peerKey)
                            if (room != null) callPeerOverInternet(ctx, room, iceRestart = true)
                        }
                    }
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(c: IceCandidate?) {
                if (c == null) return
                val room = ChatRepository.getRoomById(ctx, peerKey) ?: return
                val iceJson = JSONObject().apply {
                    put("sdpMid", c.sdpMid)
                    put("sdpMLineIndex", c.sdpMLineIndex)
                    put("candidate", c.sdp)
                }.toString()
                HybridTransportManager.sendVoiceSignal(ctx, room, "CALL_ICE", iceJson)
            }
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

        // CRITICAL: Add local audio track BEFORE createOffer() / createAnswer()
        localAudioTrack?.let { track ->
            track.setEnabled(true)
            pc.addTrack(track, listOf("MFHOOM_STREAM"))
        }
        peerConnections[peerKey] = pc
        return pc
    }

    private fun startStatsPolling(ctx: Context) {
        statsJob?.cancel()
        statsJob = callScope.launch {
            while (isActive && _callState.value.isActive) {
                delay(250L)
                if (_callState.value.isIncomingRinging) continue
                val pc = peerConnections.values.firstOrNull() ?: continue
                pc.getStats { report ->
                    var txBytes = 0L
                    var rxBytes = 0L
                    var localLevel = 0f
                    var remoteLevel = 0f
                    var remoteEnergy = 0.0

                    for (stat in report.statsMap.values) {
                        when (stat.type) {
                            "outbound-rtp" -> {
                                if (stat.members["kind"] == "audio") {
                                    txBytes += (stat.members["bytesSent"] as? Number)?.toLong() ?: 0L
                                }
                            }
                            "media-source" -> {
                                if (stat.members["kind"] == "audio") {
                                    localLevel = (stat.members["audioLevel"] as? Number)?.toFloat() ?: 0f
                                }
                            }
                            "inbound-rtp" -> {
                                if (stat.members["kind"] == "audio") {
                                    rxBytes += (stat.members["bytesReceived"] as? Number)?.toLong() ?: 0L
                                    remoteLevel = (stat.members["audioLevel"] as? Number)?.toFloat() ?: 0f
                                    remoteEnergy = (stat.members["totalAudioEnergy"] as? Number)?.toDouble() ?: 0.0
                                }
                            }
                        }
                    }

                    val txKb = txBytes / 1024L
                    val rxKb = rxBytes / 1024L
                    val speaking = remoteLevel > 0.01f || (remoteEnergy > lastRemoteAudioEnergy + 0.0005)
                    lastRemoteAudioEnergy = remoteEnergy

                    val ice = _callState.value.iceState
                    val connected = ice == "CONNECTED" || ice == "COMPLETED"
                    val healthy = connected && rxKb > 0L

                    val diagMsg = when {
                        healthy -> "الصوت متصل ويعمل ✓"
                        _callState.value.durationSeconds >= 5L && rxKb == 0L -> "جاري إعادة ربط مسار الصوت..."
                        else -> "جاري فحص مسار الصوت..."
                    }

                    _callState.value = _callState.value.copy(
                        txKb = txKb,
                        rxKb = rxKb,
                        localAudioLevel = if (_callState.value.isMuted) 0f else localLevel,
                        remoteAudioLevel = remoteLevel,
                        isRemoteSpeaking = speaking,
                        diagnosticMessage = diagMsg,
                        isDiagnosticHealthy = healthy
                    )
                }

                if (_callState.value.rxKb == 0L && _callState.value.durationSeconds >= 5L && !iceRestartAttempted) {
                    zeroRxSecondsCount++
                    if (zeroRxSecondsCount >= 20) { // ~5 seconds of polling
                        iceRestartAttempted = true
                        val rId = _callState.value.roomId
                        val room = ChatRepository.getRoomById(ctx, rId)
                        if (room != null) callPeerOverInternet(ctx, room, iceRestart = true)
                    }
                }
            }
        }
    }

    fun runAudioSelfTest(context: Context, onUpdate: (String) -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onUpdate("❌ يرجى منح إذن الميكروفون أولاً")
            return
        }
        callScope.launch {
            try {
                configureAudioRouting(context.applicationContext, speakerOn = true)
                onUpdate("🔊 جاري تشغيل نغمة اختبار السماعة...")

                val sampleRate = 16000
                val toneSamples = sampleRate // 1 second 880Hz tone
                val toneBuf = ShortArray(toneSamples)
                for (i in 0 until toneSamples) {
                    toneBuf[i] = (sin(2.0 * Math.PI * 880.0 * i / sampleRate) * 12000).toInt().toShort()
                }

                val track = AndroidAudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(toneBuf.size * 2)
                    .setTransferMode(AndroidAudioTrack.MODE_STATIC)
                    .build()

                track.write(toneBuf, 0, toneBuf.size)
                track.play()
                delay(1100L)
                track.stop()
                track.release()

                onUpdate("🎙️ تكلم الآن لمدة ثانيتين لاختبار المايك...")
                val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf.coerceAtLeast(sampleRate * 2)
                )

                val recBuf = ShortArray(sampleRate * 2)
                record.startRecording()
                var offset = 0
                while (offset < recBuf.size) {
                    val read = record.read(recBuf, offset, (recBuf.size - offset).coerceAtMost(1024))
                    if (read <= 0) break
                    offset += read
                }
                record.stop()
                record.release()

                onUpdate("🔁 جاري إعادة تشغيل صوتك من المايك...")
                val playBack = AndroidAudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(offset * 2)
                    .setTransferMode(AndroidAudioTrack.MODE_STATIC)
                    .build()
                playBack.write(recBuf, 0, offset)
                playBack.play()
                delay(2100L)
                playBack.stop()
                playBack.release()

                onUpdate("✅ اكتمل اختبار السماعة والمايك بنجاح!")
                if (!_callState.value.isActive) {
                    restoreAudioRouting(context.applicationContext)
                }
            } catch (e: Exception) {
                onUpdate("❌ فشل الاختبار: ${e.message}")
            }
        }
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
            applySpeakerRoute(am, nextSpeaker)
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
        statsJob?.cancel()
        statsJob = null
        pendingOfferSdp = null
        pendingRemoteIceCandidates.clear()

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
