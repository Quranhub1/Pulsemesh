package com.wavelink.media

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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import com.wavelink.security.CryptoEngine

/**
 * Length-prefixed TCP file transfer with byte-offset resume support and optional
 * per-chunk AES-GCM encryption.
 *
 * Wire format (without encryption):
 *  sender -> receiver: filename length (Int), UTF-8 filename, file length (Long)
 *  receiver -> sender: resume offset (Long)
 *  sender -> receiver: repeated chunk length (Int), chunk bytes; zero length ends transfer
 *
 * Wire format (with encryption via [crypto]):
 *  Each chunk's payload is encrypted before sending: nonce (12 bytes) || ciphertext.
 *  The chunk length prefix refers to the encrypted byte count.
 *
 * Files are written to a ".part" staging file and renamed only after the declared number
 * of bytes has arrived. This avoids exposing incomplete files as completed downloads.
 *
 * This protocol does not authenticate peers. Use an authenticated transport and a
 * cryptographic digest before treating received files as trusted.
 */
class ChunkedFileTransfer(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val maxConcurrentReceivers: Int = DEFAULT_MAX_CONCURRENT_RECEIVERS,
    private val crypto: CryptoEngine? = null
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
     * Sends [file] to a receiver. The receiver's reported offset is used to resume a
     * previous partial transfer.
     */
    fun sendFile(
        host: String,
        port: Int,
        file: File,
        onProgress: (bytesSent: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ) {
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

        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), socketTimeoutMs)
            socket.soTimeout = socketTimeoutMs
            socket.tcpNoDelay = true

            val out = DataOutputStream(socket.getOutputStream())
            val input = DataInputStream(socket.getInputStream())

            out.writeInt(nameBytes.size)
            out.write(nameBytes)
            out.writeLong(totalBytes)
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
                    val requested = minOf(chunkSizeBytes.toLong(), totalBytes - sent).toInt()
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
     * Starts a TCP receiver. Call [stopReceiver] with the same port to stop the accept loop.
     * The returned thread is the accept-loop thread; individual client transfers run on a
     * bounded worker pool.
     */
    fun startReceiver(
        port: Int,
        outputDir: File,
        onFileComplete: (File) -> Unit,
        onError: (Exception) -> Unit = {}
    ): Thread {
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(outputDir.exists() || outputDir.mkdirs()) {
            "Could not create output directory: ${outputDir.absolutePath}"
        }
        require(outputDir.isDirectory && outputDir.canWrite()) {
            "Output path is not a writable directory: ${outputDir.absolutePath}"
        }

        val workers = Executors.newFixedThreadPool(maxConcurrentReceivers, ThreadFactory { task ->
            Thread(task, "pulsemesh-file-worker-${workerCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        })

        val server = ServerSocket()
        server.reuseAddress = false
        server.bind(InetSocketAddress(port))
        check(receiverSockets.putIfAbsent(port, server) == null) {
            server.close()
            workers.shutdownNow()
            "A receiver is already running on port $port"
        }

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
                                try {
                                    handleClient(socket, outputDir, onFileComplete)
                                } catch (error: Exception) {
                                    onError(error)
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
        }, "pulsemesh-file-receiver-$port").apply {
            isDaemon = true
            start()
        }
    }

    /** Closes the listening socket and stops accepting new transfers on [port]. */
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

        val targetFile = File(outputDir, suppliedName).canonicalFile
        require(targetFile.parentFile == outputDir.canonicalFile) {
            "Target file resolves outside the output directory"
        }

        // Staging is kept separate from the final file. A same-name partial file can resume.
        val partialFile = File(outputDir, "$suppliedName.part").canonicalFile
        require(partialFile.parentFile == outputDir.canonicalFile) {
            "Partial file resolves outside the output directory"
        }

        val existingBytes = if (partialFile.isFile) partialFile.length() else 0L
        val resumeOffset = if (existingBytes <= totalBytes) existingBytes else 0L

        out.writeLong(resumeOffset)
        out.flush()

        RandomAccessFile(partialFile, "rw").use { raf ->
            raf.setLength(resumeOffset)
            raf.seek(resumeOffset)
            var received = resumeOffset

            while (received < totalBytes) {
                val chunkLength = input.readInt()
                val maxChunk = if (crypto != null) chunkSizeBytes + CryptoEngine.NONCE_SIZE_BYTES + 16 else chunkSizeBytes
                require(chunkLength in 1..maxChunk) {
                    "Invalid chunk length: $chunkLength"
                }
                // When encrypting, the wire chunk is larger than the plaintext chunk
                // (nonce + GCM tag overhead), so skip the plaintext-size bound check.
                if (crypto == null) {
                    require(chunkLength.toLong() <= totalBytes - received) {
                        "Chunk exceeds declared file length"
                    }
                }

                val buffer = ByteArray(chunkLength)
                input.readFully(buffer)
                val plaintext = if (crypto != null) crypto.decrypt(buffer) else buffer
                raf.write(plaintext)
                received += plaintext.size.toLong()
            }

            // Require the explicit terminator after exactly the declared number of bytes.
            require(input.readInt() == 0) { "Missing transfer terminator" }
            raf.fd.sync()
        }

        if (targetFile.exists()) {
            require(targetFile.delete()) { "Could not replace existing file: ${targetFile.absolutePath}" }
        }
        require(partialFile.renameTo(targetFile)) {
            "Could not finalize received file: ${targetFile.absolutePath}"
        }
        onFileComplete(targetFile)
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
    }
}
