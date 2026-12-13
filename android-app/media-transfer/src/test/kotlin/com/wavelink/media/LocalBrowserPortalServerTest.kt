package com.wavelink.media

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket

class LocalBrowserPortalServerTest {
    @Test
    fun portalRejectsRequestsWithoutTokenAndServesAuthorizedIndex() {
        val directory = createTempDir(prefix = "pulsemesh-portal-test")
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalBrowserPortalServer(directory, port)
        try {
            server.start()

            val unauthorized = request(port, "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            assertTrue(unauthorized.startsWith("HTTP/1.1 401 Unauthorized"))

            val authorized = request(
                port,
                "GET /?token=${server.accessToken} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            )
            assertTrue(authorized.startsWith("HTTP/1.1 200 OK"))
            assertTrue(authorized.contains("Local Wi-Fi Shared Media"))
        } finally {
            server.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun browserDownloadLinksRetainTheAccessToken() {
        val directory = createTempDir(prefix = "pulsemesh-portal-test")
        File(directory, "sample.txt").writeText("pulsemesh")
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalBrowserPortalServer(directory, port)
        try {
            server.start()
            val response = request(
                port,
                "GET /?token=${server.accessToken} HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            )
            assertTrue(response.contains("/download/sample.txt?token=${server.accessToken}"))
        } finally {
            server.close()
            directory.deleteRecursively()
        }
    }

    private fun request(port: Int, request: String): String =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            socket.getInputStream().bufferedReader(Charsets.UTF_8).readText()
        }
}
