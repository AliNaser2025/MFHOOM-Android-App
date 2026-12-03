package com.mfhoom.app

import android.content.Context
import android.util.Base64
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-Config Encrypted Internet Bridge using MQTT-over-WebSocket TLS (4G/5G/Wi-Fi).
 * All payloads published to mfhoom/v4/rooms/<roomId> are AES-256-GCM encrypted using roomSecret.
 */
object InternetSignalingClient {

    private const val TAG = "InternetSignaling"
    private const val DEFAULT_BROKER_WS = "wss://broker.emqx.io:8084/mqtt"
    private const val PREFS_NAME = "mfhoom_v4_net_prefs"
    private const val KEY_CUSTOM_BROKER = "custom_ws_broker"

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var appContext: Context? = null
    private var packetIdCounter = 1
    private var isConnecting = false

    private var onRoomMessageReceived: ((roomId: String, decryptedJson: String) -> Unit)? = null

    fun setBrokerUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CUSTOM_BROKER, url.trim()).apply()
        reconnect()
    }

    fun getBrokerUrl(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_BROKER, null)
        return if (!saved.isNullOrBlank()) saved else DEFAULT_BROKER_WS
    }

    fun start(
        context: Context,
        onMessage: (roomId: String, decryptedJson: String) -> Unit
    ) {
        appContext = context.applicationContext
        onRoomMessageReceived = onMessage
        if (_isConnected.value || isConnecting) return
        connectInternal()
    }

    fun reconnect() {
        try { webSocket?.close(1000, "reconnect") } catch (_: Exception) {}
        webSocket = null
        _isConnected.value = false
        isConnecting = false
        connectInternal()
    }

    private fun connectInternal() {
        val ctx = appContext ?: return
        if (isConnecting) return
        isConnecting = true

        val brokerUrl = getBrokerUrl(ctx)
        val req = Request.Builder()
            .url(brokerUrl)
            .addHeader("Sec-WebSocket-Protocol", "mqtt")
            .build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnecting = false
                val clientId = "mfhoom_${IdentityManager.getDeviceId(ctx)}_${System.currentTimeMillis() % 10000}"
                ws.send(buildMqttConnectPacket(clientId))
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleIncomingMqttPacket(bytes.toByteArray())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failure: ${t.message}")
                isConnecting = false
                _isConnected.value = false
                scheduleReconnect()
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                isConnecting = false
                _isConnected.value = false
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        scope.launch {
            delay(5000L)
            if (!_isConnected.value && !isConnecting && appContext != null) {
                connectInternal()
            }
        }
    }

    fun subscribeRoom(roomId: String) {
        val ws = webSocket ?: return
        if (!_isConnected.value) return
        val topic = "mfhoom/v4/rooms/$roomId"
        ws.send(buildMqttSubscribePacket(nextPacketId(), topic))
    }

    fun publishEncrypted(roomId: String, roomSecret: String, plainJson: String) {
        val ws = webSocket ?: return
        if (!_isConnected.value) return
        scope.launch {
            try {
                val encrypted = encryptAesGcm(plainJson, roomSecret)
                val topic = "mfhoom/v4/rooms/$roomId"
                ws.send(buildMqttPublishPacket(topic, encrypted.toByteArray(Charsets.UTF_8)))
            } catch (e: Exception) {
                Log.w(TAG, "Publish error: ${e.message}")
            }
        }
    }

    private fun subscribeAllJoinedRooms() {
        val ctx = appContext ?: return
        val rooms = ChatRepository.loadRooms(ctx)
        for (r in rooms) {
            subscribeRoom(r.id)
        }
        subscribeRoom(IdentityManager.getDeviceId(ctx))
    }

    private fun startMqttHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && _isConnected.value) {
                delay(30_000L)
                try {
                    webSocket?.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString()) // PINGREQ
                } catch (_: Exception) {}
            }
        }
    }

    private fun handleIncomingMqttPacket(data: ByteArray) {
        if (data.isEmpty()) return
        val packetType = (data[0].toInt() and 0xF0) shr 4
        when (packetType) {
            2 -> { // CONNACK
                _isConnected.value = true
                subscribeAllJoinedRooms()
                startMqttHeartbeat()
            }
            3 -> { // PUBLISH
                try {
                    var idx = 1
                    var multiplier = 1
                    var remLen = 0
                    while (idx < data.size) {
                        val digit = data[idx++].toInt() and 0xFF
                        remLen += (digit and 127) * multiplier
                        multiplier *= 128
                        if ((digit and 128) == 0) break
                    }
                    if (idx + 2 > data.size) return
                    val topicLen = ((data[idx].toInt() and 0xFF) shl 8) or (data[idx + 1].toInt() and 0xFF)
                    idx += 2
                    if (idx + topicLen > data.size) return
                    val topic = String(data, idx, topicLen, Charsets.UTF_8)
                    idx += topicLen
                    val qos = (data[0].toInt() and 0x06) shr 1
                    if (qos > 0) idx += 2
                    if (idx > data.size) return
                    val payloadStr = String(data, idx, data.size - idx, Charsets.UTF_8)

                    val roomId = topic.removePrefix("mfhoom/v4/rooms/")
                    val ctx = appContext ?: return
                    val room = ChatRepository.getRoomById(ctx, roomId)
                    val secret = room?.roomSecret ?: "mfhoom_global_lobby_key_v4"
                    val decrypted = decryptAesGcm(payloadStr, secret) ?: return
                    onRoomMessageReceived?.invoke(roomId, decrypted)
                } catch (e: Exception) {
                    Log.w(TAG, "PUBLISH parse error: ${e.message}")
                }
            }
        }
    }

    // ── Compact MQTT 3.1.1 Packet Builders ──

    private fun nextPacketId(): Int {
        packetIdCounter = (packetIdCounter % 65000) + 1
        return packetIdCounter
    }

    private fun encodeMqttString(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        return byteArrayOf(((b.size shr 8) and 0xFF).toByte(), (b.size and 0xFF).toByte()) + b
    }

    private fun encodeRemainingLength(len: Int): ByteArray {
        var x = len
        val out = ByteArrayOutputStream()
        do {
            var digit = x % 128
            x /= 128
            if (x > 0) digit = digit or 0x80
            out.write(digit)
        } while (x > 0)
        return out.toByteArray()
    }

    private fun buildMqttConnectPacket(clientId: String): ByteString {
        val varHeader = encodeMqttString("MQTT") + byteArrayOf(0x04, 0x02, 0x00, 0x3C) // v3.1.1, CleanSession, KeepAlive 60s
        val payload = encodeMqttString(clientId)
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(0x10) + rem + varHeader + payload).toByteString()
    }

    private fun buildMqttSubscribePacket(packetId: Int, topic: String): ByteString {
        val varHeader = byteArrayOf(((packetId shr 8) and 0xFF).toByte(), (packetId and 0xFF).toByte())
        val payload = encodeMqttString(topic) + byteArrayOf(0x00) // QoS 0
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(0x82.toByte()) + rem + varHeader + payload).toByteString()
    }

    private fun buildMqttPublishPacket(topic: String, payload: ByteArray): ByteString {
        val varHeader = encodeMqttString(topic)
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(0x30) + rem + varHeader + payload).toByteString()
    }

    // ── AES-256-GCM Room Encryption ──

    private fun deriveKey(secret: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, "AES")
    }

    private fun encryptAesGcm(plain: String, secret: String): String {
        val iv = ByteArray(12)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(secret), GCMParameterSpec(128, iv))
        val cipherBytes = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = iv + cipherBytes
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decryptAesGcm(encoded: String, secret: String): String? {
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 13) return null
            val iv = combined.copyOfRange(0, 12)
            val cipherBytes = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deriveKey(secret), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }
}
