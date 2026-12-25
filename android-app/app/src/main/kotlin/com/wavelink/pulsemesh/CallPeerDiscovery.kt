package com.wavelink.pulsemesh

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredCallPeer(
    val host: String,
    val signalPort: Int,
    val fingerprint: String,
    val label: String = "Pulsemesh " + fingerprint.take(8),
    val pairingPort: Int = PairingRequestServer.PORT,
    val lastSeenMs: Long = System.currentTimeMillis(),
    val supportedCodecIds: Set<Int> = setOf(1)
)

class CallPeerDiscovery(
    private val signalPort: Int,
    private val onPeer: (DiscoveredCallPeer) -> Unit,
    private val onError: (String) -> Unit = {}
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var worker: Thread? = null

    fun start(localFingerprint: String, deviceName: String = "Pulsemesh device", pairingPort: Int = PairingRequestServer.PORT) {
        require(localFingerprint.matches(Regex("(?i)[0-9a-f]{64}"))) { "Invalid local identity fingerprint" }
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            try {
                val udp = DatagramSocket(null).apply {
                    reuseAddress = true; broadcast = true; soTimeout = 700
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                socket = udp
                val encodedName = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(deviceName.trim().take(48).toByteArray(StandardCharsets.UTF_8))
                val legacyPayload = "$MAGIC_V1|$signalPort|$localFingerprint|$pairingPort|$encodedName".toByteArray(StandardCharsets.US_ASCII)
                val capablePayload = "$MAGIC_V2|$signalPort|$localFingerprint|$pairingPort|$encodedName|1,2".toByteArray(StandardCharsets.US_ASCII)
                val buffer = ByteArray(512)
                while (running.get()) {
                    // Keep the V1 beacon for old installations; V2 advertises codec capabilities.
                    broadcast(udp, legacyPayload)
                    broadcast(udp, capablePayload)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        udp.receive(packet)
                        val fields = String(packet.data, packet.offset, packet.length, StandardCharsets.US_ASCII).split('|')
                        val host = (packet.address as? Inet4Address)?.hostAddress
                        val legacyBeacon = (fields.size == 3 || fields.size == 5) && fields[0] == MAGIC_V1
                        val capableBeacon = fields.size == 6 && fields[0] == MAGIC_V2
                        if ((legacyBeacon || capableBeacon) && host != null) {
                            val port = fields[1].toIntOrNull()
                            val fingerprint = fields[2].lowercase()
                            val peerPairingPort = if (fields.size >= 5) fields[3].toIntOrNull() else PairingRequestServer.PORT
                            val peerName = if (fields.size >= 5) runCatching {
                                String(java.util.Base64.getUrlDecoder().decode(fields[4]), StandardCharsets.UTF_8)
                                    .replace(Regex("[\\r\\n\\u0000-\\u001f]"), " ").take(48)
                                    .ifBlank { "Pulsemesh device" }
                            }.getOrDefault("Pulsemesh " + fingerprint.take(8))
                            else "Pulsemesh " + fingerprint.take(8)
                            val codecs = if (capableBeacon) {
                                fields[5].split(',').mapNotNull { it.toIntOrNull() }
                                    .filter { it in setOf(1, 2) }.toSet().ifEmpty { setOf(1) }
                            } else setOf(1)
                            if (port != null && port in 1..65535 &&
                                peerPairingPort != null && peerPairingPort in 1..65535 &&
                                fingerprint.matches(Regex("[0-9a-f]{64}")) &&
                                fingerprint != localFingerprint.lowercase()) {
                                onPeer(DiscoveredCallPeer(host, port, fingerprint, peerName, peerPairingPort,
                                    supportedCodecIds = codecs))
                            }
                        }
                    } catch (_: SocketTimeoutException) { }
                    try { Thread.sleep(1_000L) } catch (_: InterruptedException) { break }
                }
            } catch (error: Exception) {
                if (running.get()) onError(error.message ?: "Voice peer discovery failed")
            } finally { socket?.close(); socket = null; running.set(false) }
        }, "pulsemesh-call-peer-discovery").apply { isDaemon = true; start() }
    }

    private fun broadcast(udp: DatagramSocket, payload: ByteArray) {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return
        while (interfaces.hasMoreElements()) {
            val network = interfaces.nextElement()
            if (runCatching { !network.isUp || network.isLoopback || network.isVirtual }.getOrDefault(true)) continue
            for (address in network.interfaceAddresses) {
                val broadcast = address.broadcast as? Inet4Address ?: continue
                runCatching { udp.send(DatagramPacket(payload, payload.size, broadcast, DISCOVERY_PORT)) }
            }
        }
    }
    override fun close() { running.set(false); socket?.close(); worker?.interrupt(); worker = null }
    companion object {
        private const val DISCOVERY_PORT = 8990
        private const val MAGIC_V1 = "PULSEMESH_CALL_V1"
        private const val MAGIC_V2 = "PULSEMESH_CALL_V2"
    }
}
