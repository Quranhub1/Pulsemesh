package com.wavelink.protocol

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A small TCP transport for [RelayEnvelope] frames.
 *
 * Each envelope is one length-prefixed message. The listener accepts one envelope per
 * connection and delivers it to [setEnvelopeHandler]; the sender opens a fresh connection per
 * envelope, which keeps the prototype simple and avoids long-lived relay sessions. For
 * production, replace this with a connection-multiplexing transport and backpressure.
 */
class TcpRelayTransport(
    private val peers: List<RelayPeerEndpoint>,
    private val bindPort: Int = MeshProtocol.DEFAULT_RELAY_TCP_PORT,
    private val bindAddress: String? = null,
    private val maxFrameBytes: Int = MAX_FRAME_BYTES
) : RelayTransport, AutoCloseable {

    private val executor: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            INBOUND_WORKERS,
            INBOUND_WORKERS,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(INBOUND_QUEUE),
            ThreadFactory { task -> Thread(task, "pulsemesh-relay-in").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy()
        )
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var envelopeHandler: ((RelayEnvelope, RelayPeerEndpoint) -> Unit)? = null

    init {
        require(bindPort in 0..65535) { "Relay port must be between 0 and 65535" }
        require(maxFrameBytes > 0) { "maxFrameBytes must be positive" }
        require(peers.all { it.port in 1..65535 }) { "Relay peer ports must be valid" }
    }

    /** Sets the inbound callback. Pass null to discard envelopes. */
    fun setEnvelopeHandler(handler: ((RelayEnvelope, RelayPeerEndpoint) -> Unit)?) {
        envelopeHandler = handler
    }

    @Synchronized
    fun start() {
        if (running) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            val bindHost = bindAddress?.let { InetAddress.getByName(it) }
            socket.bind(
                if (bindHost != null) InetSocketAddress(bindHost, bindPort)
                else InetSocketAddress(bindPort)
            )
            serverSocket = socket
            running = true
            acceptThread = Thread({ acceptLoop(socket) }, "pulsemesh-relay-accept").apply {
                isDaemon = true
                start()
            }
        } catch (error: Exception) {
            running = false
            runCatching { socket.close() }
            throw error
        }
    }

    /** The actual bound port, useful when constructed with port 0. */
    val actualPort: Int get() = serverSocket?.localPort ?: -1

    override fun nextPeers(
        envelope: RelayEnvelope,
        source: RelayPeerEndpoint?
    ): List<RelayPeerEndpoint> = peers

    override fun send(
        endpoint: RelayPeerEndpoint,
        envelope: RelayEnvelope,
        source: RelayPeerEndpoint?
    ) {
        val encoded = envelope.encode()
        require(encoded.size in 1..maxFrameBytes) {
            "Relay envelope frame exceeds $maxFrameBytes bytes"
        }
        Socket().use { socket ->
            socket.connect(InetSocketAddress(endpoint.host, endpoint.port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            DataOutputStream(socket.getOutputStream()).use { output ->
                output.writeInt(encoded.size)
                output.write(encoded)
                output.flush()
            }
        }
    }

    override fun close() = stop()

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        executor.shutdownNow()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: SocketException) {
                if (!running) break else continue
            } catch (_: Exception) {
                if (!running) break else continue
            }
            try {
                executor.execute { handleClient(client) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { socket ->
            try {
                socket.soTimeout = READ_TIMEOUT_MS
                val input = DataInputStream(socket.getInputStream())
                val length = input.readInt()
                if (length !in 1..maxFrameBytes) return
                val encoded = ByteArray(length)
                input.readFully(encoded)
                val envelope = runCatching { RelayEnvelope.decode(encoded) }.getOrNull() ?: return
                val source = RelayPeerEndpoint(
                    host = socket.inetAddress?.hostAddress ?: "0.0.0.0",
                    port = socket.port
                )
                envelopeHandler?.invoke(envelope, source)
            } catch (_: Exception) {
                // Malformed or truncated frames are dropped; a relay should stay up.
            }
        }
    }

    companion object {
        private const val MAX_FRAME_BYTES = 4 * 1024 * 1024
        private const val INBOUND_WORKERS = 4
        private const val INBOUND_QUEUE = 64
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 15_000
    }
}