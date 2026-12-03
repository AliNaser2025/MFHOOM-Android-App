package com.mfhoom.app

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * Hardware AudioRecord / AudioTrack E2EE Real-Time Voice Pipeline (Zero WebRTC).
 */
class E2eeVoiceEngine(
    private val crypto: VoiceCryptoEngine,
    private val transport: E2eeVoiceTransport,
    private val jitterBuffer: VoiceJitterBuffer
) {

    companion object {
        private const val TAG = "E2eeVoiceEngine"
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)

    @Volatile var isMuted: Boolean = false
    @Volatile var isSpeakerOn: Boolean = true
    @Volatile var localRms: Int = 0
    @Volatile var remoteRms: Int = 0

    private var captureJob: Job? = null
    private var playbackJob: Job? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var audioFocusRequest: AudioFocusRequest? = null

    private val seqCounter = AtomicInteger(1)
    private var localDeviceHash: Int = 0

    fun start(context: Context, onTelemetryTick: () -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        stop(context)

        localDeviceHash = IdentityManager.getDeviceId(context).hashCode()
        isRunning.set(true)
        configureAudioRouting(context.applicationContext, isSpeakerOn)

        startCaptureLoop(context.applicationContext)
        startPlaybackLoop(onTelemetryTick)
    }

    fun stop(context: Context? = null) {
        isRunning.set(false)
        captureJob?.cancel()
        playbackJob?.cancel()
        captureJob = null
        playbackJob = null

        try { aec?.release() } catch (_: Exception) {}
        aec = null
        try { ns?.release() } catch (_: Exception) {}
        ns = null

        localRms = 0
        remoteRms = 0
        jitterBuffer.clear()
        context?.let { restoreAudioRouting(it.applicationContext) }
    }

    fun setSpeaker(context: Context, speakerOn: Boolean) {
        isSpeakerOn = speakerOn
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerRoute(am, speakerOn)
        } catch (_: Exception) {}
    }

    private fun startCaptureLoop(ctx: Context) {
        captureJob = scope.launch {
            val sampleRate = WidebandVoiceCodec.SAMPLE_RATE
            val frameSamples = WidebandVoiceCodec.FRAME_SAMPLES
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf, frameSamples * 4 * 2)

            var recorder: AudioRecord? = null
            try {
                if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    return@launch
                }
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )

                val sessionId = recorder.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) {
                    try {
                        aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    } catch (_: Exception) {}
                }
                if (NoiseSuppressor.isAvailable()) {
                    try {
                        ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                    } catch (_: Exception) {}
                }

                recorder.startRecording()
                val pcmBuf = ShortArray(frameSamples)
                val encState = WidebandVoiceCodec.EncoderState()
                var keepaliveCounter = 0

                while (isActive && isRunning.get()) {
                    var readTotal = 0
                    while (readTotal < frameSamples && isRunning.get()) {
                        val n = recorder.read(pcmBuf, readTotal, frameSamples - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (readTotal < frameSamples) continue

                    val rms = computeRmsPercent(pcmBuf)
                    localRms = if (isMuted) 0 else rms

                    val seq = seqCounter.getAndIncrement()
                    if (!isMuted && crypto.isReady()) {
                        val adpcm = WidebandVoiceCodec.encodeFrame(pcmBuf, encState)
                        val encrypted = crypto.encryptFrame(adpcm, localDeviceHash, seq)
                        if (encrypted != null) {
                            transport.sendPacket(E2eeVoiceTransport.PACKET_TYPE_AUDIO, seq, encrypted)
                        }
                    } else if (crypto.isReady()) {
                        keepaliveCounter++
                        if (keepaliveCounter % 10 == 0) {
                            val pingBytes = "PING".toByteArray(Charsets.UTF_8)
                            val encrypted = crypto.encryptFrame(pingBytes, localDeviceHash, seq)
                            if (encrypted != null) {
                                transport.sendPacket(E2eeVoiceTransport.PACKET_TYPE_KEEPALIVE, seq, encrypted)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Capture loop error: ${e.message}")
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun startPlaybackLoop(onTelemetryTick: () -> Unit) {
        playbackJob = scope.launch {
            val sampleRate = WidebandVoiceCodec.SAMPLE_RATE
            val frameSamples = WidebandVoiceCodec.FRAME_SAMPLES
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf, frameSamples * 4 * 2)

            var track: AudioTrack? = null
            try {
                val attrBuilder = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)

                val format = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()

                val trackBuilder = AudioTrack.Builder()
                    .setAudioAttributes(attrBuilder.build())
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }

                track = trackBuilder.build()
                track.play()

                val silence = ShortArray(frameSamples)
                var ticks = 0

                while (isActive && isRunning.get()) {
                    val frame = jitterBuffer.pop()
                    if (frame != null && crypto.isReady()) {
                        val plainAdpcm = crypto.decryptFrame(frame.encryptedPayload, frame.senderHash, frame.sequenceNumber)
                        if (plainAdpcm != null) {
                            val pcm = WidebandVoiceCodec.decodeFrame(plainAdpcm)
                            remoteRms = computeRmsPercent(pcm)
                            track.write(pcm, 0, pcm.size)
                        } else {
                            remoteRms = 0
                            track.write(silence, 0, silence.size)
                        }
                    } else {
                        remoteRms = 0
                        delay(20L)
                    }

                    ticks++
                    if (ticks % 4 == 0) {
                        onTelemetryTick()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Playback loop error: ${e.message}")
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                try { track?.release() } catch (_: Exception) {}
            }
        }
    }

    private fun computeRmsPercent(pcm: ShortArray): Int {
        if (pcm.isEmpty()) return 0
        var sumSq = 0.0
        for (s in pcm) {
            val d = s.toDouble()
            sumSq += d * d
        }
        val rms = sqrt(sumSq / pcm.size)
        return ((rms / 6500.0) * 100.0).toInt().coerceIn(0, 100)
    }

    private fun configureAudioRouting(ctx: Context, speakerOn: Boolean) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    ).build()
                audioFocusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }

            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isMicrophoneMute = false

            val curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            if (curVol == 0) {
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
                am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (maxVol * 0.75f).toInt().coerceAtLeast(1), 0)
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
                val dev = am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                if (dev != null) am.setCommunicationDevice(dev)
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
}
