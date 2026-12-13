package com.wavelink.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Manages a long-lived AES-256 master key in the Android Keystore.
 *
 * The key never leaves the Keystore in plaintext: encryption and decryption are
 * performed inside the Keystore (or TEE-backed hardware when available). Use this
 * to protect the master key that wraps per-session [CryptoEngine] keys.
 *
 * Requires API 23+. Falls back to software-backed keystore on devices without
 * hardware support.
 */
class KeyStoreManager private constructor(
    private val context: Context,
    private val keyStore: KeyStore,
    private val alias: String
) {

    companion object {
        const val DEFAULT_ALIAS = "pulsemesh_master_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val GCM_NONCE_SIZE = 12 // bytes
        const val GCM_TAG_SIZE = 16 // bytes

        private val instances = java.util.concurrent.ConcurrentHashMap<String, KeyStoreManager>()

        /**
         * Gets (creating if necessary) a [KeyStoreManager] for [context].
         * Instances are cached per application context.
         */
        fun getInstance(context: Context): KeyStoreManager {
            val appContext = context.applicationContext
            val key = appContext.packageName
            return instances.getOrPut(key) {
                val ks = java.security.KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                val manager = KeyStoreManager(appContext, ks, DEFAULT_ALIAS)
                manager.ensureKeyExists()
                manager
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
        val keyGen = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        keyGen.generateKey()
    }

    /**
     * Encrypts [plaintext] using the keystore-backed key with AES-GCM.
     *
     * Returns `nonce || ciphertext`. The keystore performs the AEAD operation,
     * so the plaintext is never exposed outside the Keystore/TEE.
     */
    @Suppress("DEPRECATION")
    fun encrypt(plaintext: ByteArray): ByteArray {
        val entry = keyStore.getEntry(alias, null) as KeyStore.SecretKeyEntry
        val secretKey = entry.secretKey
        val nonce = ByteArray(GCM_NONCE_SIZE).apply { java.security.SecureRandom().nextBytes(this) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding", KEYSTORE_PROVIDER)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_SIZE * 8, nonce))
        val ciphertext = cipher.doFinal(plaintext)
        return nonce + ciphertext
    }

    /**
     * Decrypts `nonce || ciphertext` produced by [encrypt].
     *
     * Verifies the GCM authentication tag; throws if tampered or wrong key.
     */
    @Suppress("DEPRECATION")
    fun decrypt(ciphertextWithNonce: ByteArray): ByteArray {
        require(ciphertextWithNonce.size > GCM_NONCE_SIZE) {
            "Ciphertext too short: expected nonce + ciphertext"
        }
        val entry = keyStore.getEntry(alias, null) as KeyStore.SecretKeyEntry
        val secretKey = entry.secretKey
        val nonce = ciphertextWithNonce.copyOfRange(0, GCM_NONCE_SIZE)
        val ciphertext = ciphertextWithNonce.copyOfRange(GCM_NONCE_SIZE, ciphertextWithNonce.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding", KEYSTORE_PROVIDER)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_SIZE * 8, nonce))
        return cipher.doFinal(ciphertext)
    }
}
