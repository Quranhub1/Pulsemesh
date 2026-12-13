package com.wavelink.app.mesh

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.BluetoothLeScanner
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.media.ChunkedFileTransfer
import com.wavelink.protocol.MeshHeader
import com.wavelink.protocol.MeshProtocol
import com.wavelink.relay.RelayCacheStore
import com.wavelink.security.CryptoEngine
import com.wavelink.security.KeyStoreManager
import com.wavelink.transport.WifiTransportManager
import com.wavelink.voice.UdpVoiceEngine
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The central Pulsemesh node.
 *
 * Wires together all subsystem modules into a single offline-first mesh peer:
 *
 * - [BlePeerScanner] — BLE advertisement discovery
 * - [WifiTransportManager] — Wi-Fi Direct + TCP/UDP transport
 * - [UdpVoiceEngine] — live voice calls
 * - [ChunkedFileTransfer] — resumable encrypted file transfer
 * - [RelayCacheStore] — encrypted store-and-forward relay cache
 * - [CryptoEngine] — AES-256-GCM encryption
 *
 * All cross-module wiring lives here. The UI layer only talks to [PulsemeshNode].
 */
class PulsemeshNode(
    private val context: Context,
    private val listener: NodeListener
) {

    private val crypto = CryptoEngine.withRandomKey()
    private val keyStore = KeyStoreManager.getInstance(context)

    private val cacheDir = File(context.cacheDir, "relay")
    private val relayCache = RelayCacheStore(cacheDir, crypto = crypto)

    private val mediaDir = File(context.cacheDir, "media")
    private val fileTransfer = ChunkedFileTransfer(crypto = crypto)

    private val wifiTransport = WifiTransportManager(context)
    private val bleScanner: BlePeerScanner = buildBleScanner()
    private val voiceEngine = UdpVoiceEngine(senderShortId = LOCAL_SHORT_ID)

    private val peers = ConcurrentHashMap<Int, DiscoveredPeer>()
    private var isRunning = false

    /** Short ID assigned to this device. In production this comes from stable device identity. */
    private companion object {
        const val LOCAL_SHORT_ID: Int = 0xCAFE and 0x7FFF
    }

    private fun buildBleScanner(): BlePeerScanner {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val scanner = adapter?.bluetoothLeScanner
        return BlePeerScanner(
            scanner = scanner
                ?: throw IllegalStateException("Bluetooth LE scanner is not available on this device"),
            onPeerDetected = ::onPeerDiscovered,
            onScanError = { listener.onError("BLE scan error: $it") }
        )
    }

    /**
     * Starts the node: BLE discovery, TCP server, and file-transfer receiver.
     * Call once from Application.onCreate or Activity.onStart.
     */
    fun start() {
        if (isRunning) return
        isRunning = true

        // Start listening for incoming TCP control/media connections.
        wifiTransport.startTcpServer(
            port = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
            onMessage = { ip, payload ->
                onControlMessage(ip, payload)
            },
            onServerError = { listener.onError("TCP server error: ${it.message}") },
            onClientError = { listener.onError("TCP client error: ${it.message}") }
        )

        // Start file-transfer receiver on the media port.
        fileTransfer.startReceiver(
            port = MeshProtocol.DEFAULT_MEDIA_TCP_PORT,
            outputDir = mediaDir,
            onFileComplete = { file ->
                listener.onFileReceived(file)
            },
            onError = { listener.onError("File transfer error: ${it.message}") }
        )

        // Start BLE discovery.
        bleScanner.start(lowPowerMode = false)

        listener.onNodeStarted()
    }

    /** Stops the node and releases all resources. */
    fun stop() {
        if (!isRunning) return
        isRunning = false

        voiceEngine.stopCall()
        fileTransfer.close()
        wifiTransport.close()
        bleScanner.stop()
        peers.clear()

        listener.onNodeStopped()
    }

    /** Returns the currently discovered peers. */
    fun getPeers(): List<DiscoveredPeer> = peers.values.toList()

    /** Returns the relay cache size in megabytes. */
    fun getRelayCacheMb(): Double = relayCache.currentSizeBytes() / (1024.0 * 1024.0)

    /**
     * Initiates a voice call to a discovered peer.
     * The peer must be running Pulsemesh and listening on the default voice UDP port.
     */
    fun startCall(peer: DiscoveredPeer) {
        if ((peer.capabilities and MeshProtocol.CAP_VOICE_CALL) == 0) {
            listener.onError("Peer ${peer.peerShortId} does not support voice calls")
            return
        }
        // The peer's IP is not known from BLE alone; in production this is resolved
        // through Wi-Fi P2P group-owner negotiation. For now we attempt the peer's
        // device address as the host (works over LAN when IP == MAC-based link-local).
        val peerHost = peer.deviceAddress
        voiceEngine.startCall(
            peerHost = peerHost,
            peerShortId = peer.peerShortId,
            udpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
            maxHops = MeshProtocol.MAX_LIVE_VOICE_HOPS,
            onLocalHopExceeded = { listener.onError("Voice hop limit exceeded") },
            onError = { listener.onError("Voice call error: ${it.message}") }
        )
        listener.onVoiceCallStarted(peer)
    }

    /** Stops an active voice call. */
    fun stopCall() {
        voiceEngine.stopCall()
        listener.onVoiceCallStopped()
    }

    /**
     * Sends a file to a peer over the encrypted media channel.
     */
    fun sendFile(peer: DiscoveredPeer, file: File) {
        if ((peer.capabilities and MeshProtocol.CAP_MEDIA_SHARE) == 0) {
            listener.onError("Peer ${peer.peerShortId} does not support media sharing")
            return
        }
        fileTransfer.sendFile(
            host = peer.deviceAddress,
            port = MeshProtocol.DEFAULT_MEDIA_TCP_PORT,
            file = file,
            onProgress = { sent, total ->
                listener.onFileProgress(peer.peerShortId, sent, total)
            }
        )
        listener.onFileSent(peer, file)
    }

    /**
     * Stores a payload in the encrypted relay cache for store-and-forward delivery.
     */
    fun relayPayload(id: String, targetShortId: Int, payload: ByteArray): Boolean {
        return relayCache.put(id, targetShortId, payload)
    }

    /** Retrieves pending relay payloads addressed to this node. */
    fun pullRelayPayloads(): List<ByteArray> {
        return relayCache.getForTarget(LOCAL_SHORT_ID)
    }

    private fun onPeerDiscovered(peer: DiscoveredPeer) {
        peers[peer.peerShortId] = peer
        listener.onPeerDiscovered(peer)
    }

    private fun onControlMessage(ip: String, payload: ByteArray) {
        // Parse the 16-byte MeshHeader and route accordingly.
        if (payload.size < MeshHeader.HEADER_SIZE) return
        val header = MeshHeader.fromBytes(payload.copyOfRange(0, MeshHeader.HEADER_SIZE))
        val body = payload.copyOfRange(MeshHeader.HEADER_SIZE, payload.size)

        when (header.type) {
            MeshProtocol.TYPE_PING -> {
                // Respond with PONG.
                val pong = MeshHeader(
                    type = MeshProtocol.TYPE_PONG,
                    hopCount = (header.hopCount + 1).toByte(),
                    maxHops = header.maxHops,
                    flags = header.flags,
                    senderShortId = LOCAL_SHORT_ID,
                    targetShortId = header.senderShortId,
                    payloadLength = 0
                ).toBytes()
                try {
                    wifiTransport.sendTcpPayload(
                        host = ip,
                        port = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
                        payload = pong
                    )
                } catch (_: Exception) {
                    // Swallow: peer may have gone away.
                }
            }
            MeshProtocol.TYPE_RELAY_ENVELOPE -> {
                // Store-and-forward: cache the envelope for the target.
                relayCache.put(
                    id = "${header.senderShortId}-${System.currentTimeMillis()}",
                    targetShortId = header.targetShortId,
                    payload = body
                )
                listener.onRelayEnvelopeReceived(header.senderShortId, body.size)
            }
            else -> {
                // Unknown or unhandled packet type; ignore.
            }
        }
    }

    /**
     * Listener interface for UI callbacks. All methods are invoked on the main thread.
     */
    interface NodeListener {
        fun onNodeStarted()
        fun onNodeStopped()
        fun onPeerDiscovered(peer: DiscoveredPeer)
        fun onError(message: String)
        fun onVoiceCallStarted(peer: DiscoveredPeer)
        fun onVoiceCallStopped()
        fun onFileReceived(file: File)
        fun onFileSent(peer: DiscoveredPeer, file: File)
        fun onFileProgress(peerShortId: Int, sent: Long, total: Long)
        fun onRelayEnvelopeReceived(fromShortId: Int, size: Int)
    }
}
