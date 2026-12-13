package com.wavelink.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.wavelink.protocol.MeshProtocol
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener
import javax.jmdns.ServiceInfo

/**
 * mDNS/DNS-SD based LAN peer discovery.
 *
 * Advertises "_pulsemesh._tcp.local." and listens for other Pulsemesh peers on the local network.
 * Complements BLE discovery which works at shorter range.
 */
class MdnsPeerScanner(
    private val context: Context,
    private val onPeerDetected: (DiscoveredPeer) -> Unit,
    private val onScanError: (String) -> Unit = {}
) : ServiceListener {

    private val wifiManager = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val discoveredPeers = ConcurrentHashMap<Int, DiscoveredPeer>()
    private var jmdns: JmDNS? = null
    private var isScanning = false

    private val serviceType = "_pulsemesh._tcp.local."
    private val serviceName = "Pulsemesh-${MeshProtocol.DEFAULT_CONTROL_TCP_PORT}"

    fun start() {
        if (isScanning) return
        try {
            jmdns = JmDNS.create(InetAddress.getLocalHost())
            val info = ServiceInfo.create(serviceType, serviceName, MeshProtocol.DEFAULT_CONTROL_TCP_PORT, "Pulsemesh peer")
            jmdns?.registerService(info)
            jmdns?.addServiceListener(serviceType, this)
            isScanning = true
        } catch (e: Exception) {
            onScanError("mDNS start failed: ${e.message}")
        }
    }

    fun stop() {
        isScanning = false
        try {
            jmdns?.unregisterAllServices()
            jmdns?.close()
        } catch (_: Exception) {
            // Ignore close errors
        }
        jmdns = null
    }

    override fun serviceAdded(event: ServiceEvent) {
        val info = event.info
        if (info.name.contains("pulsemesh", ignoreCase = true)) {
            try {
                val host = info.hostAddress
                val port = info.port
                val shortId = parseShortId(info)
                val peer = DiscoveredPeer(
                    peerShortId = shortId,
                    deviceAddress = host,
                    rssi = 0,
                    capabilities = MeshProtocol.CAP_VOICE_CALL or MeshProtocol.CAP_MEDIA_SHARE,
                    batteryPercent = 100,
                    lastSeenEpochMs = System.currentTimeMillis()
                )
                discoveredPeers[shortId] = peer
                onPeerDetected(peer)
            } catch (e: Exception) {
                onScanError("mDNS peer parse failed: ${e.message}")
            }
        }
    }

    override fun serviceRemoved(event: ServiceEvent) {
        // Peer left the network
    }

    override fun serviceResolved(event: ServiceEvent) {
        // Optional: update TXT record info
    }

    private fun parseShortId(info: ServiceInfo): Int {
        // Derive a short ID from the service name/IP; mDNS text records vary by implementation
        return info.hostAddress.hashCode() and 0x7FFFFFFF
    }

    /**
     * Returns all peers discovered via mDNS.
     */
    fun getPeers(): List<DiscoveredPeer> = discoveredPeers.values.toList()

    /**
     * The local Wi-Fi IP address for TCP transport connections.
     */
    fun getLocalAddress(): String? {
        return try {
            val wifiInfo = wifiManager.connectionInfo
            val ipInt = wifiInfo.ipAddress
            InetAddress.getByAddress(intToBytes(ipInt)).hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private fun intToBytes(int: Int): ByteArray = byteArrayOf(
        (int and 0xFF).toByte(),
        (int shr 8 and 0xFF).toByte(),
        (int shr 16 and 0xFF).toByte(),
        (int shr 24 and 0xFF).toByte()
    )
}
