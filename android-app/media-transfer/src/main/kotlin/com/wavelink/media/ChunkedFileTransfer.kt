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
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Length-prefixed TCP file transfer with byte-offset resume support.
 *
 * Wire format:
 *  sender -> receiver: filename length (Int), UTF-8 filename, file length (Long)
 *  receiver -> sender: resume offset (Long)
 *  sender -> receiver: repeated chunk length (Int), chunk bytes; zero length ends transfer
 *
 * Files are written to a ".part" staging file and renamed only after the declared number
 * of bytes has arrived. This avoids exposing incomplete files as completed downloads.
 *
 * This protocol does not authenticate peers or verify file integrity. Use an authenticated
 * transport and a cryptographic digest before treating received files as trusted.
 */
class ChunkedFileTransfer(
    private val chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
    private val maxFileSizeBytes: Long = DEFAULT_MAX_FILE_SIZE_BYTES,
    private val socketTimeoutMs: Int = DEFAULT_SOCKET_TIMEOUT_MS,
    private val maxConcurrentReceivers: Int = DEFAULT_MAX_CONCURRENT_RECEIVERS
) : AutoCloseable {

    private val receiverSockets = ConcurrentHashMap<Int, ServerSocket>()
    private val activeTransfers = ConcurrentHashMap.newKeySet<String>()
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
            socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES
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
                    out.writeInt(read)
                    out.write(buffer, 0, read)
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

        // Bind and register before allocating the worker pool, so a failed bind or
        // duplicate port cannot leak an executor.
        val server = ServerSocket()
        server.reuseAddress = false
        server.bind(InetSocketAddress(port))
        check(receiverSockets.putIfAbsent(port, server) == null) {
            server.close()
            "A receiver is already running on port $port"
        }

        val workers = Executors.newFixedThreadPool(maxConcurrentReceivers, ThreadFactory { task ->
            Thread(task, "pulsemesh-file-worker-${workerCounter.incrementAndGet()}").apply {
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
        socket.sendBufferSize = SOCKET_BUFFER_SIZE_BYTES
                        socket.receiveBufferSize = SOCKET_BUFFER_SIZE_BYTES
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
        require(!targetFile.exists()) {
            "A file with this name already exists: ${targetFile.name}"
        }

        // Staging is kept separate from the final file. A same-name partial file can resume.
        val partialFile = File(outputDir, "$suppliedName.part").canonicalFile
        require(partialFile.parentFile == outputDir.canonicalFile) {
            "Partial file resolves outside the output directory"
        }
        val transferKey = partialFile.path
        check(activeTransfers.add(transferKey)) {
            "A transfer for this filename is already in progress"
        }

        try {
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
                    require(chunkLength in 1..chunkSizeBytes) {
                        "Invalid chunk length: $chunkLength"
                    }
                    require(chunkLength.toLong() <= totalBytes - received) {
                        "Chunk exceeds declared file length"
                    }

                    val buffer = ByteArray(chunkLength)
                    input.readFully(buffer)
                    raf.write(buffer)
                    received += chunkLength
                }

                // Require the explicit terminator after exactly the declared number of bytes.
                require(input.readInt() == 0) { "Missing transfer terminator" }
                raf.fd.sync()
            }

            // Files.move without REPLACE_EXISTING prevents a concurrent or pre-existing
            // destination from being silently overwritten.
            Files.move(partialFile.toPath(), targetFile.toPath())
            onFileComplete(targetFile)
        } finally {
            activeTransfers.remove(transferKey)
        }
    }

    override fun close() {
        receiverSockets.keys.toList().forEach(::stopReceiver)
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 1024 * 1024
        private const val SOCKET_BUFFER_SIZE_BYTES = 1024 * 1024
        const val MAX_CHUNK_SIZE_BYTES = 1024 * 1024
        const val DEFAULT_MAX_FILE_SIZE_BYTES = 2L * 1024 * 1024 * 1024
        const val DEFAULT_SOCKET_TIMEOUT_MS = 30_000
        const val DEFAULT_MAX_CONCURRENT_RECEIVERS = 4
        const val MAX_FILENAME_BYTES = 255
    }
}
