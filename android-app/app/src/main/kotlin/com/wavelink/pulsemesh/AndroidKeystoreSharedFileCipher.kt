package com.wavelink.pulsemesh

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import com.wavelink.media.SharedFileCipher

/**
 * Shared-file encryption backed by a non-exportable AES-256 key in the Android Keystore.
 *
 * The key is generated once on first use and never leaves the device/keystore. Files keep a
 * self-describing header and a per-file GCM nonce, so ciphertext cannot be replayed across
 * files or renamed without authentication.
 */
class AndroidKeystoreSharedFileCipher(
    private val alias: String = "pulsemesh-shared-file-key"
) : SharedFileCipher() {
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(): SecretKey {
        val existing = keyStore.getEntry(alias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    override fun createCipher(mode: Int, aad: ByteArray, iv: ByteArray?): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (iv == null) {
            cipher.init(mode, key())
        } else {
            cipher.init(mode, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        cipher.updateAAD(aad)
        return cipher
    }

    companion object {
        private const val GCM_TAG_BITS = 128
    }
}