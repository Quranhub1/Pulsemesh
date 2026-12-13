package com.wavelink.app.mesh

import android.bluetooth.le.BluetoothLeScanner
import android.content.Context
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.discovery.MdnsPeerScanner
import com.wavelink.media.ChunkedFileTransfer
import com.wavelink.protocol.MeshHeader
import com.wavelink.protocol.MeshProtocol
import com.wavelink.protocol.NoiseHandshakeMsg
import com.wavelink.protocol.NoiseSession
import com.wavelink.relay.RelayCacheStore
import com.wavelink.relay.db.PeerDirectoryEntity
import com.wavelink.relay.db.PulsemeshDatabase
import com.wavelink.relay.db.TransferHistoryEntity
import com.wavelink.security.SessionCryptoEngine
import com.wavelink.transport.WifiTransportManager
import com.wavelink.voice.UdpVoiceEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The central Pulsemesh node — coroutine + Flow based rewrite.
 */
class PulsemeshNode(
    private val context: Context,
    private val database: PulsemeshDatabase
) : AutoCloseable {

    private val crypto = SessionCryptoEngine(generateRandomKey())

    private val cacheDir = File(context.cacheDir, "relay")
    private val relayCache = RelayCacheStore(cacheDir, crypto = crypto)

    private val mediaDir = File(context.cacheDir, "media")
    private val fileTransfer = ChunkedFileTransfer(crypto = crypto)

    private val wifiTransport = WifiTransportManager(context)
    private val bleScanner: BlePeerScanner
    private val mdnsScanner: MdnsPeerScanner
    private val voiceEngine = UdpVoiceEngine(senderShortId = LOCAL_SHORT_ID)

    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers

    private val _relayCacheMb = MutableStateFlow(0.0)
    val relayCacheMb: StateFlow<Double> = _relayCacheMb

    private val _connectionStatus = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Stopped)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus

    private val peersMap = ConcurrentHashMap<Int, DiscoveredPeer>()
    private var isRunning = false
    private var tcpServerJob: Job? = null

    companion object {
        const val LOCAL_SHORT_ID: Int = 0x1234 and 0x7FFF
    }

    init {
        val bluetoothLeScanner = try {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            adapter?.bluetoothLeScanner
        } catch (_: Exception) {
            null
        }
        bleScanner = BlePeerScanner(
            scanner = bluetoothLeScanner
                ?: throw IllegalStateException("Bluetooth LE scanner unavailable"),
            onPeerDetected = ::onPeerDiscovered,
            onScanError = { errorMsg ->
                _connectionStatus.update { ConnectionStatus.Error(errorMsg.toString()) }
            }
        )
        mdnsScanner = MdnsPeerScanner(
            context = context,
            onPeerDetected = ::onPeerDiscovered,
            onScanError = { errorMsg ->
                _connectionStatus.update { ConnectionStatus.Error(errorMsg.toString()) }
            }
        )
    }

    suspend fun start() {
        if (isRunning) return
        isRunning = true
        _connectionStatus.value = ConnectionStatus.Starting

        withContext(Dispatchers.Default) {
            tcpServerJob = launch {
                wifiTransport.startTcpServer(
                    port = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
                    onMessage = { ip, payload ->
                        CoroutineScope(Dispatchers.Default).launch {
                            onControlMessageSuspend(ip, payload)
                        }
                    },
                    onServerError = { e ->
                        _connectionStatus.update { current ->
                            ConnectionStatus.Error(e.message ?: "TCP server error")
                        }
                    },
                    onClientError = { e ->
                        _connectionStatus.update { current ->
                            ConnectionStatus.Error(e.message ?: "TCP client error")
                        }
                    }
                )
            }

            launch {
                fileTransfer.startReceiver(
                    port = MeshProtocol.DEFAULT_MEDIA_TCP_PORT,
                    outputDir = mediaDir,
                    onFileComplete = { file ->
                        val cacheMb = relayCache.currentSizeBytes() / (1024.0 * 1024.0)
                        _relayCacheMb.value = cacheMb
                        CoroutineScope(Dispatchers.Default).launch {
                            database.transferHistoryDao().insert(
                                TransferHistoryEntity(
                                    peerShortId = -1,
                                    fileName = file.name,
                                    fileSize = file.length(),
                                    direction = "RECEIVE",
                                    status = "COMPLETED",
                                    timestampMs = System.currentTimeMillis()
                                )
                            )
                        }
                    },
                    onError = { e ->
                        _connectionStatus.update { current ->
                            ConnectionStatus.Error(e.message ?: "File transfer error")
                        }
                    }
                )
            }
        }

        bleScanner.start(lowPowerMode = false)
        mdnsScanner.start()

        _connectionStatus.value = ConnectionStatus.Running
    }

    suspend fun stop() {
        if (!isRunning) return
        isRunning = false

        voiceEngine.stopCall()
        tcpServerJob?.cancel()
        fileTransfer.close()
        wifiTransport.close()
        bleScanner.stop()
        mdnsScanner.stop()
        peersMap.clear()
        _peers.value = emptyList()
        _connectionStatus.value = ConnectionStatus.Stopped
    }

    suspend fun startCall(peer: DiscoveredPeer) {
        if ((peer.capabilities and MeshProtocol.CAP_VOICE_CALL) == 0) {
            _connectionStatus.update { current ->
                ConnectionStatus.Error("Peer does not support voice calls")
            }
            return
        }

        val noiseSession = NoiseSession(initiator = true)
        val msg1 = noiseSession.createHandshake1()
        val header1 = MeshHeader(
            type = MeshProtocol.TYPE_NOISE_HANDSHAKE,
            hopCount = 0,
            maxHops = MeshProtocol.MAX_LIVE_VOICE_HOPS.toByte(),
            flags = 0,
            senderShortId = LOCAL_SHORT_ID,
            targetShortId = peer.peerShortId,
            payloadLength = msg1.toBytes().size.toInt()
        )
        val frame1 = header1.toBytes() + msg1.toBytes()
        try {
            wifiTransport.sendTcpPayload(peer.deviceAddress, MeshProtocol.DEFAULT_CONTROL_TCP_PORT, frame1)
        } catch (e: Exception) {
            _connectionStatus.update { current ->
                ConnectionStatus.Error("Handshake send failed: ${e.message ?: "unknown"}")
            }
            return
        }

        try {
            val sessionKey = noiseSession.getSessionKey()
            val voiceCrypto = SessionCryptoEngine(sessionKey)
            voiceEngine.startCall(
                peerHost = peer.deviceAddress,
                peerShortId = peer.peerShortId,
                udpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
                maxHops = MeshProtocol.MAX_LIVE_VOICE_HOPS,
                onLocalHopExceeded = {
                    _connectionStatus.update { current ->
                        ConnectionStatus.Error("Voice hop limit exceeded")
                    }
                },
                onError = { e ->
                    _connectionStatus.update { current ->
                        ConnectionStatus.Error("Voice error: ${e.message ?: "unknown"}")
                    }
                }
            )
            _connectionStatus.value = ConnectionStatus.VoiceActive(peer.peerShortId)
        } catch (e: Exception) {
            _connectionStatus.update { current ->
                ConnectionStatus.Error("Voice start failed: ${e.message ?: "unknown"}")
            }
        }
    }

    suspend fun stopCall() {
        voiceEngine.stopCall()
        _connectionStatus.value = ConnectionStatus.Running
    }

    suspend fun sendFile(peer: DiscoveredPeer, file: File) {
        if ((peer.capabilities and MeshProtocol.CAP_MEDIA_SHARE) == 0) {
            _connectionStatus.update { current ->
                ConnectionStatus.Error("Peer does not support media sharing")
            }
            return
        }
        try {
            fileTransfer.sendFile(
                host = peer.deviceAddress,
                port = MeshProtocol.DEFAULT_MEDIA_TCP_PORT,
                file = file
            )
            database.transferHistoryDao().insert(
                TransferHistoryEntity(
                    peerShortId = peer.peerShortId,
                    fileName = file.name,
                    fileSize = file.length(),
                    direction = "SEND",
                    status = "COMPLETED",
                    timestampMs = System.currentTimeMillis()
                )
            )
        } catch (e: Exception) {
            database.transferHistoryDao().insert(
                TransferHistoryEntity(
                    peerShortId = peer.peerShortId,
                    fileName = file.name,
                    fileSize = file.length(),
                    direction = "SEND",
                    status = "FAILED",
                    timestampMs = System.currentTimeMillis()
                )
            )
            _connectionStatus.update { current ->
                ConnectionStatus.Error("Send failed: ${e.message ?: "unknown"}")
            }
        }
    }

    suspend fun relayPayload(id: String, targetShortId: Int, payload: ByteArray): Boolean {
        val result = relayCache.put(id, targetShortId, payload)
        val cacheMb = relayCache.currentSizeBytes() / (1024.0 * 1024.0)
        _relayCacheMb.value = cacheMb
        return result
    }

    suspend fun pullRelayPayloads(): List<ByteArray> {
        val payloads = relayCache.getForTarget(LOCAL_SHORT_ID)
        val cacheMb = relayCache.currentSizeBytes() / (1024.0 * 1024.0)
        _relayCacheMb.value = cacheMb
        return payloads
    }

    fun sessionCrypto(): SessionCryptoEngine = crypto

    private fun onPeerDiscovered(peer: DiscoveredPeer) {
        peersMap[peer.peerShortId] = peer
        _peers.value = peersMap.values.toList()

        val role = when {
            peer.batteryPercent < 25 -> "LEAF"
            peer.batteryPercent >= 70 -> "RELAY"
            else -> "STD"
        }
        CoroutineScope(Dispatchers.Default).launch {
            database.peerDirectoryDao().upsert(
                PeerDirectoryEntity(
                    short_id = peer.peerShortId,
                    deviceAddress = peer.deviceAddress,
                    capabilities = peer.capabilities,
                    batteryPercent = peer.batteryPercent,
                    lastSeenEpochMs = peer.lastSeenEpochMs,
                    role = role
                )
            )
        }
    }

    private suspend fun onControlMessageSuspend(ip: String, payload: ByteArray) {
        if (payload.size < MeshHeader.HEADER_SIZE) return
        val header = MeshHeader.fromBytes(payload.copyOfRange(0, MeshHeader.HEADER_SIZE))
        val body = payload.copyOfRange(MeshHeader.HEADER_SIZE, payload.size)

        when (header.type) {
            MeshProtocol.TYPE_PING -> {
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
                    wifiTransport.sendTcpPayload(ip, MeshProtocol.DEFAULT_CONTROL_TCP_PORT, pong)
                } catch (_: Exception) {
                    // Peer may have gone away
                }
            }
            MeshProtocol.TYPE_RELAY_ENVELOPE -> {
                relayCache.put(
                    id = "${header.senderShortId}-${System.currentTimeMillis()}",
                    targetShortId = header.targetShortId,
                    payload = body
                )
                _relayCacheMb.update { current ->
                    relayCache.currentSizeBytes() / (1024.0 * 1024.0)
                }
            }
            MeshProtocol.TYPE_NOISE_HANDSHAKE -> {
                // Handled by caller
            }
            else -> { /* ignore */ }
        }
    }

    private fun generateRandomKey(): ByteArray {
        val key = ByteArray(32)
        java.security.SecureRandom().nextBytes(key)
        return key
    }

    override fun close() = runBlocking { stop() }
}

sealed class ConnectionStatus {
    object Stopped : ConnectionStatus()
    object Starting : ConnectionStatus()
    object Running : ConnectionStatus()
    data class VoiceActive(val peerShortId: Int) : ConnectionStatus()
    data class Error(val message: String) : ConnectionStatus()
}
