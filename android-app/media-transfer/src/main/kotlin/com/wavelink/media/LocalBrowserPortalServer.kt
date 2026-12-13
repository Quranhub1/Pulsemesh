package com.wavelink.media

import com.wavelink.protocol.MeshProtocol
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Read-only, unauthenticated HTTP portal. Start only on a trusted local network. */
class LocalBrowserPortalServer(
    private val sharedDir: File,
    private val port: Int = MeshProtocol.DEFAULT_WEB_PORTAL_PORT
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: java.net.ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientExecutor: ThreadPoolExecutor? = null

    @Synchronized
    fun start() {
        if (running.get()) return
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        require(sharedDir.exists() || sharedDir.mkdirs()) { "Could not create shared directory" }
        require(sharedDir.isDirectory) { "Shared path is not a directory" }
        val socket = java.net.ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(java.net.InetSocketAddress(port))
            val executor = ThreadPoolExecutor(
                4, 4, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(16),
                ThreadFactory { task -> Thread(task, "wavelink-browser-client").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy()
            )
            serverSocket = socket
            clientExecutor = executor
            running.set(true)
            acceptThread = Thread({ acceptClients(socket, executor) }, "wavelink-browser-portal").apply {
                isDaemon = true
                start()
            }
        } catch (error: Exception) {
            running.set(false)
            runCatching { socket.close() }
            clientExecutor?.shutdownNow()
            clientExecutor = null
            serverSocket = null
            throw error
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        clientExecutor?.shutdownNow()
        clientExecutor = null
    }

    override fun close() = stop()
    fun isRunning(): Boolean = running.get()

    fun getLocalIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
        for (networkInterface in interfaces) {
            try {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.inetAddresses) {
                    if (!address.isLoopbackAddress && address is Inet4Address) result.add(address.hostAddress)
                }
            } catch (_: SocketException) {
                // Interfaces may disappear during Wi-Fi transitions.
            }
        }
        return result.distinct().sorted()
    }

    private fun acceptClients(socket: java.net.ServerSocket, executor: ThreadPoolExecutor) {
        while (running.get() && !socket.isClosed) {
            try {
                val client = socket.accept()
                try {
                    executor.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            } catch (_: SocketException) {
                if (!running.get()) break
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun handleClient(client: java.net.Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 15_000
                val input = sock.getInputStream()
                val out = BufferedOutputStream(sock.getOutputStream())
                val requestLine = readHttpLine(input, 4096) ?: return
                val parts = requestLine.split(' ', limit = 3)
                if (parts.size != 3 || (parts[2] != "HTTP/1.1" && parts[2] != "HTTP/1.0")) {
                    sendText(out, 400, "Bad Request", "Malformed HTTP request.")
                    return
                }
                val method = parts[0]
                if (method != "GET" && method != "PUT") {
                    sendText(out, 405, "Method Not Allowed", "Only GET and PUT are supported.")
                    return
                }
                val headers = mutableMapOf<String, String>()
                var count = 0
                while (true) {
                    val line = readHttpLine(input, 8192)
                    if (line == null) {
                        sendText(out, 400, "Bad Request", "Incomplete HTTP headers.")
                        return
                    }
                    if (line.isEmpty()) break
                    val colonIdx = line.indexOf(':')
                    if (++count > 32 || colonIdx <= 0) {
                        sendText(out, 400, "Bad Request", "Invalid HTTP headers.")
                        return
                    }
                    headers[line.substring(0, colonIdx).trim().lowercase()] = line.substring(colonIdx + 1).trim()
                }
                val target = parts[1]
                if (!target.startsWith("/") || target.startsWith("//")) {
                    sendText(out, 400, "Bad Request", "Invalid request target.")
                    return
                }
                val decoded = try {
                    URLDecoder.decode(target.substringBefore('?').substringBefore('#').replace("+", "%2B"),
                        StandardCharsets.UTF_8.name())
                } catch (_: IllegalArgumentException) {
                    sendText(out, 400, "Bad Request", "Invalid URL encoding.")
                    return
                }
                when {
                    method == "PUT" && decoded.startsWith("/upload/") -> {
                        val fileName = decoded.removePrefix("/upload/")
                        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L
                        serveUpload(out, input, fileName, contentLength)
                    }
                    decoded == "/" || decoded == "/index.html" -> serveIndex(out)
                    decoded.startsWith("/download/") -> serveDownload(out, decoded.removePrefix("/download/"))
                    else -> sendText(out, 404, "Not Found", "Requested resource was not found.")
                }
            } catch (_: Exception) {
                // Malformed requests and client disconnects must not terminate the listener.
            }
        }
    }

    private fun serveIndex(out: OutputStream) {
        val root = sharedDir.canonicalFile
        val files = root.listFiles()?.filter {
            runCatching { it.isFile && it.canonicalFile.parentFile == root }.getOrDefault(false)
        }?.sortedBy { it.name.lowercase() }.orEmpty()
        val rows = buildString {
            if (files.isEmpty()) append("<li>No files shared yet.</li>")
            for (file in files) {
                val name = java.net.URLEncoder.encode(file.name, StandardCharsets.UTF_8.name()).replace("+", "%20")
                val label = escapeHtml(file.name)
                val size = file.length() / 1024.0
                append("<li><a href=\"/download/$name\">$label</a> ")
                append("<small>(" + String.format(java.util.Locale.ROOT, "%.1f", size) + " KB)</small></li>")
            }
        }
        val html = """
            <!doctype html><html lang="en"><head>
            <meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Local Wi-Fi Media Portal</title>
            <style>
            body { font-family: system-ui,sans-serif; margin: 20px; background: #f8fafc; color: #0f172a; }
            h1 { font-size: 1.25rem; } ul { padding-left: 20px; line-height: 1.8; overflow-wrap: anywhere; }
            a { color: #1d4ed8; text-decoration: none; font-weight: 600; }
            </style></head><body><h1>Local Wi-Fi Shared Media</h1>
            <p>Offline transfer over local Wi-Fi — zero mobile data used.</p><ul>$rows</ul></body></html>
        """.trimIndent()
        sendResponse(out, 200, "OK", "text/html; charset=utf-8", html.toByteArray(StandardCharsets.UTF_8))
    }

    private fun serveDownload(out: OutputStream, name: String) {
        if (name.isBlank() || name == "." || name == ".." || name.contains('/') ||
            name.contains('\\') || name.any { it == '\u0000' }) {
            sendText(out, 400, "Bad Request", "Invalid file path.")
            return
        }
        val root = sharedDir.canonicalFile
        val file = File(root, name).canonicalFile
        if (file.parentFile != root || !file.isFile || !file.canRead()) {
            sendText(out, 404, "Not Found", "File not found.")
            return
        }
        val safeName = file.name.map {
            if (it.code in 0x20..0x7E && it != '"' && it != '\\' && it != ';') it else '_'
        }.joinToString("").ifBlank { "download" }
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${mimeType(file.name)}\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        FileInputStream(file).use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (read > 0) out.write(buffer, 0, read)
            }
        }
        out.flush()
    }

    /**
     * Handles PUT /upload/<filename>. Writes the request body to a file in [sharedDir].
     *
     * Path traversal is blocked: only plain filenames are accepted. Content-Length is
     * enforced to prevent unbounded writes. Existing files are overwritten.
     */
    private fun serveUpload(out: OutputStream, input: InputStream, name: String, contentLength: Long) {
        if (name.isBlank() || name == "." || name == ".." || name.contains('/') ||
            name.contains('\\') || name.any { it == '\u0000' }) {
            sendText(out, 400, "Bad Request", "Invalid file name.")
            return
        }
        if (contentLength <= 0L) {
            sendText(out, 411, "Length Required", "Content-Length header is required.")
            return
        }
        if (contentLength > MAX_UPLOAD_BYTES) {
            sendText(out, 413, "Payload Too Large", "File exceeds $MAX_UPLOAD_BYTES bytes.")
            return
        }

        val root = sharedDir.canonicalFile
        val targetFile = File(root, name).canonicalFile
        if (targetFile.parentFile != root) {
            sendText(out, 400, "Bad Request", "Invalid file path.")
            return
        }

        try {
            FileOutputStream(targetFile).use { fos ->
                var remaining = contentLength
                val buffer = ByteArray(64 * 1024)
                while (remaining > 0L) {
                    val toRead = Math.min(buffer.size.toInt(), remaining.toInt())
                    val read = input.read(buffer, 0, toRead)
                    if (read < 0) {
                        sendText(out, 400, "Bad Request", "Connection closed before upload completed.")
                        return@use
                    }
                    fos.write(buffer, 0, read)
                    remaining -= read
                }
            }
            val body = "Uploaded: $name (${contentLength} bytes)\n".toByteArray(StandardCharsets.UTF_8)
            sendResponse(out, 200, "OK", "text/plain; charset=utf-8", body)
        } catch (e: Exception) {
            targetFile.delete()
            sendText(out, 500, "Internal Server Error", "Upload failed: ${e.message ?: "unknown"}")
        }
    }

    private fun sendText(out: OutputStream, code: Int, status: String, message: String) =
        sendResponse(out, code, status, "text/plain; charset=utf-8", message.toByteArray(StandardCharsets.UTF_8))

    private fun sendResponse(out: OutputStream, code: Int, status: String, type: String, body: ByteArray) {
        val headers = "HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    private fun readHttpLine(input: InputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) break
            if (value != '\r'.code) {
                require(bytes.size() < maxBytes) { "HTTP line too long" }
                bytes.write(value)
            }
        }
        return bytes.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun mimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "pdf" -> "application/pdf"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    private fun escapeHtml(value: String): String = buildString(value.length) {
        for (ch in value) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }

    companion object {
        const val MAX_UPLOAD_BYTES: Long = 1024L * 1024L * 1024L // 1 GB
    }
}
