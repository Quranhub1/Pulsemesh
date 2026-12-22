package com.wavelink.media

import com.wavelink.security.EphemeralSecureSession
import com.wavelink.security.AuthenticatedPeerHandshake
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Authenticated-session-only chunked file transfer.
 *
 * Every protocol message (metadata, resume offset, chunk, and terminator) is independently
 * AEAD protected. The supplied session must already have been established by the authenticated
 * peer handshake; this class deliberately has no plaintext fallback or trust-on-first-use path.
 */
class SecureChunkedFileTransfer(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val maxConcurrentReceivers: Int = DEFAULT_MAX_CONCURRENT_RECEIVERS
) : Closeable {
    private val receiverSockets = ConcurrentHashMap<Int, ServerSocket>()
    private val workerCounter = AtomicInteger()
    private val activeTransfers = ConcurrentHashMap.newKeySet<String>()

    init {
        require(chunkSizeBytes in 1..MAX_CHUNK_SIZE_BYTES)
        require(maxFileSizeBytes > 0L)
        require(socketTimeoutMs > 0)
        require(maxConcurrentReceivers > 0)
    }

    fun sendFile(
        host: String,
        port: Int,
        file: File,
        session: EphemeralSecureSession,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        require(host.isNotBlank())
        require(port in 1..65535)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.tcpNoDelay = true
            sendConnectedFile(socket, file, session, onProgress)
        }
    }

    /**
     * Performs fingerprint-pinned signed ECDH on the same TCP connection, then transfers
     * the file on that connection. [expectedFingerprint] must come from explicit out-of-band
     * user verification; this method never learns or trusts a fingerprint from the network.
     */
    fun sendFileAuthenticated(
        host: String,
        port: Int,
        file: File,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        expectedFingerprint: String,
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        require(host.isNotBlank())
        require(port in 1..65535)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.tcpNoDelay = true
            val session = AuthenticatedPeerHandshake.exchange(
                socket.getInputStream(),
                socket.getOutputStream(),
                identityPrivateKey,
                identityPublicKey,
                expectedFingerprint,
                isInitiator = true
            )
            try {
                sendConnectedFile(socket, file, session, onProgress)
            } finally {
                session.close()
            }
        }
    }

    private fun sendConnectedFile(
        socket: Socket,
        file: File,
        session: EphemeralSecureSession,
        onProgress: (sent: Long, total: Long) -> Unit
    ) {
        require(file.isFile && file.canRead()) { "File is missing or unreadable" }
        val total = file.length()
        require(total <= maxFileSizeBytes) { "File exceeds configured maximum size" }
        val name = file.name.toByteArray(StandardCharsets.UTF_8)
        require(name.isNotEmpty() && name.size <= MAX_FILENAME_BYTES) { "Filename is too long" }

        val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())

            val digest = sha256(file)
            val metadata = ByteArrayOutputStream().also { bytes ->
                DataOutputStream(bytes).use { data ->
                    data.writeByte(TYPE_METADATA.toByte())
                    data.writeShort(name.size)
                    data.write(name)
                    data.writeLong(total)
                    data.write(digest)
                }
            }.toByteArray()
            writeSecureFrame(output, session, metadata)

            val ack = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session)))
            require(ack.readUnsignedByte() == TYPE_RESUME) { "Invalid secure resume response" }
            val offset = ack.readLong()
            require(!ack.available().let { it > 0 } && offset in 0L..total) {
                "Receiver returned invalid resume offset"
            }
            var sent = offset
            onProgress(sent, total)

            RandomAccessFile(file, "r").use { source ->
                source.seek(offset)
                val buffer = ByteArray(chunkSizeBytes)
                while (sent < total) {
                    val count = minOf(chunkSizeBytes.toLong(), total - sent).toInt()
                    val read = source.read(buffer, 0, count)
                    if (read <= 0) throw EOFException("Source file changed during transfer")
                    val chunk = ByteArrayOutputStream(read + 5).also { bytes ->
                        DataOutputStream(bytes).use { data ->
                            data.writeByte(TYPE_CHUNK.toByte())
                            data.writeInt(read)
                            data.write(buffer, 0, read)
                        }
                    }.toByteArray()
                    writeSecureFrame(output, session, chunk)
                    sent += read
                    onProgress(sent, total)
                }
            }
        writeSecureFrame(output, session, byteArrayOf(TYPE_END.toByte()))
        val completion = readSecureFrame(input, session)
        require(completion.contentEquals(byteArrayOf(TYPE_COMPLETE.toByte()))) {
            "Receiver did not confirm file integrity and finalization"
        }
    }

    fun startReceiver(
        port: Int,
        outputDir: File,
        sessionForClient: (clientIp: String) -> EphemeralSecureSession?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {}
    ): Thread = startReceiverInternal(
        port, outputDir, { clientIp, _ -> sessionForClient(clientIp) }, onFileComplete, onError
    )

    /**
     * Accepts fingerprint-pinned signed ECDH on each accepted socket before reading any file
     * protocol bytes. A null trusted fingerprint rejects that client without a plaintext path.
     */
    fun startAuthenticatedReceiver(
        port: Int,
        outputDir: File,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        trustedFingerprintForClient: (clientIp: String) -> String?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {}
    ): Thread = startReceiverInternal(
        port,
        outputDir,
        { clientIp, socket ->
            val fingerprint = trustedFingerprintForClient(clientIp)
            if (fingerprint == null) null else AuthenticatedPeerHandshake.exchange(
                socket.getInputStream(),
                socket.getOutputStream(),
                identityPrivateKey,
                identityPublicKey,
                fingerprint,
                isInitiator = false
            )
        },
        onFileComplete,
        onError
    )

    private fun startReceiverInternal(
        port: Int,
        outputDir: File,
        sessionForClient: (clientIp: String, socket: Socket) -> EphemeralSecureSession?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit
    ): Thread {
        require(port in 1..65535)
        require(outputDir.exists() || outputDir.mkdirs()) { "Could not create output directory" }
        require(outputDir.isDirectory && outputDir.canWrite()) { "Output directory is not writable" }

        val server = ServerSocket().apply {
            reuseAddress = false
            bind(InetSocketAddress(port))
        }
        check(receiverSockets.putIfAbsent(port, server) == null) {
            server.close()
            "A secure receiver is already running on port $port"
        }
        val workers = Executors.newFixedThreadPool(maxConcurrentReceivers, ThreadFactory { task ->
            Thread(task, "pulsemesh-secure-file-${workerCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        })

        return Thread({
            try {
                while (!Thread.currentThread().isInterrupted && !server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (error: SocketException) {
                        if (!server.isClosed) onError(error)
                        break
                    }
                    try {
                        workers.execute {
                            client.use { socket ->
                                var session: EphemeralSecureSession? = null
                                try {
                                    socket.soTimeout = socketTimeoutMs
                                    socket.tcpNoDelay = true
                                    val ip = socket.inetAddress.hostAddress ?: "unknown"
                                    session = sessionForClient(ip, socket)
                                        ?: throw SecurityException("No authenticated session for $ip")
                                    receiveOne(socket, outputDir, session, onFileComplete)
                                } catch (error: Exception) {
                                    onError(error)
                                } finally {
                                    session?.close()
                                }
                            }
                        }
                    } catch (error: Exception) {
                        runCatching { client.close() }
                        if (!server.isClosed) onError(error)
                    }
                }
            } catch (error: Exception) {
                if (!server.isClosed) onError(error)
            } finally {
                receiverSockets.remove(port, server)
                runCatching { server.close() }
                workers.shutdownNow()
            }
        }, "pulsemesh-secure-file-receiver-$port").apply {
            isDaemon = true
            start()
        }
    }

    fun stopReceiver(port: Int) {
        receiverSockets.remove(port)?.let { runCatching { it.close() } }
    }

    private fun receiveOne(
        socket: Socket,
        outputDir: File,
        session: EphemeralSecureSession,
        onFileComplete: (File) -> Unit
    ) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        val metadata = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session)))
        require(metadata.readUnsignedByte() == TYPE_METADATA) { "Expected secure metadata" }
        val nameLength = metadata.readUnsignedShort()
        require(nameLength in 1..MAX_FILENAME_BYTES && metadata.available() >= nameLength + 40) {
            "Invalid secure filename length"
        }
        val nameBytes = ByteArray(nameLength).also(metadata::readFully)
        require(metadata.available() == 40) { "Invalid secure metadata frame" }
        val name = String(nameBytes, StandardCharsets.UTF_8)
        require(name.isNotBlank() && name != "." && name != "..")
        require(name == File(name).name && !name.contains('/') && !name.contains('\\')) {
            "Path components are not allowed"
        }
        val total = metadata.readLong()
        val expectedDigest = ByteArray(32).also(metadata::readFully)
        require(total in 0L..maxFileSizeBytes) { "Invalid or oversized file length" }

        val canonicalDir = outputDir.canonicalFile
        val target = File(outputDir, name).canonicalFile
        require(target.parentFile == canonicalDir) { "Target escapes output directory" }
        require(!target.exists()) { "A file with this name already exists" }
        val partial = File(outputDir, "$name.part").canonicalFile
        require(partial.parentFile == canonicalDir) { "Partial file escapes output directory" }
        val transferKey = partial.path
        check(activeTransfers.add(transferKey)) { "A transfer for this filename is already in progress" }

        try {
        val existing = if (partial.isFile) partial.length() else 0L
        val offset = if (existing <= total) existing else 0L
        val ack = ByteArrayOutputStream(9).also { bytes ->
            DataOutputStream(bytes).use { data ->
                data.writeByte(TYPE_RESUME.toByte())
                data.writeLong(offset)
            }
        }.toByteArray()
        writeSecureFrame(output, session, ack)

        RandomAccessFile(partial, "rw").use { destination ->
            destination.setLength(offset)
            destination.seek(offset)
            var received = offset
            while (received < total) {
                val frame = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session)))
                require(frame.readUnsignedByte() == TYPE_CHUNK) { "Expected secure file chunk" }
                val length = frame.readInt()
                require(length in 1..chunkSizeBytes && length.toLong() <= total - received) {
                    "Invalid secure chunk length"
                }
                require(frame.available() == length) { "Malformed secure chunk" }
                val bytes = ByteArray(length).also(frame::readFully)
                destination.write(bytes)
                received += length
            }
            val end = readSecureFrame(input, session)
            require(end.contentEquals(byteArrayOf(TYPE_END.toByte()))) { "Missing secure transfer terminator" }
            destination.fd.sync()
        }
        require(MessageDigest.isEqual(sha256(partial), expectedDigest)) {
            "Received file digest does not match the authenticated metadata"
        }
        Files.move(partial.toPath(), target.toPath())
        onFileComplete(target)
        writeSecureFrame(output, session, byteArrayOf(TYPE_COMPLETE.toByte()))
        } finally {
            activeTransfers.remove(transferKey)
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun writeSecureFrame(
        output: DataOutputStream,
        session: EphemeralSecureSession,
        plaintext: ByteArray
    ) {
        val encrypted = session.encrypt(plaintext)
        require(encrypted.size <= MAX_ENCRYPTED_FRAME_BYTES) { "Encrypted frame exceeds limit" }
        output.writeInt(encrypted.size)
        output.write(encrypted)
        output.flush()
    }

    private fun readSecureFrame(
        input: DataInputStream,
        session: EphemeralSecureSession
    ): ByteArray {
        val length = input.readInt()
        require(length in MIN_ENCRYPTED_FRAME_BYTES..MAX_ENCRYPTED_FRAME_BYTES) {
            "Invalid encrypted frame length: $length"
        }
        val encrypted = ByteArray(length).also(input::readFully)
        return session.decrypt(encrypted)
    }

    override fun close() {
        receiverSockets.keys.toList().forEach(::stopReceiver)
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 64 * 1024
        const val MAX_CHUNK_SIZE_BYTES = 1024 * 1024
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000
        const val DEFAULT_MAX_CONCURRENT_RECEIVERS = 4
        const val MAX_FILENAME_BYTES = 255
        private const val TYPE_METADATA = 1
        private const val TYPE_CHUNK = 2
        private const val TYPE_RESUME = 3
        private const val TYPE_END = 4
        private const val TYPE_COMPLETE = 5
        private const val MIN_ENCRYPTED_FRAME_BYTES = 25
        private const val MAX_ENCRYPTED_FRAME_BYTES = MAX_CHUNK_SIZE_BYTES + 64 * 1024 + 24
    }
}
