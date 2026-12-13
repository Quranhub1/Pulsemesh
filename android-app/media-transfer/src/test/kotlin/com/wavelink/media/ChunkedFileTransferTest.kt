package com.wavelink.media

import com.wavelink.security.SessionCryptoEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking

class ChunkedFileTransferTest {

    private fun makeTempDir(): File {
        val tmp = File.createTempFile("chunk-test-", "")
        tmp.delete()
        val dir = File(tmp.absolutePath + "-dir")
        dir.mkdirs()
        return dir
    }

    private fun writeTestFile(dir: File, name: String, content: ByteArray): File {
        val file = File(dir, name)
        file.outputStream().use { it.write(content) }
        return file
    }

    @Test
    fun sendAndReceiveFileWithoutEncryption() = runBlocking {
        val dir = makeTempDir()
        val outputDir = File(dir, "output")
        outputDir.mkdirs()

        val sourceContent = "This is a test file for chunked transfer without encryption.".repeat(50).toByteArray()
        val sourceFile = writeTestFile(dir, "test.bin", sourceContent)

        runTransferTest(port = 19901, sourceFile = sourceFile, outputDir = outputDir, crypto = null) { received ->
            assertArrayEquals(sourceContent, received.readBytes())
        }
    }

    @Test
    fun sendAndReceiveFileWithEncryption() = runBlocking {
        val dir = makeTempDir()
        val outputDir = File(dir, "output2")
        outputDir.mkdirs()

        val sourceContent = "Encrypted chunked transfer test data.".repeat(100).toByteArray()
        val sourceFile = writeTestFile(dir, "secret.bin", sourceContent)

        val crypto = SessionCryptoEngine(ByteArray(32) { 0x42 })
        runTransferTest(port = 19902, sourceFile = sourceFile, outputDir = outputDir, crypto = crypto) { received ->
            assertArrayEquals(sourceContent, received.readBytes())
        }
    }

    private suspend fun runTransferTest(
        port: Int,
        sourceFile: File,
        outputDir: File,
        crypto: SessionCryptoEngine?,
        test: (File) -> Unit
    ) {
        val latch = CountDownLatch(1)
        var receivedFile: File? = null
        var receiverError: Throwable? = null

        val transfer = ChunkedFileTransfer(chunkSizeBytes = 512, crypto = crypto)

        val receiverThread = Thread({
            runBlocking {
                try {
                    transfer.startReceiver(
                        port = port,
                        outputDir = outputDir,
                        onFileComplete = { file ->
                            receivedFile = file
                            latch.countDown()
                        },
                        onError = { e ->
                            receiverError = e
                            e.printStackTrace()
                            latch.countDown()
                        }
                    )
                } catch (e: Exception) {
                    receiverError = e
                    e.printStackTrace()
                    latch.countDown()
                }
            }
        }, "chunked-receiver-$port")
        receiverThread.isDaemon = true
        receiverThread.start()

        Thread.sleep(1500)

        if (receiverError != null) {
            throw AssertionError("Receiver failed to start", receiverError)
        }

        try {
            transfer.sendFile(
                host = "127.0.0.1",
                port = port,
                file = sourceFile
            )
        } catch (e: Exception) {
            e.printStackTrace()
            throw AssertionError("Sender failed: ${e.message}", e)
        }

        val completed = latch.await(10, TimeUnit.SECONDS)
        transfer.stopReceiver(port)
        receiverThread.interrupt()

        if (!completed) {
            throw AssertionError("Transfer did not complete within timeout. Receiver error: $receiverError")
        }
        if (receivedFile == null) throw AssertionError("No file was received. Receiver error: $receiverError")

        test(receivedFile!!)
    }
}
