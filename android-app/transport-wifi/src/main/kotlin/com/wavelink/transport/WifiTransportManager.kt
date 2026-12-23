package com.wavelink.transport

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Looper
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.EphemeralSecureSession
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
 * This class does not perform service discovery, group-owner negotiation, or IP address
 * selection. The application layer must observe Wi-Fi P2P broadcasts and obtain the group
 * owner's address before opening transport connections.
 *
 * TCP framing is a four-byte signed length prefix followed by that many payload bytes.
 */
class WifiTransportManager(context: Context) : AutoCloseable {

    private val appContext = context.applicationContext

    private val manager: WifiP2pManager? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    }

    private val channel: WifiP2pManager.Channel? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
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

    @SuppressLint("MissingPermission")
    fun discoverPeers(
        onSuccess: () -> Unit = {},
        onFailure: (Int) -> Unit = {}
    ) {
        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            onFailure(WifiP2pManager.ERROR)
            return
        }

        mgr.discoverPeers(ch, actionListener(onSuccess, onFailure))
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(
        deviceAddress: String,
        onSuccess: () -> Unit = {},
        onFailure: (Int) -> Unit = {}
    ) {
        if (!MAC_ADDRESS_REGEX.matches(deviceAddress)) {
            onFailure(WifiP2pManager.ERROR)
            return
        }

        val mgr = manager
        val ch = channel
        if (mgr == null || ch == null) {
            onFailure(WifiP2pManager.ERROR)
            return
        }

        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
        }
        mgr.connect(ch, config, actionListener(onSuccess, onFailure))
    }

    /**
     * Starts a length-prefixed TCP server.
     *
     * Each client is handled by a bounded worker pool. Frames larger than [MAX_TCP_PAYLOAD_BYTES]
     * or with a non-positive length are rejected. The returned thread is the accept-loop thread;
     * call [stopTcpServer] to close its blocking accept operation.
     */
    @Synchronized
    fun startTcpServer(
        port: Int = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
        onMessage: (clientIp: String, payload: ByteArray) -> Unit,
        onServerError: (Exception) -> Unit = {},
        onClientError: (Exception) -> Unit = {},
        secureSessionForClient: ((clientIp: String) -> EphemeralSecureSession?)? = null
    ): Thread {
        require(port in 1..65535) { "TCP port must be between 1 and 65535" }
        check(!serverRunning) { "TCP server is already running" }

        serverRunning = true
        val thread = Thread({
            var listeningSocket: ServerSocket? = null
            try {
                listeningSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = listeningSocket

                while (serverRunning && !Thread.currentThread().isInterrupted) {
                    val client = try {
                        listeningSocket.accept()
                    } catch (closed: SocketException) {
                        if (serverRunning) onServerError(closed)
                        break
                    }

                    try {
                        client.soTimeout = CLIENT_READ_TIMEOUT_MS
                        clientExecutor.execute {
                            client.use { socket ->
                                try {
                                    val input = DataInputStream(socket.getInputStream())
                                    val length = input.readInt()
                                    if (length !in 1..MAX_TCP_PAYLOAD_BYTES) {
                                        throw IOException("Invalid TCP frame length: $length")
                                    }

                                    val payload = ByteArray(length)
                                    input.readFully(payload)
                                    val clientIp = socket.inetAddress.hostAddress ?: "unknown"
                                    val message = if (secureSessionForClient != null) {
                                        val session = secureSessionForClient(clientIp)
                                            ?: throw IOException("No authenticated secure session for $clientIp")
                                        try {
                                            session.decrypt(payload)
                                        } finally {
                                            session.close()
                                        }
                                    } else {
                                        payload
                                    }
                                    onMessage(clientIp, message)
                                } catch (error: Exception) {
                                    onClientError(error)
                                }
                            }
                        }
                    } catch (rejected: java.util.concurrent.RejectedExecutionException) {
                        client.close()
                        onClientError(rejected)
                    }
                }
            } catch (error: Exception) {
                if (serverRunning) onServerError(error)
            } finally {
                serverRunning = false
                if (serverSocket === listeningSocket) serverSocket = null
                try {
                    listeningSocket?.close()
                } catch (_: IOException) {
                    // Already closed.
                }
            }
        }, "pulsemesh-tcp-server").apply {
            isDaemon = true
            serverThread = this
            start()
        }

        return thread
    }

    /** Closes the listening socket and stops the TCP accept loop. */
    @Synchronized
    fun stopTcpServer() {
        serverRunning = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
            // Closing the socket also unblocks accept().
        }
        serverSocket = null
        serverThread?.interrupt()
        serverThread = null
    }

    /**
     * Sends one TCP frame using the transport's four-byte length prefix.
     * Throws IOException for connection or write failures.
     */
    fun sendTcpPayload(
        host: String,
        port: Int = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
        payload: ByteArray
    ) {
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
     * Sends one authenticated encrypted TCP frame. [session] must come from a completed
     * fingerprint-verified handshake and must match the receiver's one-connection session.
     * The caller owns and must close the session after use.
     */
    fun sendSecureTcpPayload(
        host: String,
        port: Int = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
        payload: ByteArray,
        session: EphemeralSecureSession
    ) {
        require(payload.isNotEmpty()) { "Secure TCP payload must not be empty" }
        val encrypted = session.encrypt(payload)
        require(encrypted.size <= MAX_TCP_PAYLOAD_BYTES) {
            "Encrypted TCP payload exceeds $MAX_TCP_PAYLOAD_BYTES bytes"
        }
        sendTcpPayload(host, port, encrypted)
    }

    /**
     * Sends a single UDP datagram. Keep voice frames small enough to avoid IP fragmentation.
     * Throws IOException for DNS, socket, or send failures.
     */
    fun sendUdpPacket(
        targetHost: String,
        port: Int = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
        packetBytes: ByteArray
    ) {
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

    private fun actionListener(
        onSuccess: () -> Unit,
        onFailure: (Int) -> Unit
    ) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = onSuccess()
        override fun onFailure(reason: Int) = onFailure(reason)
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
