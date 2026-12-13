package com.wavelink.transport

import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import com.wavelink.protocol.MeshProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi Direct control plus TCP/UDP transport primitives for Pulsemesh.
 *
 * Coroutine-based rewrite: blocking socket operations run on Dispatchers.Default,
 * results are returned as suspending functions or flows.
 */
class WifiTransportManager(context: Context) : AutoCloseable {

    private val appContext = context.applicationContext

    private val manager: WifiP2pManager? by lazy {
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }

    private val channel: WifiP2pManager.Channel? by lazy {
        manager?.initialize(appContext, Looper.getMainLooper(), null)
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var serverThread: Thread? = null

    @Volatile
    private var serverRunning = false

    private val clientExecutor = ThreadPoolExecutor(
        CLIENT_WORKERS,
        CLIENT_WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUED_CLIENTS),
        { runnable ->
            Thread(runnable, "pulsemesh-tcp-client").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )

    @Suppress("MissingPermission")
    suspend fun discoverPeers(): Unit = withContext(Dispatchers.Main) {
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            throw IOException("Wi-Fi P2P service unavailable")
        }
        mgr.discoverPeers(ch, actionListener())
    }

    @Suppress("MissingPermission")
    suspend fun connectToDevice(deviceAddress: String): Unit = withContext(Dispatchers.Main) {
        if (!MAC_ADDRESS_REGEX.matches(deviceAddress)) {
            throw IllegalArgumentException("Invalid MAC address: $deviceAddress")
        }
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            throw IOException("Wi-Fi P2P service unavailable")
        }
        val config = WifiP2pConfig().apply { this.deviceAddress = deviceAddress }
        mgr.connect(ch, config, actionListener())
    }

    /**
     * Starts a length-prefixed TCP server. The accept loop runs in a coroutine;
     * call [stopTcpServer] to close it. Each client message is delivered to
     * [onMessage] on Dispatchers.Default.
     */
    suspend fun startTcpServer(
        port: Int = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
        onMessage: (clientIp: String, payload: ByteArray) -> Unit,
        onServerError: (Exception) -> Unit = {},
        onClientError: (Exception) -> Unit = {}
    ) = withContext(Dispatchers.Default) {
        require(port in 1..65535) { "TCP port must be between 1 and 65535" }
        check(!serverRunning) { "TCP server is already running" }

        serverRunning = true
        val listeningSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        serverSocket = listeningSocket

        try {
            while (serverRunning && !Thread.currentThread().isInterrupted) {
                val client = try {
                    listeningSocket.accept()
                } catch (closed: SocketException) {
                    if (serverRunning) onServerError(closed)
                    break
                }

                launch {
                    client.use { socket ->
                        try {
                            socket.soTimeout = CLIENT_READ_TIMEOUT_MS
                            val input = DataInputStream(socket.getInputStream())
                            val length = input.readInt()
                            if (length !in 1..MAX_TCP_PAYLOAD_BYTES) {
                                throw IOException("Invalid TCP frame length: $length")
                            }
                            val payload = ByteArray(length)
                            input.readFully(payload)
                            withContext(Dispatchers.Default) {
                                onMessage(socket.inetAddress.hostAddress ?: "unknown", payload)
                            }
                        } catch (error: Exception) {
                            onClientError(error)
                        }
                    }
                }
            }
        } finally {
            serverRunning = false
            serverSocket = null
            try { listeningSocket.close() } catch (_: IOException) {}
        }
    }

    /** Closes the listening socket and stops the TCP accept loop. */
    fun stopTcpServer() {
        serverRunning = false
        try { serverSocket?.close() } catch (_: IOException) {}
        serverSocket = null
    }

    /**
     * Sends one TCP frame using the transport's four-byte length prefix.
     * Suspends on Dispatchers.Default for socket I/O.
     */
    suspend fun sendTcpPayload(
        host: String,
        port: Int = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
        payload: ByteArray
    ) = withContext(Dispatchers.Default) {
        require(host.isNotBlank()) { "Host must not be blank" }
        require(port in 1..65535) { "TCP port must be between 1 and 65535" }
        require(payload.isNotEmpty() && payload.size <= MAX_TCP_PAYLOAD_BYTES) {
            "TCP payload must contain 1..$MAX_TCP_PAYLOAD_BYTES bytes"
        }

        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = CLIENT_READ_TIMEOUT_MS
            DataOutputStream(socket.getOutputStream()).use { output ->
                output.writeInt(payload.size)
                output.write(payload)
                output.flush()
            }
        }
    }

    /**
     * Sends a single UDP datagram. Suspends on Dispatchers.Default.
     */
    suspend fun sendUdpPacket(
        targetHost: String,
        port: Int = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
        packetBytes: ByteArray
    ) = withContext(Dispatchers.Default) {
        require(targetHost.isNotBlank()) { "Target host must not be blank" }
        require(port in 1..65535) { "UDP port must be between 1 and 65535" }
        require(packetBytes.isNotEmpty() && packetBytes.size <= MAX_UDP_PAYLOAD_BYTES) {
            "UDP packet must contain 1..$MAX_UDP_PAYLOAD_BYTES bytes"
        }

        val address = InetAddress.getByName(targetHost)
        DatagramSocket().use { socket ->
            val packet = DatagramPacket(packetBytes, packetBytes.size, address, port)
            socket.send(packet)
        }
    }

    override fun close() {
        stopTcpServer()
        clientExecutor.shutdownNow()
    }

    private fun actionListener() = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = Unit
        override fun onFailure(reason: Int) = throw IOException("Wi-Fi P2P action failed: $reason")
    }

    companion object {
        const val MAX_TCP_PAYLOAD_BYTES: Int = 16 * 1024 * 1024
        const val MAX_UDP_PAYLOAD_BYTES: Int = 65_507
        const val CONNECT_TIMEOUT_MS: Int = 5_000
        const val CLIENT_READ_TIMEOUT_MS: Int = 15_000
        const val CLIENT_WORKERS: Int = 4
        const val MAX_QUEUED_CLIENTS: Int = 32

        private val MAC_ADDRESS_REGEX =
            Regex("(?i)^([0-9a-f]{2}:){5}[0-9a-f]{2}$")
    }
}
