package com.wavelink.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class LocalBrowserPortalServerTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun servesFilesWithHeadersAndRequiresToken() {
        val sharedDir = temporaryFolder.newFolder("shared")
        File(sharedDir, "hello.txt").writeText("hello portal")
        val portal = LocalBrowserPortalServer(
            sharedDir,
            port = 0,
            bindAddress = "127.0.0.1",
            tokenTtlMs = 60_000L,
            maxRequestsPerMinute = 1_000
        )
        try {
            portal.start()
            val port = portal.actualPort
            assertTrue("Portal did not start", port > 0)

            val response = get(port, "/?token=${portal.accessToken}")
            assertEquals(200, response.code)
            assertTrue(response.body.contains("hello.txt"))
            assertNotNull(response.headers["Content-Security-Policy"])
            assertEquals("no-referrer", response.headers["Referrer-Policy"])

            val download = get(port, "/download/hello.txt?token=${portal.accessToken}")
            assertEquals(200, download.code)
            assertTrue(download.body.contains("hello portal"))

            assertEquals(401, get(port, "/").code)
            val traversal = get(port, "/download/../secret.txt?token=${portal.accessToken}")
            assertTrue("Traversal should be rejected, was ${traversal.code}", traversal.code in listOf(400, 403, 404))
        } finally {
            portal.stop()
        }
    }

    @Test
    fun byteRangesAreServedWithContentRangeAndValidation() {
        val sharedDir = temporaryFolder.newFolder("shared")
        val payload = "0123456789abcdefghij".toByteArray()
        File(sharedDir, "range.bin").writeBytes(payload)
        val portal = LocalBrowserPortalServer(
            sharedDir,
            port = 0,
            bindAddress = "127.0.0.1",
            tokenTtlMs = 60_000L,
            maxRequestsPerMinute = 1_000
        )
        try {
            portal.start()
            val port = portal.actualPort
            val base = "/download/range.bin?token=${portal.accessToken}"

            val full = get(port, base)
            assertEquals(200, full.code)
            assertEquals(payload.size.toString(), full.headers["Content-Length"])
            assertEquals("bytes", full.headers["Accept-Ranges"])
            assertArrayEquals(payload, full.body.toByteArray())

            val first = get(port, base, mapOf("Range" to "bytes=0-4"))
            assertEquals(206, first.code)
            assertEquals("bytes 0-4/20", first.headers["Content-Range"])
            assertEquals("5", first.headers["Content-Length"])
            assertEquals("01234", first.body)

            val suffix = get(port, base, mapOf("Range" to "bytes=-3"))
            assertEquals(206, suffix.code)
            assertEquals("bytes 17-19/20", suffix.headers["Content-Range"])
            assertEquals("hij", suffix.body)

            val openEnded = get(port, base, mapOf("Range" to "bytes=17-"))
            assertEquals(206, openEnded.code)
            assertEquals("bytes 17-19/20", openEnded.headers["Content-Range"])
            assertEquals("hij", openEnded.body)

            val unsatisfiable = get(port, base, mapOf("Range" to "bytes=100-200"))
            assertEquals(416, unsatisfiable.code)
            assertEquals("bytes */20", unsatisfiable.headers["Content-Range"])

            val malformed = get(port, base, mapOf("Range" to "items=0-1"))
            assertEquals(416, malformed.code)

            val multiRange = get(port, base, mapOf("Range" to "bytes=0-1,3-4"))
            assertEquals(200, multiRange.code)
            assertEquals(payload.size.toString(), multiRange.headers["Content-Length"])
        } finally {
            portal.stop()
        }
    }

    @Test
    fun expiredTokenIsRejected() {
        val sharedDir = temporaryFolder.newFolder("shared")
        File(sharedDir, "hello.txt").writeText("expired")
        val portal = LocalBrowserPortalServer(
            sharedDir,
            port = 0,
            bindAddress = "127.0.0.1",
            tokenTtlMs = -1_000L,
            maxRequestsPerMinute = 1_000
        )
        try {
            portal.start()
            val response = get(portal.actualPort, "/?token=${portal.accessToken}")
            assertEquals(401, response.code)
            assertTrue(response.body.contains("expired", ignoreCase = true))
        } finally {
            portal.stop()
        }
    }

    @Test
    fun rateLimitIsEnforced() {
        val sharedDir = temporaryFolder.newFolder("shared")
        File(sharedDir, "hello.txt").writeText("limited")
        val portal = LocalBrowserPortalServer(
            sharedDir,
            port = 0,
            bindAddress = "127.0.0.1",
            tokenTtlMs = 60_000L,
            maxRequestsPerMinute = 2
        )
        try {
            portal.start()
            val port = portal.actualPort
            assertEquals(200, get(port, "/?token=${portal.accessToken}").code)
            assertEquals(401, get(port, "/").code)
            assertEquals(429, get(port, "/?token=${portal.accessToken}").code)
        } finally {
            portal.stop()
        }
    }

    private data class HttpResponse(val code: Int, val body: String, val headers: Map<String, String>)

    private fun get(port: Int, path: String, headers: Map<String, String> = emptyMap()): HttpResponse {
        val connection = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection)
        connection.requestMethod = "GET"
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        val headers = connection.headerFields.orEmpty().mapValues { it.value.firstOrNull().orEmpty() }
        connection.disconnect()
        return HttpResponse(code, body, headers)
    }
}
