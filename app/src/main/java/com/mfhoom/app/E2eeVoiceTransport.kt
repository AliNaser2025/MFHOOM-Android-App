package com.mfhoom.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-Path CGNAT-Proof Voice Transport:
 * - Dedicated TLS-443 Binary MQTT-over-WebSocket stream (broker.emqx.io -> fallback test.mosquitto.org)
 * - Simultaneous Direct LAN UDP Fast-Path (Port 8766)
 *
 * Binary Packet Layout (BigEndian, 19-byte header + N-byte AES-256-GCM payload = 359 bytes total):
 *   [2B Magic 0x4D 0x46 ("MF")]
 *   [1B Type: 0x01 Audio, 0x02 Keepalive]
 *   [4B senderDeviceHash]
 *   [4B sequenceNumber]
 *   [8B timestampMs]
 *   [NB encryptedPayload]
 */
class E2eeVoiceTransport {

    companion object {
        private const val TAG = "E2eeVoiceTransport"
        const val LAN_UDP_PORT = 8766
        const val PACKET_TYPE_AUDIO: Byte = 0x01
        const val PACKET_TYPE_KEEPALIVE: Byte = 0x02
        private const val MAGIC_M: Byte = 0x4D
        private const val MAGIC_F: Byte = 0x46
        private const val HEADER_BYTES = 19

        private val VOICE_BROKERS = listOf(
            "wss://broker.emqx.io:8084/mqtt",
            "wss://test.mosquitto.org:8081/mqtt"
        )
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val isRunning = AtomicBoolean(false)
    private var brokerIdx = 0

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var wsReady = false
    @Volatile private var udpSocket: DatagramSocket? = null
    private var udpListenJob: Job? = null
    private var pingJob: Job? = null

    private var roomId = ""
    private var localHash = 0
    @Volatile var peerLanIp: String = ""
    @Volatile var loopbackMode: Boolean = false

    val txBytes = AtomicLong(0L)
    val rxBytes = AtomicLong(0L)
    val remotePacketCount = AtomicLong(0L)
    val lastLatencyMs = AtomicLong(0L)
    val usedLanRx = AtomicBoolean(false)
    val usedTlsRx = AtomicBoolean(false)

    private val packetIdSeq = AtomicInteger(1)
    private var onFrameCallback: ((type: Byte, senderHash: Int, seq: Int, ts: Long, payload: ByteArray, viaLan: Boolean) -> Unit)? = null

    fun start(
        context: Context,
        roomId: String,
        peerIp: String,
        onPacketReceived: (type: Byte, senderHash: Int, seq: Int, ts: Long, payload: ByteArray, viaLan: Boolean) -> Unit
    ) {
        stop()
        this.roomId = roomId
        this.peerLanIp = peerIp
        this.localHash = IdentityManager.getDeviceId(context).hashCode()
        this.onFrameCallback = onPacketReceived

        txBytes.set(0L)
        rxBytes.set(0L)
        remotePacketCount.set(0L)
        lastLatencyMs.set(0L)
        usedLanRx.set(false)
        usedTlsRx.set(false)
        isRunning.set(true)

        startUdpListener()
        connectVoiceWebSocket(context)
    }

    fun stop() {
        isRunning.set(false)
        wsReady = false
        try { webSocket?.close(1000, "call ended") } catch (_: Exception) {}
        webSocket = null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        udpListenJob?.cancel()
        pingJob?.cancel()
        onFrameCallback = null
    }

    fun sendPacket(type: Byte, seq: Int, encryptedPayload: ByteArray) {
        val ts = System.currentTimeMillis()
        val packet = encodeBinaryPacket(type, localHash, seq, ts, encryptedPayload)
        txBytes.addAndGet(packet.size.toLong())

        if (loopbackMode) {
            handleBinaryPacket(packet, viaLan = false)
            return
        }

        // 1. Direct LAN UDP Fast-Path (if peer IP known)
        val ip = peerLanIp
        if (ip.isNotBlank()) {
            scope.launch {
                try {
                    val sock = udpSocket ?: DatagramSocket().also { udpSocket = it }
                    val addr = InetAddress.getByName(ip)
                    sock.send(DatagramPacket(packet, packet.size, addr, LAN_UDP_PORT))
                } catch (_: Exception) {}
            }
        }

        // 2. TLS-443 Binary MQTT WebSocket (Works everywhere on 4G/5G/VPN)
        val ws = webSocket
        if (ws != null && wsReady) {
            val topic = "mfhoom/v5/voice/$roomId/stream"
            ws.send(buildMqttPublishQoS0(topic, packet))
        }
    }

    fun getPathLabel(): String {
        if (loopbackMode) return "Loopback Self-Test"
        val lan = usedLanRx.get()
        val tls = usedTlsRx.get() || wsReady
        return when {
            lan && tls -> "LAN + 4G-TLS"
            lan -> "LAN Direct"
            tls -> "4G/5G TLS-443"
            else -> "Connecting..."
        }
    }

    private fun startUdpListener() {
        udpListenJob = scope.launch {
            try {
                val sock = DatagramSocket(LAN_UDP_PORT).apply { reuseAddress = true }
                udpSocket = sock
                val buf = ByteArray(1024)
                while (isActive && isRunning.get() && !sock.isClosed) {
                    val dp = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(dp)
                        val bytes = dp.data.copyOfRange(dp.offset, dp.offset + dp.length)
                        if (dp.address.hostAddress != null && peerLanIp.isBlank()) {
                            peerLanIp = dp.address.hostAddress ?: ""
                        }
                        handleBinaryPacket(bytes, viaLan = true)
                    } catch (_: Exception) {
                        if (!isRunning.get()) break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP voice socket bind failed: ${e.message}")
            }
        }
    }

    private fun connectVoiceWebSocket(ctx: Context) {
        if (!isRunning.get()) return
        val broker = VOICE_BROKERS[brokerIdx % VOICE_BROKERS.size]
        val req = Request.Builder()
            .url(broker)
            .addHeader("Sec-WebSocket-Protocol", "mqtt")
            .build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val cid = "mfh_v5_${IdentityManager.getDeviceId(ctx)}_${System.currentTimeMillis() % 9999}"
                ws.send(buildMqttConnect(cid))
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                parseMqttPacket(ws, bytes.toByteArray())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                wsReady = false
                if (isRunning.get()) {
                    brokerIdx++
                    scope.launch {
                        delay(1500L)
                        connectVoiceWebSocket(ctx)
                    }
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                wsReady = false
            }
        })
    }

    private fun parseMqttPacket(ws: WebSocket, data: ByteArray) {
        if (data.isEmpty()) return
        val pktType = (data[0].toInt() and 0xF0) shr 4
        if (pktType == 2) { // CONNACK
            wsReady = true
            val topic = "mfhoom/v5/voice/$roomId/stream"
            ws.send(buildMqttSubscribe(packetIdSeq.incrementAndGet(), topic))
            startMqttHeartbeat(ws)
        } else if (pktType == 3) { // PUBLISH
            var idx = 1
            while (idx < data.size) {
                val d = data[idx++].toInt() and 0xFF
                if ((d and 128) == 0) break
            }
            if (idx + 2 > data.size) return
            val topicLen = ((data[idx].toInt() and 0xFF) shl 8) or (data[idx + 1].toInt() and 0xFF)
            idx += 2 + topicLen
            val qos = (data[0].toInt() and 0x06) shr 1
            if (qos > 0) idx += 2
            if (idx >= data.size) return
            val payload = data.copyOfRange(idx, data.size)
            handleBinaryPacket(payload, viaLan = false)
        }
    }

    private fun handleBinaryPacket(packet: ByteArray, viaLan: Boolean) {
        if (packet.size <= HEADER_BYTES) return
        val bb = ByteBuffer.wrap(packet)
        val m0 = bb.get()
        val m1 = bb.get()
        if (m0 != MAGIC_M || m1 != MAGIC_F) return

        val type = bb.get()
        val senderHash = bb.getInt()
        val seq = bb.getInt()
        val ts = bb.getLong()

        // Filter stale (>10s) and self-echo (unless Loopback test is active)
        val age = kotlin.math.abs(System.currentTimeMillis() - ts)
        if (age > 10_000L && !loopbackMode) return
        if (senderHash == localHash && !loopbackMode) return

        val encrypted = ByteArray(packet.size - HEADER_BYTES)
        bb.get(encrypted)

        rxBytes.addAndGet(packet.size.toLong())
        remotePacketCount.incrementAndGet()
        lastLatencyMs.set(age.coerceIn(1L, 999L))
        if (viaLan) usedLanRx.set(true) else usedTlsRx.set(true)

        onFrameCallback?.invoke(type, senderHash, seq, ts, encrypted, viaLan)
    }

    private fun encodeBinaryPacket(type: Byte, senderHash: Int, seq: Int, ts: Long, payload: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(HEADER_BYTES + payload.size)
        bb.put(MAGIC_M)
        bb.put(MAGIC_F)
        bb.put(type)
        bb.putInt(senderHash)
        bb.putInt(seq)
        bb.putLong(ts)
        bb.put(payload)
        return bb.array()
    }

    private fun startMqttHeartbeat(ws: WebSocket) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && isRunning.get() && wsReady) {
                delay(20_000L)
                try {
                    ws.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString())
                } catch (_: Exception) {}
            }
        }
    }

    private fun encodeMqttStr(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        return byteArrayOf(((b.size shr 8) and 0xFF).toByte(), (b.size and 0xFF).toByte()) + b
    }

    private fun encodeRemLen(len: Int): ByteArray {
        var x = len
        val out = ByteArrayOutputStream()
        do {
            var d = x % 128
            x /= 128
            if (x > 0) d = d or 0x80
            out.write(d)
        } while (x > 0)
        return out.toByteArray()
    }

    private fun buildMqttConnect(clientId: String): ByteString {
        val vh = encodeMqttStr("MQTT") + byteArrayOf(0x04, 0x02, 0x00, 0x28)
        val pl = encodeMqttStr(clientId)
        return (byteArrayOf(0x10) + encodeRemLen(vh.size + pl.size) + vh + pl).toByteString()
    }

    private fun buildMqttSubscribe(pktId: Int, topic: String): ByteString {
        val vh = byteArrayOf(((pktId shr 8) and 0xFF).toByte(), (pktId and 0xFF).toByte())
        val pl = encodeMqttStr(topic) + byteArrayOf(0x00)
        return (byteArrayOf(0x82.toByte()) + encodeRemLen(vh.size + pl.size) + vh + pl).toByteString()
    }

    private fun buildMqttPublishQoS0(topic: String, payload: ByteArray): ByteString {
        val vh = encodeMqttStr(topic)
        return (byteArrayOf(0x30) + encodeRemLen(vh.size + payload.size) + vh + payload).toByteString()
    }
}
