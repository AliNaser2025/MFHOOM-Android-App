package com.mfhoom.app

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

data class DiscoveredDevice(
    val id: String,
    val name: String,
    val type: String, // "ANDROID" or "PC"
    val ip: String,
    val port: Int = 8765,
    var lastSeen: Long = System.currentTimeMillis()
)

object LanDiscoveryManager {

    private const val TAG = "LanDiscovery"
    const val DISCOVERY_PORT = 45454
    const val HTTP_SERVER_PORT = 8765
    private const val BROADCAST_INTERVAL_MS = 3000L
    private const val DEVICE_TIMEOUT_MS = 10000L

    private var myDeviceId: String = ""
    private var myDeviceName: String = ""
    private var isRunning = false

    private var broadcastThread: Thread? = null
    private var listenThread: Thread? = null
    private var receiveSocket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val devicesMap = ConcurrentHashMap<String, DiscoveredDevice>()
    private var onDevicesChangedListener: ((List<DiscoveredDevice>) -> Unit)? = null

    fun getMyDeviceId(): String = myDeviceId
    fun getMyDeviceName(): String = myDeviceName

    @Synchronized
    fun start(context: Context, onDevicesChanged: (List<DiscoveredDevice>) -> Unit) {
        onDevicesChangedListener = onDevicesChanged
        if (isRunning) {
            onDevicesChangedListener?.invoke(getDiscoveredDevices())
            return
        }
        isRunning = true

        myDeviceId = IdentityManager.getDeviceId(context)
        myDeviceName = IdentityManager.getDeviceName(context)

        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("MFHOOM_UDP_DISCOVERY")?.apply {
                setReferenceCounted(true)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock failed: ${e.message}")
        }

        startListening()
        startBroadcasting()
    }

    @Synchronized
    fun stop() {
        isRunning = false
        onDevicesChangedListener = null

        try {
            receiveSocket?.close()
        } catch (_: Exception) {}
        receiveSocket = null

        broadcastThread?.interrupt()
        listenThread?.interrupt()
        broadcastThread = null
        listenThread = null

        try {
            multicastLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {}
        multicastLock = null

        devicesMap.clear()
    }

    fun getDiscoveredDevices(): List<DiscoveredDevice> {
        val now = System.currentTimeMillis()
        return devicesMap.values
            .filter { (now - it.lastSeen) <= DEVICE_TIMEOUT_MS }
            .sortedBy { it.name }
    }

    private fun startListening() {
        listenThread = Thread {
            try {
                val socket = DatagramSocket(DISCOVERY_PORT).apply {
                    broadcast = true
                    reuseAddress = true
                }
                receiveSocket = socket
                val buffer = ByteArray(2048)

                while (isRunning && !socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (e: Exception) {
                        if (!isRunning) break
                        continue
                    }

                    val senderIp = packet.address.hostAddress ?: continue
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()

                    try {
                        val json = JSONObject(text)
                        val devId = json.optString("device_id", "")
                        if (devId.isEmpty() || devId == myDeviceId) continue

                        val devName = json.optString("device_name", "جهاز غير معروف")
                        val devType = json.optString("device_type", "ANDROID")
                        val devPort = json.optInt("http_port", HTTP_SERVER_PORT)

                        val device = DiscoveredDevice(
                            id = devId,
                            name = devName,
                            type = devType,
                            ip = senderIp,
                            port = devPort,
                            lastSeen = System.currentTimeMillis()
                        )

                        devicesMap[devId] = device
                        pruneAndNotify()
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.w(TAG, "UDP Listen error: ${e.message}")
            }
        }.apply {
            name = "LanDiscoveryListener"
            isDaemon = true
            start()
        }
    }

    private fun startBroadcasting() {
        broadcastThread = Thread {
            var sendSocket: DatagramSocket? = null
            try {
                sendSocket = DatagramSocket()
                sendSocket.broadcast = true

                while (isRunning) {
                    try {
                        val json = JSONObject().apply {
                            put("device_id", myDeviceId)
                            put("device_name", myDeviceName)
                            put("device_type", "ANDROID")
                            put("http_port", HTTP_SERVER_PORT)
                        }

                        val bytes = json.toString().toByteArray(Charsets.UTF_8)

                        try {
                            val generalBroadcast = InetAddress.getByName("255.255.255.255")
                            sendSocket.send(DatagramPacket(bytes, bytes.size, generalBroadcast, DISCOVERY_PORT))
                        } catch (_: Exception) {}

                        for (bcast in getInterfaceBroadcastAddresses()) {
                            try {
                                sendSocket.send(DatagramPacket(bytes, bytes.size, bcast, DISCOVERY_PORT))
                            } catch (_: Exception) {}
                        }

                        pruneAndNotify()
                    } catch (e: Exception) {
                        Log.w(TAG, "Broadcast send error: ${e.message}")
                    }

                    try {
                        Thread.sleep(BROADCAST_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Broadcast loop error: ${e.message}")
            } finally {
                try { sendSocket?.close() } catch (_: Exception) {}
            }
        }.apply {
            name = "LanDiscoveryBroadcaster"
            isDaemon = true
            start()
        }
    }

    private fun pruneAndNotify() {
        val now = System.currentTimeMillis()
        val iterator = devicesMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.lastSeen > DEVICE_TIMEOUT_MS) {
                iterator.remove()
            }
        }
        onDevicesChangedListener?.invoke(getDiscoveredDevices())
    }

    private fun getInterfaceBroadcastAddresses(): List<InetAddress> {
        val addresses = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return addresses
            for (iface in Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.interfaceAddresses) {
                    val bcast = addr.broadcast
                    if (bcast != null && !bcast.isLoopbackAddress) {
                        addresses.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {}
        return addresses
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            for (iface in Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (!addr.isLoopbackAddress && !addr.isLinkLocalAddress && addr.hostAddress?.indexOf(':') == -1) {
                        return addr.hostAddress ?: "127.0.0.1"
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }
}
