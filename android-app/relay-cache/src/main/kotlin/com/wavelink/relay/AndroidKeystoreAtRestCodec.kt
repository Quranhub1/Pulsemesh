package com.wavelink.relay

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.wavelink.protocol.AtRestCodec
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore-backed [AtRestCodec] for relay payloads.
 *
 * The AES-256 key is generated in and remains non-exportable from the Android Keystore. The
 * persisted format is a 12-byte GCM nonce followed by ciphertext and tag, matching
 * [com.wavelink.protocol.AesGcmAtRestCodec] so the wrapper can use either implementation.
 *
 * The key survives app updates but is removed when app data is uninstalled. Back up the key
 * through Android's Keystore backup policy or use a server-side key if data must survive.
 */
class AndroidKeystoreAtRestCodec(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : AtRestCodec {
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(associatedData)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        require(ciphertext.size > NONCE_BYTES + TAG_BYTES) {
            "At-rest ciphertext is too short"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(TAG_BITS, ciphertext.copyOfRange(0, NONCE_BYTES))
        )
        cipher.updateAAD(associatedData)
        return cipher.doFinal(ciphertext.copyOfRange(NONCE_BYTES, ciphertext.size))
    }

    private fun getOrCreateKey(): SecretKey {
        val existing = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "pulsemesh_relay_atrest_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = 16
    }
}