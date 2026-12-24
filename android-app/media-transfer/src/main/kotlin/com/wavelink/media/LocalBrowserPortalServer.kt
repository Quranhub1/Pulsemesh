package com.wavelink.media

import com.wavelink.protocol.MeshProtocol
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Read-only, token-protected HTTP portal. Start only on a trusted local network. */
class LocalBrowserPortalServer(
    private val sharedDir: File,
    private val port: Int = MeshProtocol.DEFAULT_WEB_PORTAL_PORT,
    private val bindAddress: String? = null,
    private val tokenTtlMs: Long = DEFAULT_TOKEN_TTL_MS,
    private val maxRequestsPerMinute: Int = DEFAULT_MAX_REQUESTS_PER_MINUTE,
    private val fileCipher: SharedFileCipher? = null,
    private val aadForFile: (File) -> ByteArray = { it.name.toByteArray() },
    private val useTls: Boolean = false,
    private val tlsCertificateOverride: X509Certificate? = null,
    private val tlsPrivateKeyOverride: PrivateKey? = null
) : AutoCloseable {
    @Volatile private var activeCertificate: X509Certificate? = null

    val isTls: Boolean get() = useTls
    val tlsCertificate: X509Certificate? get() = activeCertificate ?: tlsCertificateOverride
    private val running = AtomicBoolean(false)
    /** Per-instance bearer secret; share it only with devices allowed to access this portal. */
    val accessToken: String = ByteArray(32).also(SecureRandom()::nextBytes)
        .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    private val tokenExpiresAtMs = System.currentTimeMillis() + tokenTtlMs
    private val requestWindows = ConcurrentHashMap<String, RequestWindow>()
    @Volatile private var serverSocket: java.net.ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientExecutor: ThreadPoolExecutor? = null

    @Synchronized
    fun start() {
        if (running.get()) return
        require(port in 0..65535) { "Port must be between 0 and 65535" }
        require(sharedDir.exists() || sharedDir.mkdirs()) { "Could not create shared directory" }
        require(sharedDir.isDirectory) { "Shared path is not a directory" }
        val socket = if (useTls) createTlsServerSocket(port, bindAddress) else java.net.ServerSocket()
        try {
            if (!useTls) {
                socket.reuseAddress = true
                val bindHost = bindAddress?.let { InetAddress.getByName(it) }
                socket.bind(
                    if (bindHost != null) java.net.InetSocketAddress(bindHost, port)
                    else java.net.InetSocketAddress(port)
                )
            }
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

    /** The actual bound port (useful when constructed with port 0). */
    val actualPort: Int get() = serverSocket?.localPort ?: -1

    fun getLocalIpv4Addresses(): List<String> {
        val result = mutableListOf<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
        for (networkInterface in interfaces) {
            try {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.inetAddresses) {
                    if (!address.isLoopbackAddress && address is Inet4Address) address.hostAddress?.let { result.add(it) }
                }
            } catch (_: SocketException) {
                // Interfaces may disappear during Wi-Fi transitions.
            }
        }
        return result.distinct().sorted()
    }

    private fun createTlsServerSocket(port: Int, bindAddress: String?): SSLServerSocket {
        val certificate: X509Certificate
        val privateKey: PrivateKey
        if (tlsCertificateOverride != null && tlsPrivateKeyOverride != null) {
            certificate = tlsCertificateOverride
            privateKey = tlsPrivateKeyOverride
        } else {
            val pair = SelfSignedCertificate.generate(
                getLocalIpv4Addresses() + listOfNotNull(bindAddress)
            )
            certificate = pair.first
            privateKey = pair.second
            activeCertificate = certificate
        }
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        keyStore.setKeyEntry("portal", privateKey, CharArray(0), arrayOf(certificate))
        val keyManagerFactory = javax.net.ssl.KeyManagerFactory.getInstance(
            javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()
        )
        keyManagerFactory.init(keyStore, null)
        val context = SSLContext.getInstance("TLS")
        context.init(keyManagerFactory.keyManagers, null, null)
        val socket = context.serverSocketFactory.createServerSocket(
            port,
            50,
            bindAddress?.let { InetAddress.getByName(it) }
        ) as SSLServerSocket
        socket.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.3")
        return socket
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
                if (parts[0] != "GET") {
                    sendText(out, 405, "Method Not Allowed", "Only GET is supported.")
                    return
                }
                val clientIp = runCatching { client.inetAddress?.hostAddress.orEmpty() }.getOrDefault("unknown")
                if (!allowRequest(clientIp)) {
                    sendTooManyRequests(out)
                    return
                }
                if (System.currentTimeMillis() >= tokenExpiresAtMs) {
                    sendText(out, 401, "Unauthorized", "Portal access expired; restart the portal for a new token.")
                    return
                }
                val headers = LinkedHashMap<String, String>()
                var count = 0
                while (true) {
                    val line = readHttpLine(input, 8192)
                    if (line == null) {
                        sendText(out, 400, "Bad Request", "Incomplete HTTP headers.")
                        return
                    }
                    if (line.isEmpty()) break
                    if (++count > 32 || line.indexOf(':') <= 0) {
                        sendText(out, 400, "Bad Request", "Invalid HTTP headers.")
                        return
                    }
                    val separator = line.indexOf(':')
                    val name = line.substring(0, separator).trim().lowercase()
                    val value = line.substring(separator + 1).trim()
                    if (name == "range") headers["range"] = value
                }
                val target = parts[1]
                if (!target.startsWith("/") || target.startsWith("//")) {
                    sendText(out, 400, "Bad Request", "Invalid request target.")
                    return
                }
                val tokenValues = target.substringAfter('?', "").split('&')
                    .filter { it.startsWith("token=") }
                val suppliedToken = tokenValues.singleOrNull()?.substringAfter('=')?.let {
                    runCatching { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }.getOrNull()
                }
                val authorized = suppliedToken != null && MessageDigest.isEqual(
                    accessToken.toByteArray(StandardCharsets.UTF_8),
                    suppliedToken.toByteArray(StandardCharsets.UTF_8)
                )
                if (!authorized) {
                    sendText(out, 401, "Unauthorized", "A valid portal access token is required.")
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
                    decoded == "/" || decoded == "/index.html" -> serveIndex(out)
                    decoded.startsWith("/download/") ->
                        serveDownload(out, decoded.removePrefix("/download/"), headers["range"])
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
                val size = displaySize(file) / 1024.0
                append("<li><a href=\"/download/$name?token=$accessToken\">$label</a> ")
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

    private fun serveDownload(out: OutputStream, name: String, rangeHeader: String?) {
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
        if (fileCipher != null) {
            val cipher = fileCipher
            val header = runCatching { cipher.peek(file) }.getOrNull()
            if (header != null) {
                serveEncryptedDownload(out, file, header, rangeHeader)
                return
            }
            if (cipher.looksEncrypted(file)) {
                sendText(out, 500, "Internal Server Error", "Shared file is corrupt or truncated.")
                return
            }
        }
        val totalLength = file.length()
        val range = parseRange(rangeHeader, totalLength)
        if (range == null) {
            sendFullFile(out, file, safeName, totalLength)
            return
        }
        if (range is RangeSpec.Invalid) {
            sendRangeError(out, totalLength)
            return
        }
        val responseRange = range as RangeSpec.Single
        val start = responseRange.start
        val end = responseRange.end
        val contentLength = end - start + 1
        val headers = buildString {
            append("HTTP/1.1 206 Partial Content\r\n")
            append("Content-Type: ${mimeType(file.name)}\r\n")
            append("Content-Length: $contentLength\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Range: bytes $start-$end/$totalLength\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        streamRange(out, file, start, contentLength)
    }

    private fun serveEncryptedDownload(
        out: OutputStream,
        file: File,
        header: SharedFileHeader,
        rangeHeader: String?
    ) {
        val cipher = fileCipher ?: return
        val total = header.plaintextSize
        val aad = aadForFile(file)
        val range = parseRange(rangeHeader, total)
        if (range == null) {
            sendEncryptedFull(out, file, header, aad)
            return
        }
        if (range is RangeSpec.Invalid) {
            sendRangeError(out, total)
            return
        }
        val responseRange = range as RangeSpec.Single
        val start = responseRange.start
        val end = responseRange.end
        val contentLength = end - start + 1
        val headers = buildString {
            append("HTTP/1.1 206 Partial Content\r\n")
            append("Content-Type: ${mimeType(file.name)}\r\n")
            append("Content-Length: $contentLength\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Range: bytes $start-$end/$total\r\n")
            append("Content-Disposition: attachment; filename=\"${safeFileName(file)}\"\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        cipher.decryptStream(file.inputStream(), aad).use { input ->
            skipFully(input, start)
            copyRange(input, out, contentLength)
        }
        out.flush()
    }

    private fun sendEncryptedFull(
        out: OutputStream,
        file: File,
        header: SharedFileHeader,
        aad: ByteArray
    ) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${mimeType(file.name)}\r\n")
            append("Content-Length: ${header.plaintextSize}\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Disposition: attachment; filename=\"${safeFileName(file)}\"\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        fileCipher!!.decryptStream(file.inputStream(), aad).use { input ->
            copyRange(input, out, header.plaintextSize)
        }
        out.flush()
    }

    private fun safeFileName(file: File): String = file.name.map {
        if (it.code in 0x20..0x7E && it != '"' && it != '\\' && it != ';') it else '_'
    }.joinToString("").ifBlank { "download" }

    private fun displaySize(file: File): Long {
        val cipher = fileCipher ?: return file.length()
        return runCatching { cipher.peek(file)?.plaintextSize }.getOrNull() ?: file.length()
    }

    private fun copyRange(input: InputStream, out: OutputStream, contentLength: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = contentLength
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Encrypted stream ended before the requested range")
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun skipFully(input: InputStream, offset: Long) {
        var remaining = offset
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Encrypted stream ended before the requested offset")
            remaining -= read
        }
    }

    private fun sendFullFile(out: OutputStream, file: File, safeName: String, totalLength: Long) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${mimeType(file.name)}\r\n")
            append("Content-Length: $totalLength\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Disposition: attachment; filename=\"$safeName\"\r\n")
            append("X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        streamRange(out, file, 0L, totalLength)
    }

    private fun streamRange(out: OutputStream, file: File, start: Long, contentLength: Long) {
        FileInputStream(file).use { stream ->
            stream.channel.position(start)
            val buffer = ByteArray(64 * 1024)
            var remaining = contentLength
            while (remaining > 0) {
                val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) break
                out.write(buffer, 0, read)
                remaining -= read
            }
        }
        out.flush()
    }

    private sealed interface RangeSpec {
        data class Single(val start: Long, val end: Long) : RangeSpec
        data object Invalid : RangeSpec
    }

    /**
     * Parses a single HTTP byte range. Multi-range requests are intentionally not supported and
     * fall back to a full representation (the client can issue separate requests).
     */
    private fun parseRange(header: String?, totalLength: Long): RangeSpec? {
        if (header == null) return null
        val value = header.trim()
        if (!value.startsWith("bytes=", ignoreCase = true)) return RangeSpec.Invalid
        val spec = value.substring("bytes=".length).trim()
        if (spec.isEmpty()) return RangeSpec.Invalid
        if (spec.contains(',')) return null // Multi-range: serve the full representation.
        val parts = spec.split('-')
        if (parts.size != 2) return RangeSpec.Invalid
        val first = parts[0].trim()
        val last = parts[1].trim()
        return when {
            first.isEmpty() -> {
                val suffixLength = last.toLongOrNull() ?: return RangeSpec.Invalid
                if (suffixLength <= 0 || totalLength == 0L) return RangeSpec.Invalid
                val start = (totalLength - suffixLength).coerceAtLeast(0L)
                RangeSpec.Single(start, totalLength - 1)
            }
            else -> {
                val start = first.toLongOrNull() ?: return RangeSpec.Invalid
                val end = if (last.isEmpty()) totalLength - 1 else last.toLongOrNull() ?: return RangeSpec.Invalid
                if (totalLength == 0L || start < 0L || end < start || start >= totalLength) {
                    RangeSpec.Invalid
                } else {
                    RangeSpec.Single(start, minOf(end, totalLength - 1))
                }
            }
        }
    }

    private fun sendRangeError(out: OutputStream, totalLength: Long) {
        val headers = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
            "Content-Range: bytes */$totalLength\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Length: 0\r\n" +
            "X-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        runCatching {
            out.write(headers.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
        }
    }

    private fun sendText(out: OutputStream, code: Int, status: String, message: String) =
        sendResponse(out, code, status, "text/plain; charset=utf-8", message.toByteArray(StandardCharsets.UTF_8))

    private fun sendResponse(out: OutputStream, code: Int, status: String, type: String, body: ByteArray) {
        val headers = "HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'\r\n" +
            "Referrer-Policy: no-referrer\r\n" +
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

    private fun allowRequest(clientIp: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (maxRequestsPerMinute <= 0) return true
        val current = requestWindows[clientIp]
        val window = if (current == null || nowMs - current.startMs >= RATE_LIMIT_WINDOW_MS) {
            RequestWindow(nowMs, 1)
        } else {
            RequestWindow(current.startMs, current.count + 1)
        }
        requestWindows[clientIp] = window
        return window.count <= maxRequestsPerMinute
    }

    private fun sendTooManyRequests(out: OutputStream) =
        sendText(out, 429, "Too Many Requests", "Rate limit exceeded. Try again shortly.")

    private data class RequestWindow(val startMs: Long, val count: Int)

    companion object {
        private const val DEFAULT_TOKEN_TTL_MS = 30L * 60L * 1000L
        private const val DEFAULT_MAX_REQUESTS_PER_MINUTE = 60
        private const val RATE_LIMIT_WINDOW_MS = 60_000L
    }
}
