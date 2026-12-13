package com.wavelink.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException

class CryptoEngineTest {

    @Test
    fun encryptDecryptRoundtrip() {
        val crypto = CryptoEngine.withRandomKey()
        val plaintext = "Hello, offline mesh world!".toByteArray()

        val ciphertext = crypto.encrypt(plaintext)
        val decrypted = crypto.decrypt(ciphertext)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun encryptProducesDifferentCiphertextEachTime() {
        val crypto = CryptoEngine.withRandomKey()
        val plaintext = "deterministic plaintext".toByteArray()

        val ciphertext1 = crypto.encrypt(plaintext)
        val ciphertext2 = crypto.encrypt(plaintext)

        assertNotEquals(ciphertext1.contentToString(), ciphertext2.contentToString())
    }

    @Test
    fun ciphertextIncludesNoncePrefix() {
        val crypto = CryptoEngine.withRandomKey()
        val plaintext = "test".toByteArray()

        val ciphertext = crypto.encrypt(plaintext)

        assertEquals(12, CryptoEngine.NONCE_SIZE_BYTES)
        assertTrue(ciphertext.size > CryptoEngine.NONCE_SIZE_BYTES)
    }

    @Test
    fun tamperedCiphertextThrows() {
        val crypto = CryptoEngine.withRandomKey()
        val plaintext = "tamper me".toByteArray()

        val ciphertext = crypto.encrypt(plaintext).toMutableList()
        // Flip a bit in the ciphertext portion (after the nonce)
        val idx = CryptoEngine.NONCE_SIZE_BYTES
        ciphertext[idx] = ((ciphertext[idx].toInt() xor 0xFF) and 0xFF).toByte()
        val tampered = ciphertext.toTypedArray() // Array<Byte>
        val tamperedBytes = ByteArray(tampered.size) { tampered[it] }

        var threw = false
        try {
            crypto.decrypt(tamperedBytes)
        } catch (_: AEADBadTagException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun wrongKeyFailsDecryption() {
        val crypto1 = CryptoEngine.withRandomKey()
        val crypto2 = CryptoEngine.withRandomKey()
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
        val crypto = CryptoEngine.withRandomKey()
        val ciphertext = crypto.encrypt(ByteArray(0))
        val decrypted = crypto.decrypt(ciphertext)

        assertEquals(0, decrypted.size)
    }
}
