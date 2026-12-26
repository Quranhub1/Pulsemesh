package com.wavelink.media

import com.wavelink.security.EphemeralSecureSession
import com.wavelink.security.AuthenticatedPeerHandshake
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Authenticated-session-only chunked file transfer.
 *
 * Every protocol message (metadata, resume offset, chunk, and terminator) is independently
 * AEAD protected. The supplied session must already have been established by the authenticated
 * peer handshake; this class deliberately has no plaintext fallback or trust-on-first-use path.
 *
 * Receiver hardening:
 * - A partial file that fails the final SHA-256 check is deleted and the sender is asked to
 *   restart, so a corrupt `.part` cannot poison every subsequent resume.
 * - Concurrent transfers reserve against an aggregate byte quota.
 * - Every transfer has an overall deadline in addition to the idle socket timeout.
 *
 * Sender hardening:
 * - Failures (including a receiver-restart signal) retry from the current partial, which the
 *   receiver either resumes or discards as appropriate, up to a bounded attempt count.
 */
class SecureChunkedFileTransfer(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val maxConcurrentReceivers: Int = DEFAULT_MAX_CONCURRENT_RECEIVERS,
    private val maxConcurrentReceiverBytes: Long = DEFAULT_MAX_CONCURRENT_RECEIVER_BYTES,
    private val transferTimeoutMs: Long = DEFAULT_TRANSFER_TIMEOUT_MS,
    private val maxSendAttempts: Int = DEFAULT_SEND_ATTEMPTS,
    private val transferBudget: TransferBudget? = null
) : Closeable {
    private val receiverSockets = ConcurrentHashMap<Int, ServerSocket>()
    private val activeSendSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val sendCancelled = AtomicBoolean(false)
    private val workerCounter = AtomicInteger()
    private val activeTransfers = ConcurrentHashMap.newKeySet<String>()
    private val receiverQuota = ByteArrayQuota(maxConcurrentReceiverBytes)

    init {
        require(chunkSizeBytes in 1..MAX_CHUNK_SIZE_BYTES)
        require(maxFileSizeBytes > 0L)
        require(socketTimeoutMs > 0)
        require(maxConcurrentReceivers > 0)
        require(maxConcurrentReceiverBytes >= 0L)
        require(transferTimeoutMs > 0L)
        require(maxSendAttempts in 1..MAX_SEND_ATTEMPTS)
    }

    fun sendFile(
        host: String,
        port: Int,
        file: File,
        session: EphemeralSecureSession,
        cipher: SharedFileCipher? = null,
        aadForFile: (File) -> ByteArray = { it.name.toByteArray() },
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        require(host.isNotBlank())
        require(port in 1..65535)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.tcpNoDelay = true
            sendConnectedFile(
                socket = socket,
                source = SendSource(file, cipher, aadForFile(file)),
                session = session,
                onProgress = onProgress,
                deadlineMs = System.currentTimeMillis() + transferTimeoutMs
            )
        }
    }

    /**
     * Performs fingerprint-pinned signed ECDH on the same TCP connection, then transfers
     * the file on that connection. [expectedFingerprint] must come from explicit out-of-band
     * user verification; this method never learns or trusts a fingerprint from the network.
     *
     * Transient failures (including a receiver requesting a restart after discarding a corrupt
     * partial) are retried up to [maxAttempts]. Authentication failures are not retried.
     */
    /** Interrupts the active authenticated send by closing its blocking socket. */
    fun cancelActiveSend() {
        sendCancelled.set(true)
        activeSendSockets.toList().forEach { socket -> runCatching { socket.close() } }
    }

    fun sendFileAuthenticated(
        host: String,
        port: Int,
        file: File,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        expectedFingerprint: String,
        maxAttempts: Int = maxSendAttempts,
        cipher: SharedFileCipher? = null,
        aadForFile: (File) -> ByteArray = { it.name.toByteArray() },
        onProgress: (sent: Long, total: Long) -> Unit = { _, _ -> }
    ) {
        require(host.isNotBlank())
        require(port in 1..65535)
        require(maxAttempts in 1..MAX_SEND_ATTEMPTS)
        require(file.isFile && file.canRead()) { "File is missing or unreadable" }

        val deadlineMs = System.currentTimeMillis() + transferTimeoutMs
        val source = SendSource(file, cipher, aadForFile(file))
        val budgetToken = Any()
        val budgetAcquired = transferBudget?.acquire(budgetToken, source.total) ?: true
        if (!budgetAcquired) {
            throw IOException("No global transfer budget available for a ${source.total} byte transfer")
        }
        try {
            var attempt = 0
            while (true) {
                attempt++
                if (sendCancelled.get()) throw CancellationException("Transfer cancelled")
                val socket = Socket()
                activeSendSockets.add(socket)
                try {
                    socket.use {
                        socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
                        socket.soTimeout = socketTimeoutMs
                        socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES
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
                            sendConnectedFile(
                                socket = socket,
                                source = source,
                                session = session,
                                onProgress = onProgress,
                                deadlineMs = deadlineMs
                            )
                        } finally {
                            session.close()
                        }
                    }
                    return
                } catch (error: RestartTransferException) {
                    if (sendCancelled.get()) throw CancellationException("Transfer cancelled")
                    if (attempt >= maxAttempts || System.currentTimeMillis() >= deadlineMs) throw error
                } catch (error: IOException) {
                    if (sendCancelled.get()) throw CancellationException("Transfer cancelled")
                    if (attempt >= maxAttempts || System.currentTimeMillis() >= deadlineMs) throw error
                } catch (error: SecurityException) {
                    // Authentication/authorization failures are deterministic; do not retry.
                    throw error
                } finally {
                    activeSendSockets.remove(socket)
                }
                if (sendCancelled.get()) throw CancellationException("Transfer cancelled")
                Thread.sleep(250L * attempt)
            }
        } finally {
            if (budgetAcquired) transferBudget?.release(budgetToken)
        }
    }

    private fun sendConnectedFile(
        socket: Socket,
        source: SendSource,
        session: EphemeralSecureSession,
        onProgress: (sent: Long, total: Long) -> Unit,
        deadlineMs: Long
    ) {
        require(source.file.isFile && source.file.canRead()) { "File is missing or unreadable" }
        val total = source.total
        require(total <= maxFileSizeBytes) { "File exceeds configured maximum size" }
        val name = source.file.name.toByteArray(StandardCharsets.UTF_8)
        require(name.isNotEmpty() && name.size <= MAX_FILENAME_BYTES) { "Filename is too long" }

        val socketInput = DataInputStream(BufferedInputStream(socket.getInputStream(), SOCKET_BUFFER_SIZE_BYTES))
        val output = DataOutputStream(java.io.BufferedOutputStream(socket.getOutputStream(), SOCKET_BUFFER_SIZE_BYTES))

        // Hash bytes as they are streamed instead of pre-reading the entire file.
        val metadata = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { data ->
                data.writeByte(TYPE_METADATA)
                data.writeShort(name.size)
                data.write(name)
                data.writeLong(total)
            }
        }.toByteArray()
        writeSecureFrame(output, session, metadata)

        val ack = DataInputStream(ByteArrayInputStream(readSecureFrame(socketInput, session, deadlineMs)))
        require(ack.readUnsignedByte() == TYPE_RESUME) { "Invalid secure resume response" }
        val offset = ack.readLong()
        require(!ack.available().let { it > 0 } && offset in 0L..total) {
            "Receiver returned invalid resume offset"
        }
        var sent = offset
        onProgress(sent, total)
        ensureNotExpired(deadlineMs)

        val digest = MessageDigest.getInstance("SHA-256")
        source.openForSend(offset, digest).use { input ->
            val buffer = ByteArray(chunkSizeBytes)
            while (sent < total) {
                ensureNotExpired(deadlineMs)
                val count = minOf(chunkSizeBytes.toLong(), total - sent).toInt()
                val read = readChunkFully(input, buffer, count)
                digest.update(buffer, 0, read)
                val chunk = ByteArrayOutputStream(read + 5).also { bytes ->
                    DataOutputStream(bytes).use { data ->
                        data.writeByte(TYPE_CHUNK)
                        data.writeInt(read)
                        data.write(buffer, 0, read)
                    }
                }.toByteArray()
                writeSecureFrame(output, session, chunk)
                sent += read
                onProgress(sent, total)
            }
        }
        val endFrame = ByteArrayOutputStream(33).also { bytes ->
            DataOutputStream(bytes).use { data ->
                data.writeByte(TYPE_END)
                data.write(digest.digest())
            }
        }.toByteArray()
        writeSecureFrame(output, session, endFrame)
        val completion = readSecureFrame(socketInput, session, deadlineMs)
        when {
            completion.contentEquals(byteArrayOf(TYPE_COMPLETE.toByte())) -> Unit
            completion.contentEquals(byteArrayOf(TYPE_RESTART.toByte())) ->
                throw RestartTransferException()
            else -> throw IOException("Receiver returned an unexpected completion response")
        }
    }

    fun startReceiver(
        port: Int,
        outputDir: File,
        sessionForClient: (clientIp: String) -> EphemeralSecureSession?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {},
        cipher: SharedFileCipher? = null,
        aadForFile: (File) -> ByteArray = { it.name.toByteArray() }
    ): Thread = startReceiverInternal(
        port, outputDir, { clientIp, _ -> sessionForClient(clientIp) }, onFileComplete, onError, cipher, aadForFile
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
        onError: (Exception) -> Unit = {},
        cipher: SharedFileCipher? = null,
        aadForFile: (File) -> ByteArray = { it.name.toByteArray() }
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
        onError,
        cipher,
        aadForFile
    )

    /**
     * Receiver variant that accepts any one of several pinned client fingerprints. The app
     * passes all currently trusted peers so a specific peer need not be pre-selected.
     */
    fun startAuthenticatedReceiverForFingerprints(
        port: Int,
        outputDir: File,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        trustedFingerprintsForClient: (clientIp: String) -> Set<String>?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {},
        cipher: SharedFileCipher? = null,
        aadForFile: (File) -> ByteArray = { it.name.toByteArray() }
    ): Thread = startReceiverInternal(
        port,
        outputDir,
        { clientIp, socket ->
            val fingerprints = trustedFingerprintsForClient(clientIp).orEmpty()
            if (fingerprints.isEmpty()) null
            else AuthenticatedPeerHandshake.exchangeFingerprints(
                socket.getInputStream(),
                socket.getOutputStream(),
                identityPrivateKey,
                identityPublicKey,
                fingerprints,
                isInitiator = false
            )
        },
        onFileComplete,
        onError,
        cipher,
        aadForFile
    )

    private fun startReceiverInternal(
        port: Int,
        outputDir: File,
        sessionForClient: (clientIp: String, socket: Socket) -> EphemeralSecureSession?,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit,
        cipher: SharedFileCipher?,
        aadForFile: (File) -> ByteArray
    ): Thread {
        require(port in 1..65535)
        require(outputDir.exists() || outputDir.mkdirs()) { "Could not create output directory" }
        require(outputDir.isDirectory && outputDir.canWrite()) { "Output directory is not writable" }

        val server = ServerSocket().apply {
            // Rebind cleanly after Wi-Fi Direct group recreation and listen on all
            // local interfaces, including the Wi-Fi Direct P2P interface.
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", port))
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
                                    socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.tcpNoDelay = true
                                    val ip = socket.inetAddress.hostAddress ?: "unknown"
                                    session = sessionForClient(ip, socket)
                                        ?: throw SecurityException("No authenticated session for $ip")
                                    val deadlineMs = System.currentTimeMillis() + transferTimeoutMs
                                    receiveOne(socket, outputDir, session, onFileComplete, deadlineMs, cipher, aadForFile)
                                } catch (error: RestartTransferException) {
                                    // Expected: the receiver discarded a corrupt partial and
                                    // asked the sender to retry from zero.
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
        onFileComplete: (File) -> Unit,
        deadlineMs: Long,
        cipher: SharedFileCipher?,
        aadForFile: (File) -> ByteArray
    ) {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), SOCKET_BUFFER_SIZE_BYTES))
        val output = DataOutputStream(java.io.BufferedOutputStream(socket.getOutputStream(), SOCKET_BUFFER_SIZE_BYTES))
        val metadata = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session, deadlineMs)))
        require(metadata.readUnsignedByte() == TYPE_METADATA) { "Expected secure metadata" }
        val nameLength = metadata.readUnsignedShort()
        require(nameLength in 1..MAX_FILENAME_BYTES && metadata.available() == nameLength + 8) {
            "Invalid secure filename length or metadata"
        }
        val nameBytes = ByteArray(nameLength).also(metadata::readFully)
        val name = String(nameBytes, StandardCharsets.UTF_8)
        require(name.isNotBlank() && name != "." && name != "..")
        require(name == File(name).name && !name.contains('/') && !name.contains('\\')) {
            "Path components are not allowed"
        }
        val total = metadata.readLong()
        require(metadata.available() == 0) { "Unexpected secure metadata fields" }
        require(total in 0L..maxFileSizeBytes) { "Invalid or oversized file length" }
        ensureNotExpired(deadlineMs)
        val aad = aadForFile(File(name))

        val canonicalDir = outputDir.canonicalFile
        val target = File(outputDir, name).canonicalFile
        require(target.parentFile == canonicalDir) { "Target escapes output directory" }
        val partial = File(outputDir, "$name.part").canonicalFile
        require(partial.parentFile == canonicalDir) { "Partial file escapes output directory" }
        val transferKey = partial.path

        if (target.exists()) {
            // Idempotent retry: compare the digest from the authenticated end frame.
            writeSecureFrame(output, session, resumeFrame(total))
            val end = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session, deadlineMs)))
            require(end.readUnsignedByte() == TYPE_END && end.available() == 32) {
                "Missing or malformed secure transfer digest"
            }
            val suppliedDigest = ByteArray(32).also(end::readFully)
            val actualDigest = if (cipher == null) sha256(target) else
                runCatching { sha256SharedFile(target, cipher, aad) }.getOrElse {
                    throw IOException("Existing encrypted file could not be verified", it)
                }
            require(MessageDigest.isEqual(actualDigest, suppliedDigest)) {
                "A different file already exists with this name"
            }
            writeSecureFrame(output, session, byteArrayOf(TYPE_COMPLETE.toByte()))
            return
        }

        check(activeTransfers.add(transferKey)) { "A transfer for this filename is already in progress" }
        val budgetToken = transferKey
        val budgetAcquired = transferBudget?.acquire(budgetToken, total) ?: true
        if (!budgetAcquired) {
            activeTransfers.remove(transferKey)
            throw IOException("No global transfer budget available for a $total byte transfer")
        }
        if (!receiverQuota.reserve(total)) {
            if (budgetAcquired) transferBudget?.release(budgetToken)
            activeTransfers.remove(transferKey)
            throw IOException(
                "No aggregate receiver quota available for a $total byte transfer"
            )
        }

        try {
            val existing = if (partial.isFile) partial.length() else 0L
            val offset = if (existing <= total) existing else 0L
            writeSecureFrame(output, session, resumeFrame(offset))

            var expectedDigest = ByteArray(32)
            RandomAccessFile(partial, "rw").use { destination ->
                destination.setLength(offset)
                destination.seek(offset)
                var received = offset
                while (received < total) {
                    ensureNotExpired(deadlineMs)
                    val frame = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session, deadlineMs)))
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
                val end = DataInputStream(ByteArrayInputStream(readSecureFrame(input, session, deadlineMs)))
                require(end.readUnsignedByte() == TYPE_END && end.available() == 32) {
                    "Missing or malformed secure transfer digest"
                }
                expectedDigest = ByteArray(32).also(end::readFully)
                destination.fd.sync()
            }

            if (!MessageDigest.isEqual(sha256(partial), expectedDigest)) {
                // Discard a corrupt partial and request a clean restart.
                partial.delete()
                runCatching {
                    writeSecureFrame(output, session, byteArrayOf(TYPE_RESTART.toByte()))
                }
                throw RestartTransferException()
            }

            if (cipher != null) {
                val encrypted = File(outputDir, "$name.encrypting-${System.nanoTime()}.tmp")
                try {
                    cipher.encrypt(
                        plaintext = partial.inputStream(),
                        ciphertext = encrypted.outputStream(),
                        aad = aad,
                        plaintextSize = total
                    )
                    if (!encrypted.renameTo(target)) {
                        encrypted.copyTo(target, overwrite = true)
                        encrypted.delete()
                    }
                } catch (error: Exception) {
                    encrypted.delete()
                    partial.delete()
                    throw error
                }
                partial.delete()
            } else {
                Files.move(partial.toPath(), target.toPath())
            }
            onFileComplete(target)
            writeSecureFrame(output, session, byteArrayOf(TYPE_COMPLETE.toByte()))
        } finally {
            receiverQuota.release(total)
            activeTransfers.remove(transferKey)
            if (budgetAcquired) transferBudget?.release(budgetToken)
        }
    }

    /** Fill each negotiated chunk before framing it; stream reads are allowed to be short. */
    private fun readChunkFully(input: InputStream, buffer: ByteArray, expected: Int): Int {
        var offset = 0
        while (offset < expected) {
            val count = input.read(buffer, offset, expected - offset)
            if (count < 0) throw EOFException("Source file changed or ended during transfer")
            if (count == 0) continue
            offset += count
        }
        return offset
    }

    private fun readSecureFrame(
        input: DataInputStream,
        session: EphemeralSecureSession,
        deadlineMs: Long
    ): ByteArray {
        ensureNotExpired(deadlineMs)
        val length = input.readInt()
        require(length in MIN_ENCRYPTED_FRAME_BYTES..MAX_ENCRYPTED_FRAME_BYTES) {
            "Invalid encrypted frame length: $length"
        }
        val encrypted = ByteArray(length).also(input::readFully)
        return session.decrypt(encrypted)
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

    private fun resumeFrame(offset: Long): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { data ->
            data.writeByte(TYPE_RESUME)
            data.writeLong(offset)
        }
    }.toByteArray()

    private fun ensureNotExpired(deadlineMs: Long) {
        if (System.currentTimeMillis() > deadlineMs) {
            throw SocketTimeoutException("Transfer exceeded the ${transferTimeoutMs} ms deadline")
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

    override fun close() {
        receiverSockets.keys.toList().forEach(::stopReceiver)
    }

    private class RestartTransferException : IOException("Receiver requested a restart")

    private class SendSource(
        val file: File,
        private val cipher: SharedFileCipher?,
        aad: ByteArray
    ) {
        val aad: ByteArray = aad.copyOf()
        private val header: SharedFileHeader? = cipher?.peek(file)
        val total: Long = if (header == null) file.length() else header.plaintextSize
        val encrypted: Boolean = header != null

        /**
         * Opens the plaintext source at [offset], hashing any skipped prefix so resumed
         * transfers still verify the complete file. New transfers (offset zero) do not
         * perform a preliminary read.
         */
        fun openForSend(offset: Long, digest: MessageDigest): InputStream {
            require(offset in 0L..total) { "Invalid source offset" }
            val raw = if (encrypted) cipher!!.decryptStream(file.inputStream(), aad)
                else FileInputStream(file)
            val buffer = ByteArray(64 * 1024)
            var remaining = offset
            try {
                while (remaining > 0L) {
                    val count = raw.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw EOFException("Source ended while hashing resume prefix")
                    digest.update(buffer, 0, count)
                    remaining -= count
                }
                return BufferedInputStream(raw, 64 * 1024)
            } catch (error: Exception) {
                raw.close()
                throw error
            }
        }
    }

    internal class ByteArrayQuota(private val maxBytes: Long) {
        private val reserved = AtomicLong(0L)

        fun reserve(bytes: Long): Boolean {
            if (maxBytes <= 0L) return true
            while (true) {
                val current = reserved.get()
                if (current + bytes > maxBytes) return false
                if (reserved.compareAndSet(current, current + bytes)) return true
            }
        }

        fun release(bytes: Long) {
            reserved.addAndGet(-bytes)
        }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 1024 * 1024
        private const val SOCKET_BUFFER_SIZE_BYTES = 1024 * 1024
        const val MAX_CHUNK_SIZE_BYTES = 1024 * 1024
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000
        const val DEFAULT_MAX_CONCURRENT_RECEIVERS = 4
        const val DEFAULT_MAX_CONCURRENT_RECEIVER_BYTES = 4L * 1024 * 1024 * 1024
        const val DEFAULT_TRANSFER_TIMEOUT_MS = 10L * 60L * 1000L
        const val DEFAULT_SEND_ATTEMPTS = 3
        const val MAX_SEND_ATTEMPTS = 10
        const val MAX_FILENAME_BYTES = 255
        private const val TYPE_METADATA = 1
        private const val TYPE_CHUNK = 2
        private const val TYPE_RESUME = 3
        private const val TYPE_END = 4
        private const val TYPE_COMPLETE = 5
        private const val TYPE_RESTART = 6
        private const val MIN_ENCRYPTED_FRAME_BYTES = 25
        private const val MAX_ENCRYPTED_FRAME_BYTES = MAX_CHUNK_SIZE_BYTES + 64 * 1024 + 24
    }
}

private fun sha256File(file: File): ByteArray {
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

private fun skipFully(input: InputStream, offset: Long): InputStream {
    var remaining = offset
    val buffer = ByteArray(8192)
    while (remaining > 0) {
        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
        if (read < 0) throw EOFException("Unexpected end of stream while skipping $offset bytes")
        remaining -= read
    }
    return input
}
