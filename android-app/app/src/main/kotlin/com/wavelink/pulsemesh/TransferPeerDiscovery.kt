package com.wavelink.pulsemesh

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discovers authenticated Pulsemesh transfer listeners on the current Wi-Fi Direct subnet.
 *
 * The beacon contains only a protocol version, TCP port and public-key fingerprint. It never
 * contains file names, credentials, or private key material. File sessions still require the
 * pinned ECDH handshake in SecureChunkedFileTransfer.
 */
class TransferPeerDiscovery(
    private val tcpPort: Int = TRANSFER_PORT,
    private val onPeer: (host: String, port: Int, fingerprint: String) -> Unit,
    private val onError: (String) -> Unit = {}
) : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var worker: Thread? = null

    fun start(fingerprint: String) {
        require(fingerprint.matches(Regex("(?i)[0-9a-f]{64}"))) { "Invalid device fingerprint" }
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            try {
                val udp = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = RECEIVE_TIMEOUT_MS
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                socket = udp
                val payload = "$MAGIC|$tcpPort|$fingerprint".toByteArray(StandardCharsets.US_ASCII)
                val buffer = ByteArray(512)
                while (running.get()) {
                    broadcast(udp, payload)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        udp.receive(packet)
                        val message = String(packet.data, packet.offset, packet.length, StandardCharsets.US_ASCII)
                        val fields = message.split('|')
                        if (fields.size == 3 && fields[0] == MAGIC) {
                            val port = fields[1].toIntOrNull()
                            val peerFingerprint = fields[2].lowercase()
                            val host = (packet.address as? Inet4Address)?.hostAddress
                            if (port != null && port in 1..65535 && host != null &&
                                peerFingerprint != fingerprint.lowercase() &&
                                peerFingerprint.matches(Regex("[0-9a-f]{64}"))) {
                                onPeer(host, port, peerFingerprint)
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // Timeout lets close() terminate the worker promptly.
                    }
                    try {
                        Thread.sleep(BEACON_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            } catch (error: Exception) {
                if (running.get()) onError(error.message ?: "Transfer peer discovery failed")
            } finally {
                socket?.close()
                socket = null
                running.set(false)
            }
        }, "pulsemesh-transfer-discovery").apply {
            isDaemon = true
            start()
        }
    }

    private fun broadcast(udp: DatagramSocket, payload: ByteArray) {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return
        while (interfaces.hasMoreElements()) {
            val network = interfaces.nextElement()
            if (runCatching { !network.isUp || network.isLoopback || network.isVirtual }.getOrDefault(true)) continue
            for (address in network.interfaceAddresses) {
                val broadcast = address.broadcast as? Inet4Address ?: continue
                runCatching {
                    udp.send(DatagramPacket(payload, payload.size, broadcast, DISCOVERY_PORT))
                }
            }
        }
    }

    override fun close() {
        running.set(false)
        socket?.close()
        worker?.interrupt()
        worker = null
    }

    companion object {
        const val TRANSFER_PORT = 8988
        private const val DISCOVERY_PORT = 8989
        private const val MAGIC = "PULSEMESH_XFER_V1"
        private const val RECEIVE_TIMEOUT_MS = 700
        private const val BEACON_INTERVAL_MS = 1_000L
    }
}
