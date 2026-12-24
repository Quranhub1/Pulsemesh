package com.wavelink.protocol

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Converts plaintext into ciphertext that is meaningless without the key.
 *
 * The format is a 12-byte random GCM nonce followed by the AES-256-GCM ciphertext and tag.
 * Associated data is authenticated but not encrypted; callers should include stable identifiers
 * so ciphertext cannot be moved between cache entries or contexts.
 */
interface AtRestCodec {
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray

    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray
}

class AesGcmAtRestCodec(private val key: ByteArray) : AtRestCodec {
    init {
        require(key.size == 16 || key.size == 24 || key.size == 32) {
            "At-rest AES key must be 128, 192, or 256 bits"
        }
    }

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associatedData)
        return nonce + cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        require(ciphertext.size > NONCE_BYTES + TAG_BYTES) {
            "At-rest ciphertext is too short"
        }
        val nonce = ciphertext.copyOfRange(0, NONCE_BYTES)
        val sealed = ciphertext.copyOfRange(NONCE_BYTES, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associatedData)
        return cipher.doFinal(sealed)
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = 16

        /** Generates a fresh random 256-bit key for tests or key provisioning. */
        fun randomKey(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)
    }
}