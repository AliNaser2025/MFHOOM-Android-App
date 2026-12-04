package com.mfhoom.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
 * - Uses persistent clientId + cleanSession = false + QoS 1 for reliable message delivery across offline gaps.
 * - Uses QoS 0 for ephemeral typing / presence / sync control packets.
 * - Listens to ConnectivityManager.NetworkCallback for automatic reconnect & catch-up sync.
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
    @Volatile
    private var isConnecting = false
    private var networkCallbackRegistered = false

    private var onRoomMessageReceived: ((roomId: String, decryptedJson: String) -> Unit)? = null
    private var onReconnectedCallback: (() -> Unit)? = null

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
        onReconnected: (() -> Unit)? = null,
        onMessage: (roomId: String, decryptedJson: String) -> Unit
    ) {
        appContext = context.applicationContext
        onRoomMessageReceived = onMessage
        onReconnectedCallback = onReconnected
        registerNetworkCallback(context.applicationContext)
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

    private fun registerNetworkCallback(ctx: Context) {
        if (networkCallbackRegistered) return
        networkCallbackRegistered = true
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!_isConnected.value && !isConnecting) {
                        connectInternal()
                    } else if (_isConnected.value) {
                        onReconnectedCallback?.invoke()
                    }
                }
            })
        } catch (_: Throwable) {}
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
                // Deterministic clientId + cleanSession=false for persistent offline broker queueing
                val clientId = "mfhoom_user_${IdentityManager.getDeviceId(ctx)}"
                ws.send(buildMqttConnectPacket(clientId, cleanSession = false))
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleIncomingMqttPacket(ws, bytes.toByteArray())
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
            delay(4000L)
            if (!_isConnected.value && !isConnecting && appContext != null) {
                connectInternal()
            }
        }
    }

    fun subscribeRoom(roomId: String) {
        val ws = webSocket ?: return
        if (!_isConnected.value) return
        val topic = "mfhoom/v4/rooms/$roomId"
        ws.send(buildMqttSubscribePacket(nextPacketId(), topic, qos = 1))
    }

    fun publishEncrypted(roomId: String, roomSecret: String, plainJson: String, qos: Int = 1) {
        val ws = webSocket ?: return
        if (!_isConnected.value) return
        scope.launch {
            try {
                val encrypted = encryptAesGcm(plainJson, roomSecret)
                val topic = "mfhoom/v4/rooms/$roomId"
                val pktId = if (qos > 0) nextPacketId() else 0
                ws.send(buildMqttPublishPacket(topic, encrypted.toByteArray(Charsets.UTF_8), qos = qos, packetId = pktId))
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

    private fun handleIncomingMqttPacket(ws: WebSocket, data: ByteArray) {
        if (data.isEmpty()) return
        val packetType = (data[0].toInt() and 0xF0) shr 4
        when (packetType) {
            2 -> { // CONNACK
                _isConnected.value = true
                subscribeAllJoinedRooms()
                startMqttHeartbeat()
                onReconnectedCallback?.invoke()
            }
            3 -> { // PUBLISH
                try {
                    var idx = 1
                    while (idx < data.size) {
                        val digit = data[idx++].toInt() and 0xFF
                        if ((digit and 128) == 0) break
                    }
                    if (idx + 2 > data.size) return
                    val topicLen = ((data[idx].toInt() and 0xFF) shl 8) or (data[idx + 1].toInt() and 0xFF)
                    idx += 2
                    if (idx + topicLen > data.size) return
                    val topic = String(data, idx, topicLen, Charsets.UTF_8)
                    idx += topicLen
                    val qos = (data[0].toInt() and 0x06) shr 1
                    if (qos > 0) {
                        if (idx + 2 > data.size) return
                        val pktHi = data[idx]
                        val pktLo = data[idx + 1]
                        idx += 2
                        // Send PUBACK for QoS 1 so broker clears queued delivery
                        if (qos == 1) {
                            try {
                                ws.send(byteArrayOf(0x40, 0x02, pktHi, pktLo).toByteString())
                            } catch (_: Exception) {}
                        }
                    }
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

    @Synchronized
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

    private fun buildMqttConnectPacket(clientId: String, cleanSession: Boolean): ByteString {
        val flags: Byte = if (cleanSession) 0x02 else 0x00
        val varHeader = encodeMqttString("MQTT") + byteArrayOf(0x04, flags, 0x00, 0x3C) // v3.1.1, KeepAlive 60s
        val payload = encodeMqttString(clientId)
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(0x10) + rem + varHeader + payload).toByteString()
    }

    private fun buildMqttSubscribePacket(packetId: Int, topic: String, qos: Int = 1): ByteString {
        val varHeader = byteArrayOf(((packetId shr 8) and 0xFF).toByte(), (packetId and 0xFF).toByte())
        val payload = encodeMqttString(topic) + byteArrayOf(qos.toByte())
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(0x82.toByte()) + rem + varHeader + payload).toByteString()
    }

    private fun buildMqttPublishPacket(topic: String, payload: ByteArray, qos: Int = 1, packetId: Int = 1): ByteString {
        val topicBytes = encodeMqttString(topic)
        val headerByte: Byte = if (qos == 1) 0x32 else 0x30 // QoS 1 or QoS 0, Retain = 0
        val varHeader = if (qos == 1) {
            topicBytes + byteArrayOf(((packetId shr 8) and 0xFF).toByte(), (packetId and 0xFF).toByte())
        } else {
            topicBytes
        }
        val rem = encodeRemainingLength(varHeader.size + payload.size)
        return (byteArrayOf(headerByte) + rem + varHeader + payload).toByteString()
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
