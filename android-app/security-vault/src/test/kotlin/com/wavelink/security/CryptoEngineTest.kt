package com.wavelink.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoEngineTest {

    @Test
    fun encryptDecryptRoundtrip() {
        val key = ByteArray(32) { 0x42 }
        val crypto = SessionCryptoEngine(key)
        val plaintext = "Hello, offline mesh world!".toByteArray()

        val ciphertext = crypto.encrypt(plaintext)
        val decrypted = crypto.decrypt(ciphertext)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun encryptProducesDifferentCiphertextEachTime() {
        val key = ByteArray(32) { 0x42 }
        val crypto = SessionCryptoEngine(key)
        val plaintext = "deterministic plaintext".toByteArray()

        val ciphertext1 = crypto.encrypt(plaintext)
        val ciphertext2 = crypto.encrypt(plaintext)

        assertNotEquals(ciphertext1.contentToString(), ciphertext2.contentToString())
    }

    @Test
    fun ciphertextIncludesNoncePrefix() {
        val key = ByteArray(32) { 0x42 }
        val crypto = SessionCryptoEngine(key)
        val plaintext = "test".toByteArray()

        val ciphertext = crypto.encrypt(plaintext)

        assertEquals(12, SessionCryptoEngine.NONCE_SIZE_BYTES)
        assertTrue(ciphertext.size > SessionCryptoEngine.NONCE_SIZE_BYTES)
    }

    @Test
    fun tamperedCiphertextThrows() {
        val key = ByteArray(32) { 0x42 }
        val crypto = SessionCryptoEngine(key)
        val plaintext = "tamper me".toByteArray()

        val ciphertext = crypto.encrypt(plaintext).toMutableList()
        val idx = SessionCryptoEngine.NONCE_SIZE_BYTES
        ciphertext[idx] = ((ciphertext[idx].toInt() xor 0xFF) and 0xFF).toByte()
        val tampered = ciphertext.toTypedArray()
        val tamperedBytes = ByteArray(tampered.size) { tampered[it] }

        var threw = false
        try {
            crypto.decrypt(tamperedBytes)
        } catch (_: javax.crypto.AEADBadTagException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun wrongKeyFailsDecryption() {
        val crypto1 = SessionCryptoEngine(ByteArray(32) { 0x42 })
        val crypto2 = SessionCryptoEngine(ByteArray(32) { 0x43 })
        val plaintext = "wrong key test".toByteArray()

        val ciphertext = crypto1.encrypt(plaintext)

        var threw = false
        try {
            crypto2.decrypt(ciphertext)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun emptyPlaintextEncrypts() {
        val key = ByteArray(32) { 0x42 }
        val crypto = SessionCryptoEngine(key)
        val ciphertext = crypto.encrypt(ByteArray(0))
        val decrypted = crypto.decrypt(ciphertext)

        assertEquals(0, decrypted.size)
    }
}
