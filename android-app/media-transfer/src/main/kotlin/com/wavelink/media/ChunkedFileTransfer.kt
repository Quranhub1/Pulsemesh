package com.wavelink.media

import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.SessionCryptoEngine
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.buffer
import okio.source

/**
 * Length-prefixed TCP file transfer with byte-offset resume support and optional
 * per-chunk AES-GCM encryption plus SHA-256 integrity verification.
 *
 * Wire format:
 *  sender -> receiver: filename length (Int), UTF-8 filename, file length (Long),
 *                       SHA-256 hash (32 bytes)
 *  receiver -> sender: resume offset (Long)
 *  sender -> receiver: repeated chunk length (Int), encrypted chunk bytes; zero length ends transfer
 *
 * Files are written to a ".part" staging file and renamed only after the declared number
 * of bytes has arrived. SHA-256 is verified before [onFileComplete] fires.
 */
class ChunkedFileTransfer(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val maxConcurrentReceivers: Int = DEFAULT_MAX_CONCURRENT_RECEIVERS,
    private val crypto: SessionCryptoEngine? = null
) : AutoCloseable {

    private val receiverSockets = ConcurrentHashMap<Int, ServerSocket>()
    private val workerCounter = AtomicInteger()

    init {
        require(chunkSizeBytes in 1..MAX_CHUNK_SIZE_BYTES) {
            "Chunk size must be between 1 and $MAX_CHUNK_SIZE_BYTES bytes"
        }
        require(maxFileSizeBytes > 0L) { "Maximum file size must be positive" }
        require(socketTimeoutMs > 0) { "Socket timeout must be positive" }
        require(maxConcurrentReceivers > 0) { "Maximum concurrent receivers must be positive" }
    }

    /**
     * Sends [file] to a receiver. Suspends on Dispatchers.Default for socket I/O.
     */
    suspend fun sendFile(
        host: String,
        port: Int,
        file: File,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.Default) {
        require(host.isNotBlank()) { "Host must not be blank" }
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(file.exists() && file.isFile && file.canRead()) {
            "File is missing or unreadable: ${file.absolutePath}"
        }

        val totalBytes = file.length()
        require(totalBytes <= maxFileSizeBytes) {
            "File exceeds configured maximum size of $maxFileSizeBytes bytes"
        }

        val nameBytes = file.name.toByteArray(StandardCharsets.UTF_8)
        require(nameBytes.isNotEmpty() && nameBytes.size <= MAX_FILENAME_BYTES) {
            "Filename is too long"
        }

        // SHA-256 of the file for integrity verification
        val sha256 = file.source().buffer().use { it.readByteString().sha256().toByteArray() }

        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.tcpNoDelay = true

            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())

            out.writeInt(nameBytes.size)
            out.write(nameBytes)
            out.writeLong(totalBytes)
            out.write(sha256) // 32-byte SHA-256
            out.flush()

            val startOffset = input.readLong()
            require(startOffset in 0L..totalBytes) {
                "Receiver returned invalid resume offset: $startOffset"
            }
            var sent = startOffset
            onProgress(sent, totalBytes)

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(startOffset)
                val buffer = ByteArray(chunkSizeBytes)

                while (sent < totalBytes) {
                    val requested = Math.min(chunkSizeBytes.toLong(), totalBytes - sent).toInt()
                    val read = raf.read(buffer, 0, requested)
                    if (read <= 0) {
                        throw EOFException("Source file changed or ended before transfer completed")
                    }
                    val chunkBytes = buffer.copyOfRange(0, read)
                    val bytesToSend = if (crypto != null) crypto.encrypt(chunkBytes) else chunkBytes
                    out.writeInt(bytesToSend.size)
                    out.write(bytesToSend)
                    sent += read
                    onProgress(sent, totalBytes)
                }

                out.writeInt(0)
                out.flush()
            }
        }
    }

    /**
     * Starts a TCP receiver. Suspends on Dispatchers.Default.
     */
    suspend fun startReceiver(
        port: Int,
        outputDir: File,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {}
    ): Unit = withContext(Dispatchers.Default) {
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(outputDir.exists() || outputDir.mkdirs()) {
            "Could not create output directory: ${outputDir.absolutePath}"
        }
        require(outputDir.isDirectory && outputDir.canWrite()) {
            "Output path is not a writable directory: ${outputDir.absolutePath}"
        }

        val workers = Executors.newFixedThreadPool(maxConcurrentReceivers, ThreadFactory { task ->
            Thread(task, "pulsemesh-file-worker-${workerCounter.incrementAndGet()}").apply { isDaemon = true }
        })

        val server = ServerSocket()
        server.reuseAddress = false
        server.bind(InetSocketAddress(port))
        require(receiverSockets.putIfAbsent(port, server) == null) {
            server.close()
            workers.shutdownNow()
            "A receiver is already running on port $port"
        }

        try {
            while (!Thread.currentThread().isInterrupted && !server.isClosed) {
                val client = try {
                    server.accept()
                } catch (error: SocketException) {
                    if (!server.isClosed) onError(error)
                    break
                }

                launch {
                    client.use { socket ->
                        try {
                            handleClient(socket, outputDir, onFileComplete)
                        } catch (error: Exception) {
                            onError(error)
                        }
                    }
                }
            }
        } finally {
            receiverSockets.remove(port, server)
            try { server.close() } catch (_: Exception) {}
            workers.shutdownNow()
        }
    }

    /** Stops accepting new transfers on [port]. */
    fun stopReceiver(port: Int) {
        receiverSockets.remove(port)?.let { runCatching { it.close() } }
    }

    private fun handleClient(
        socket: Socket,
        outputDir: File,
        onFileComplete: (File) -> Unit
    ) {
        socket.soTimeout = socketTimeoutMs
        socket.tcpNoDelay = true

        val input = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())

        val nameLength = input.readInt()
        require(nameLength in 1..MAX_FILENAME_BYTES) { "Invalid filename length: $nameLength" }

        val nameBytes = ByteArray(nameLength)
        input.readFully(nameBytes)
        val suppliedName = String(nameBytes, StandardCharsets.UTF_8)
        require(suppliedName.isNotBlank() && suppliedName != "." && suppliedName != "..") {
            "Invalid filename"
        }
        require(suppliedName == File(suppliedName).name && !suppliedName.contains('/') && !suppliedName.contains('\\')) {
            "Path components are not allowed in transferred filenames"
        }

        val totalBytes = input.readLong()
        require(totalBytes in 0L..maxFileSizeBytes) {
            "Invalid or oversized transfer length: $totalBytes"
        }

        // Mode byte: 0x00 = full file transfer, 0x01 = chunk request (swarm download)
        val mode = input.readByte()

        if (mode.toInt() == 0x01) {
            // ---- Chunk request (swarm download) ----
            val chunkOffset = input.readLong()
            val chunkLength = input.readInt()
            val maxChunk = if (crypto != null) chunkSizeBytes + SessionCryptoEngine.NONCE_SIZE_BYTES + 16 else chunkSizeBytes
            require(chunkLength in 1..maxChunk) { "Invalid chunk length: $chunkLength" }

            val targetFile2 = File(outputDir, suppliedName).canonicalFile
            require(targetFile2.parentFile == outputDir.canonicalFile) {
                "Target file resolves outside the output directory"
            }
            require(targetFile2.isFile && targetFile2.canRead()) {
                "File not available for chunk serving: $suppliedName"
            }

            val fileSize = targetFile2.length()
            require(chunkOffset in 0L until fileSize) { "Chunk offset out of range" }
            val actualLength = Math.min(chunkLength.toLong(), fileSize - chunkOffset).toInt()

            RandomAccessFile(targetFile2, "r").use { raf ->
                raf.seek(chunkOffset)
                val buffer = ByteArray(actualLength)
                input.readFully(buffer) // consume any padding if sender sent more
                val chunkBytes = raf.read(buffer)
                val toSend = if (crypto != null) crypto.encrypt(buffer.copyOfRange(0, chunkBytes)) else buffer.copyOfRange(0, chunkBytes)
                out.writeInt(toSend.size)
                out.write(toSend)
                out.flush()
            }
            return
        }

        // ---- Full file transfer (mode 0x00) ----
        if (mode.toInt() != 0x00) {
            throw IOException("Invalid transfer mode: $mode")
        }

        val expectedSha256 = input.readNBytes(32) // 32-byte SHA-256 hash

        val targetFile = File(outputDir, suppliedName).canonicalFile
        require(targetFile.parentFile == outputDir.canonicalFile) {
            "Target file resolves outside the output directory"
        }

        val partialFile = File(outputDir, "$suppliedName.part").canonicalFile
        require(partialFile.parentFile == outputDir.canonicalFile) {
            "Partial file resolves outside the output directory"
        }

        val existingBytes = if (partialFile.isFile) partialFile.length() else 0L
        val resumeOffset = if (existingBytes <= totalBytes) existingBytes else 0L

        out.writeLong(resumeOffset)
        out.flush()

        val sha256 = java.security.MessageDigest.getInstance("SHA-256")

        RandomAccessFile(partialFile, "rw").use { raf ->
            raf.setLength(resumeOffset)
            raf.seek(resumeOffset)
            var received = resumeOffset

            while (received < totalBytes) {
                val chunkLength = input.readInt()
                val maxChunk = if (crypto != null) chunkSizeBytes + SessionCryptoEngine.NONCE_SIZE_BYTES + 16 else chunkSizeBytes
                require(chunkLength in 1..maxChunk) { "Invalid chunk length: $chunkLength" }
                // When encrypting, the wire chunk is larger than the plaintext chunk
                // (nonce + GCM tag overhead), so skip the plaintext-size bound check.
                // Integrity is verified by SHA-256 after the transfer completes.
                if (crypto == null) {
                    require(chunkLength.toLong() <= totalBytes - received) {
                        "Chunk exceeds declared file length"
                    }
                }

                val buffer = ByteArray(chunkLength)
                input.readFully(buffer)
                val plaintext = if (crypto != null) crypto.decrypt(buffer) else buffer
                raf.write(plaintext)
                sha256.update(plaintext)
                received += plaintext.size.toLong()
            }

            // Require the explicit terminator after exactly the declared number of bytes.
            require(input.readInt() == 0) { "Missing transfer terminator" }
            raf.fd.sync()
        }

        // Verify SHA-256 (only for full file transfers)
        if (mode.toInt() == 0x00) {
            val actualSha256 = sha256.digest()
            if (!actualSha256.contentEquals(expectedSha256)) {
                partialFile.delete()
                throw IOException("SHA-256 integrity check failed: file may be corrupted or tampered")
            }

            if (targetFile.exists()) {
                require(targetFile.delete()) { "Could not replace existing file: ${targetFile.absolutePath}" }
            }
            require(partialFile.renameTo(targetFile)) {
                "Could not finalize received file: ${targetFile.absolutePath}"
            }
            onFileComplete(targetFile)
        }
    }

    /**
     * Requests a specific byte range [offset, offset + length) of [file] from a peer running
     * [startReceiver]. Used by [swarmDownload] to fetch chunks from multiple peers in parallel.
     *
     * Returns the raw plaintext chunk bytes (decrypted if [crypto] is configured).
     */
    suspend fun sendChunk(
        host: String,
        port: Int,
        file: File,
        offset: Long,
        length: Int
    ): ByteArray = withContext(Dispatchers.Default) {
        require(host.isNotBlank()) { "Host must not be blank" }
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(file.exists() && file.isFile && file.canRead()) {
            "File is missing or unreadable: ${file.absolutePath}"
        }
        require(offset >= 0L) { "Offset must not be negative" }
        require(length > 0) { "Length must be positive" }

        val nameBytes = file.name.toByteArray(StandardCharsets.UTF_8)
        require(nameBytes.size <= MAX_FILENAME_BYTES) { "Filename is too long" }

        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.tcpNoDelay = true

            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())

            // Chunk request: filename, mode=0x01, offset, length
            out.writeInt(nameBytes.size)
            out.write(nameBytes)
            out.writeByte(0x01) // chunk request mode
            out.writeLong(offset)
            out.writeInt(length)
            out.flush()

            val chunkLength = input.readInt()
            require(chunkLength > 0) { "Invalid chunk length: $chunkLength" }
            val buffer = ByteArray(chunkLength)
            input.readFully(buffer)
            val plaintext = if (crypto != null) crypto.decrypt(buffer) else buffer
            plaintext
        }
    }

    /**
     * Swarm download: downloads [fileName] from multiple peers in parallel, writing chunks
     * to [outputFile] at the correct offsets, then verifies [expectedSha256].
     *
     * Peers are contacted concurrently; each peer serves one chunk at a time via
     * [sendChunk]. Chunks are [chunkSizeBytes] bytes (except possibly the last).
     *
     * Returns the completed [outputFile].
     */
    suspend fun swarmDownload(
        peers: List<DiscoveredPeer>,
        fileName: String,
        outputFile: File,
        totalSize: Long,
        expectedSha256: ByteArray,
        chunkSize: Int = DEFAULT_CHUNK_SIZE_BYTES
    ): File = withContext(Dispatchers.Default) {
        require(peers.isNotEmpty()) { "At least one peer is required for swarm download" }
        require(totalSize > 0L) { "Total size must be positive" }
        require(expectedSha256.size == 32) { "SHA-256 must be 32 bytes" }

        outputFile.parentFile?.mkdirs()

        // Divide file into chunks
        val chunkCount = ((totalSize + chunkSize - 1) / chunkSize).toInt()
        val chunks = mutableListOf<Pair<Long, Int>>() // (offset, length)
        var remaining = totalSize
        var offset = 0L
        while (remaining > 0L) {
            val len = Math.min(chunkSize.toLong(), remaining).toInt()
            chunks.add(offset to len)
            remaining -= len
            offset += len
        }

        // Shared state for coordinating chunk assignment
        val nextChunkIndex = AtomicInteger(0)
        val sha256 = java.security.MessageDigest.getInstance("SHA-256")
        val lock = Any()

        // Pre-allocate output file
        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.setLength(totalSize)
        }

        // Download all chunks concurrently using coroutineScope
        coroutineScope {
            val jobs = peers.map { peer ->
                async {
                    while (true) {
                        val idx = nextChunkIndex.getAndIncrement()
                        if (idx >= chunks.size) break

                        val (chunkOffset, chunkLen) = chunks[idx]
                        try {
                            val chunkBytes = sendChunk(
                                host = peer.deviceAddress,
                                port = MeshProtocol.DEFAULT_MEDIA_TCP_PORT,
                                file = File(outputFile.parentFile, fileName),
                                offset = chunkOffset,
                                length = chunkLen
                            )

                            synchronized(lock) {
                                RandomAccessFile(outputFile, "rw").use { raf ->
                                    raf.seek(chunkOffset)
                                    raf.write(chunkBytes)
                                }
                                sha256.update(chunkBytes)
                            }
                        } catch (e: Exception) {
                            // Chunk failed; re-queue it for another peer
                            nextChunkIndex.decrementAndGet()
                        }
                    }
                }
            }
            jobs.awaitAll()
        }

        // Verify SHA-256
        val actualSha256 = sha256.digest()
        if (!actualSha256.contentEquals(expectedSha256)) {
            outputFile.delete()
            throw IOException("Swarm download SHA-256 integrity check failed")
        }

        outputFile
    }

    override fun close() {
        receiverSockets.keys.toList().forEach(::stopReceiver)
    }

    private fun launch(block: () -> Unit) {
        // Simple launcher for background thread (used by startReceiver)
        Thread(block).apply { isDaemon = true; start() }
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 64 * 1024
        const val MAX_CHUNK_SIZE_BYTES = 1024 * 1024
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000
        const val DEFAULT_MAX_CONCURRENT_RECEIVERS = 4
        const val MAX_FILENAME_BYTES = 255
    }
}
