package com.wavelink.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class SharedFileCipherTest {
    private val key = ByteArray(32) { index -> (index * 7 + 1).toByte() }
    private val cipher = AesGcmSharedFileCipher(key)
    private val aad = "photo.jpg".toByteArray()

    @Test
    fun roundTripsAndRecordsPlaintextSize() {
        val plaintext = "hello encrypted shared file".toByteArray()
        val ciphertext = encrypt(plaintext)

        val headerFile = tempFile(ciphertext)
        assertNotNull("Encrypted header should be readable", cipher.peek(headerFile))
        val header = requireNotNull(cipher.peek(headerFile))
        assertEquals(plaintext.size.toLong(), header.plaintextSize)
        val output = ByteArrayOutputStream()
        cipher.decrypt(ByteArrayInputStream(ciphertext), output, aad)
        assertArrayEquals(plaintext, output.toByteArray())
    }

    @Test
    fun rejectsTamperedCiphertextAndWrongFilename() {
        val ciphertext = encrypt("secret payload".toByteArray())
        val tampered = ciphertext.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()

        assertThrows("Tampered tag should be rejected", Exception::class.java) {
            decrypt(tampered, aad)
        }
        assertThrows("Ciphertext bound to another name should be rejected", Exception::class.java) {
            decrypt(ciphertext, "other.jpg".toByteArray())
        }
    }

    @Test
    fun rejectsTruncatedAndEmptyCiphertext() {
        val ciphertext = encrypt("truncate me".toByteArray())
        assertThrows(Exception::class.java) { decrypt(ciphertext.copyOfRange(0, ciphertext.size - 1), aad) }
        assertThrows(Exception::class.java) { decrypt(byteArrayOf(), aad) }
        assertThrows(Exception::class.java) { decrypt(ciphertext.copyOfRange(0, 10), aad) }
    }

    @Test
    fun peekAndLookEncryptedDistinguishPlaintext() {
        val plain = tempFile("not a shared file".toByteArray())
        assertNull("Plaintext should not look like a shared file", cipher.peek(plain))
        assertFalse(cipher.looksEncrypted(plain))

        val encrypted = tempFile(encrypt("shared".toByteArray()))
        assertNotNull(cipher.peek(encrypted))
        assertTrue(cipher.looksEncrypted(encrypted))
    }

    @Test
    fun decryptStreamSupportsSeekingLikeARangeRequest() {
        val plaintext = ByteArray(4096) { index -> (index % 251).toByte() }
        val ciphertext = encrypt(plaintext)
        val stream = cipher.decryptStream(ByteArrayInputStream(ciphertext), aad)
        val skip = 1000
        var skipped = 0L
        val buffer = ByteArray(100)
        while (skipped < skip) {
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), skip - skipped).toInt())
            if (read < 0) error("Stream ended before skip")
            skipped += read
        }
        val output = ByteArrayOutputStream()
        val buffer2 = ByteArray(128)
        while (true) {
            val read = stream.read(buffer2)
            if (read < 0) break
            output.write(buffer2, 0, read)
        }
        assertArrayEquals(plaintext.copyOfRange(skip.toInt(), plaintext.size), output.toByteArray())
    }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        cipher.encrypt(ByteArrayInputStream(plaintext), output, aad, plaintext.size.toLong())
        return output.toByteArray()
    }

    private fun decrypt(ciphertext: ByteArray, aad: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        cipher.decrypt(ByteArrayInputStream(ciphertext), output, aad)
        return output.toByteArray()
    }

    private fun tempFile(bytes: ByteArray) = File.createTempFile("shared-file-cipher", ".bin").apply {
        deleteOnExit()
        writeBytes(bytes)
    }
}