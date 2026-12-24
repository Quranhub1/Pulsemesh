package com.wavelink.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small Android-Keystore-backed AES-256-GCM envelope helper.
 *
 * The returned envelope is: format-version (1 byte) || IV (12 bytes) || ciphertext+tag.
 * Keys are non-exportable and scoped to this Android app installation.
 */
class DeviceKeyVault(
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) {
    init {
        require(keyAlias.isNotBlank()) { "Key alias must not be blank" }
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Plaintext exceeds the configured limit" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv
        check(iv.size == GCM_IV_BYTES) { "Unexpected AES-GCM IV size" }
        return ByteArray(1 + iv.size + ciphertext.size).also { envelope ->
            envelope[0] = FORMAT_VERSION
            System.arraycopy(iv, 0, envelope, 1, iv.size)
            System.arraycopy(ciphertext, 0, envelope, 1 + iv.size, ciphertext.size)
        }
    }

    fun decrypt(envelope: ByteArray): ByteArray {
        require(envelope.size >= MIN_ENVELOPE_BYTES) { "Encrypted envelope is truncated" }
        require(envelope[0] == FORMAT_VERSION) { "Unsupported encrypted envelope version" }
        val iv = envelope.copyOfRange(1, 1 + GCM_IV_BYTES)
        val ciphertext = envelope.copyOfRange(1 + GCM_IV_BYTES, envelope.size)
        require(ciphertext.size <= MAX_PLAINTEXT_BYTES + GCM_TAG_BYTES) {
            "Encrypted envelope exceeds the configured limit"
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    fun deleteKey() {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(keyAlias)) keyStore.deleteEntry(keyAlias)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(keyAlias, null) as? SecretKey)?.let { return it }

        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val DEFAULT_KEY_ALIAS = "pulsemesh.device.data.v1"
        private const val FORMAT_VERSION: Byte = 1
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val MIN_ENVELOPE_BYTES = 1 + GCM_IV_BYTES + GCM_TAG_BYTES
        private const val MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024
    }
}
