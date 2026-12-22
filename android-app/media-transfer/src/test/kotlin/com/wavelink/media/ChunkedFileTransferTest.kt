package com.wavelink.media

import java.io.EOFException
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule

class ChunkedFileTransferTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun transfersFileAndFinalizesIt() {
        val outputDir = temporaryFolder.newFolder("received")
        val source = temporaryFolder.newFile("payload.txt").apply {
            writeText("Pulsemesh resumable transfer test", StandardCharsets.UTF_8)
        }
        val port = availablePort()
        val completed = CountDownLatch(1)
        val transfer = ChunkedFileTransfer()

        try {
            transfer.startReceiver(
                port = port,
                outputDir = outputDir,
                onFileComplete = { completed.countDown() }
            )
            transfer.sendFile("127.0.0.1", port, source)

            assertTrue("Receiver did not finalize the file", completed.await(5, TimeUnit.SECONDS))
            val received = outputDir.resolve(source.name)
            assertTrue(received.isFile)
            assertArrayEquals(source.readBytes(), received.readBytes())
            assertTrue("Staging file should be removed after completion", !outputDir.resolve("${source.name}.part").exists())
        } finally {
            transfer.close()
        }
    }

    @Test
    fun refusesToOverwriteAnExistingFile() {
        val outputDir = temporaryFolder.newFolder("existing")
        val existing = outputDir.resolve("payload.txt").apply {
            writeText("keep this file", StandardCharsets.UTF_8)
        }
        val source = temporaryFolder.newFile("payload.txt").apply {
            writeText("replacement", StandardCharsets.UTF_8)
        }
        val port = availablePort()
        val transfer = ChunkedFileTransfer()

        try {
            transfer.startReceiver(
                port = port,
                outputDir = outputDir,
                onFileComplete = {}
            )

            try {
                transfer.sendFile("127.0.0.1", port, source)
                throw AssertionError("Expected the receiver to reject an existing destination")
            } catch (_: EOFException) {
                // The receiver rejects the destination before sending a resume offset.
            }

            assertEquals("keep this file", existing.readText(StandardCharsets.UTF_8))
        } finally {
            transfer.close()
        }
    }

    private fun availablePort(): Int =
        ServerSocket(0).use { it.localPort }
}
