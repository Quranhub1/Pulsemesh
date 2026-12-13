package com.wavelink.security

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.random.Random

/**
 * AES-GCM symmetric encryption engine for Pulsemesh.
 *
 * Every encryption uses a fresh 96-bit nonce prepended to the ciphertext, so the
 * same plaintext never produces the same ciphertext twice. A 128-bit authentication
 * tag is appended by the GCM mode and verified on decryption — any tampering
 * causes a [javax.crypto.AEADBadTagException].
 *
 * Keys are 256-bit AES keys generated with a [SecureRandom]. This class is
 * stateless and thread-safe: create one instance and reuse it.
 */
class CryptoEngine private constructor(private val secretKey: SecretKey) {

    private val random = SecureRandom()

    companion object {
        const val KEY_BITS = 256
        const val NONCE_BITS = 96
        const val TAG_BITS = 128
        const val NONCE_SIZE_BYTES = NONCE_BITS / 8

        /** Creates a [CryptoEngine] backed by a randomly generated 256-bit AES key. */
        fun withRandomKey(): CryptoEngine {
            return CryptoEngine(KeyGenerator.getInstance("AES").apply { init(KEY_BITS) }.generateKey())
        }

        /** Creates a [CryptoEngine] from a raw 256-bit key (32 bytes). */
        fun withKey(keyBytes: ByteArray): CryptoEngine {
            require(keyBytes.size == KEY_BITS / 8) {
                "AES-256 key must be exactly ${KEY_BITS / 8} bytes, got ${keyBytes.size}"
            }
            return CryptoEngine(javax.crypto.spec.SecretKeySpec(keyBytes, "AES"))
        }
    }

    /**
     * Generates a fresh 256-bit AES key.
     */
    fun generateKey(): SecretKey {
        return KeyGenerator.getInstance("AES").apply { init(KEY_BITS) }.generateKey()
    }

    /**
     * Encrypts [plaintext] with AES-GCM using a fresh random nonce.
     *
     * Returns `nonce || ciphertext` (the nonce is prepended so decryption can
     * recover it). The GCM authentication tag is appended inside the ciphertext
     * by the Cipher and verified on decryption.
     */
    fun encrypt(plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_SIZE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plaintext)
        return nonce + ciphertext
    }

    /**
     * Decrypts data produced by [encrypt].
     *
     * Expects `nonce || ciphertext` format. Verifies the GCM authentication tag;
     * throws [javax.crypto.AEADBadTagException] if the data has been tampered with
     * or the key is wrong.
     */
    fun decrypt(ciphertextWithNonce: ByteArray): ByteArray {
        require(ciphertextWithNonce.size > NONCE_SIZE_BYTES) {
            "Ciphertext too short: expected nonce + ciphertext, got ${ciphertextWithNonce.size} bytes"
        }
        val nonce = ciphertextWithNonce.copyOfRange(0, NONCE_SIZE_BYTES)
        val ciphertext = ciphertextWithNonce.copyOfRange(NONCE_SIZE_BYTES, ciphertextWithNonce.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_BITS, nonce))
        return cipher.doFinal(ciphertext)
    }
}

/**
 * Derives a 256-bit AES key from a password using PBKDF2WithHmacSHA256.
 *
 * Use [deriveKey] when you need to turn a user-supplied passphrase into an encryption
 * key. Always pair it with a random [salt] and store the salt alongside the ciphertext.
 */
object KeyDerivation {

    private const val ITERATIONS = 250_000
    private const val KEY_BITS = 256
    private const val SALT_BITS = 128

    /**
     * Derives a 256-bit key from [password] using [salt] and [iterations] rounds of
     * PBKDF2WithHmacSHA256.
     */
    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(password, salt, iterations, KEY_BITS)
        val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    /**
     * Generates a random 128-bit salt suitable for use with [deriveKey].
     */
    fun generateSalt(): ByteArray {
        val salt = ByteArray(SALT_BITS / 8)
        SecureRandom().nextBytes(salt)
        return salt
    }
}
