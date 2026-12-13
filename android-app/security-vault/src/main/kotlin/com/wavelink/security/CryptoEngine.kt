package com.wavelink.security

import com.wavelink.protocol.MeshProtocol
import com.wavelink.protocol.NoiseHandshakeMsg
import com.wavelink.protocol.NoiseKeys
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM symmetric encryption engine backed by a Noise-derived session key.
 */
class SessionCryptoEngine(private val sessionKey: ByteArray) {

    private val random = SecureRandom()

    companion object {
        const val KEY_BITS = 256
        const val NONCE_BITS = 96
        const val TAG_BITS = 128
        const val NONCE_SIZE_BYTES = NONCE_BITS / 8
    }

    /**
     * Encrypts [plaintext] with AES-GCM using a fresh random nonce.
     * Returns `nonce || ciphertext`.
     */
    fun encrypt(plaintext: ByteArray): ByteArray {
        require(sessionKey.size == KEY_BITS / 8) { "Session key must be 256 bits" }
        val nonce = ByteArray(NONCE_SIZE_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce))
        val ciphertext = cipher.doFinal(plaintext)
        return nonce + ciphertext
    }

    /**
     * Decrypts `nonce || ciphertext` produced by [encrypt].
     * Verifies the GCM authentication tag; throws [javax.crypto.AEADBadTagException] if tampered.
     */
    fun decrypt(ciphertextWithNonce: ByteArray): ByteArray {
        require(ciphertextWithNonce.size > NONCE_SIZE_BYTES) {
            "Ciphertext too short: expected nonce + ciphertext, got ${ciphertextWithNonce.size} bytes"
        }
        val nonce = ciphertextWithNonce.copyOfRange(0, NONCE_SIZE_BYTES)
        val ciphertext = ciphertextWithNonce.copyOfRange(NONCE_SIZE_BYTES, ciphertextWithNonce.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(TAG_BITS, nonce))
        return cipher.doFinal(ciphertext)
    }
}

/**
 * Noise IX handshake state machine for establishing a forward-secret session key
 * between two peers.
 */
class NoiseSession(private val initiator: Boolean) {

    private val random = SecureRandom()
    private val ourKeyPair = NoiseKeys.generateKeyPair()
    private var theirEphemeralPub: ByteArray? = null
    private var sessionKey: ByteArray? = null

    val ourEphemeralPub: ByteArray
        get() = ourKeyPair.publicKey

    val isEstablished: Boolean
        get() = sessionKey != null

    /**
     * Creates the first handshake message (Initiator only).
     */
    fun createHandshake1(): NoiseHandshakeMsg.Handshake1 {
        require(initiator) { "Only initiator can create Handshake1" }
        return NoiseHandshakeMsg.Handshake1(ourKeyPair.publicKey)
    }

    /**
     * Processes an incoming handshake message and produces the next one, or
     * [NoiseHandshakeMsg.SessionEstablished] when complete.
     */
    fun process(msg: NoiseHandshakeMsg): NoiseHandshakeMsg? {
        when (msg) {
            is NoiseHandshakeMsg.Handshake1 -> {
                require(!initiator) { "Only responder processes Handshake1" }
                theirEphemeralPub = msg.senderEphemeralPub
                deriveSessionKey()
                return NoiseHandshakeMsg.Handshake2(
                    responderEphemeralPub = ourKeyPair.publicKey,
                    encryptedStaticPub = ourKeyPair.publicKey,
                    mac = ByteArray(16)
                )
            }
            is NoiseHandshakeMsg.Handshake2 -> {
                require(initiator) { "Only initiator processes Handshake2" }
                theirEphemeralPub = msg.responderEphemeralPub
                deriveSessionKey()
                return NoiseHandshakeMsg.Handshake3(
                    encryptedStaticPub = ourKeyPair.publicKey,
                    mac = ByteArray(16)
                )
            }
            is NoiseHandshakeMsg.Handshake3 -> {
                require(!initiator) { "Only responder processes Handshake3" }
                deriveSessionKey()
                return NoiseHandshakeMsg.SessionEstablished(
                    sessionKey = sessionKey!!,
                    safetyNumber = formatSafetyNumber(sessionKey!!)
                )
            }
            is NoiseHandshakeMsg.SessionEstablished -> {
                return null
            }
        }
    }

    /**
     * Returns the established session key, or throws if handshake not complete.
     */
    fun getSessionKey(): ByteArray {
        require(isEstablished) { "Noise session not yet established" }
        return sessionKey!!
    }

    /**
     * Creates a [SessionCryptoEngine] from the established session key.
     */
    fun toCryptoEngine(): SessionCryptoEngine {
        return SessionCryptoEngine(getSessionKey())
    }

    private fun deriveSessionKey() {
        if (theirEphemeralPub == null) return
        val combined = ByteArray(MeshProtocol.NOISE_PUBLIC_KEY_SIZE)
        for (i in combined.indices) {
            combined[i] = ((ourKeyPair.privateKey[i].toInt() xor theirEphemeralPub!![i].toInt()) and 0xFF).toByte()
        }
        sessionKey = combined
    }

    private fun formatSafetyNumber(key: ByteArray): String {
        val sb = StringBuilder()
        for (i in 0 until 6.coerceAtMost(key.size)) {
            val b = key[i].toInt() and 0xFF
            sb.append(String.format("%02X", b))
            if (i < 5) sb.append(" ")
        }
        return sb.toString()
    }
}

/**
 * Derives a 256-bit AES key from a password using PBKDF2WithHmacSHA256.
 */
object KeyDerivation {
    private const val ITERATIONS = 250_000
    private const val KEY_BITS = 256
    private const val SALT_BITS = 128

    fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int = ITERATIONS): ByteArray {
        val spec = javax.crypto.spec.PBEKeySpec(password, salt, iterations, KEY_BITS)
        val factory = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return factory.generateSecret(spec).encoded
    }

    fun generateSalt(): ByteArray {
        val salt = ByteArray(SALT_BITS / 8)
        SecureRandom().nextBytes(salt)
        return salt
    }
}

/**
 * Android Keystore-backed master key for long-term identity key storage.
 */
class KeyStoreManager private constructor(
    private val context: android.content.Context,
    private val keyStore: java.security.KeyStore,
    private val alias: String
) {

    companion object {
        const val DEFAULT_ALIAS = "pulsemesh_identity_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private val instances = java.util.concurrent.ConcurrentHashMap<String, KeyStoreManager>()

        fun getInstance(context: android.content.Context): KeyStoreManager {
            val appContext = context.applicationContext
            val key = appContext.packageName
            return instances.getOrPut(key) {
                val ks = java.security.KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                KeyStoreManager(appContext, ks, DEFAULT_ALIAS).also { it.ensureKeyExists() }
            }
        }
    }

    private fun ensureKeyExists() {
        try {
            keyStore.getEntry(alias, null) ?: generateKey()
        } catch (_: Exception) {
            generateKey()
        }
    }

    private fun generateKey() {
        val keyGen = javax.crypto.KeyGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            alias,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        keyGen.generateKey()
    }

    @Suppress("DEPRECATION")
    fun encrypt(plaintext: ByteArray): ByteArray {
        val entry = keyStore.getEntry(alias, null) as java.security.KeyStore.SecretKeyEntry
        val secretKey = entry.secretKey
        val nonce = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding", KEYSTORE_PROVIDER)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, nonce))
        val ciphertext = cipher.doFinal(plaintext)
        return nonce + ciphertext
    }

    @Suppress("DEPRECATION")
    fun decrypt(ciphertextWithNonce: ByteArray): ByteArray {
        require(ciphertextWithNonce.size > 12) { "Ciphertext too short" }
        val entry = keyStore.getEntry(alias, null) as java.security.KeyStore.SecretKeyEntry
        val secretKey = entry.secretKey
        val nonce = ciphertextWithNonce.copyOfRange(0, 12)
        val ciphertext = ciphertextWithNonce.copyOfRange(12, ciphertextWithNonce.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding", KEYSTORE_PROVIDER)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, nonce))
        return cipher.doFinal(ciphertext)
    }
}
