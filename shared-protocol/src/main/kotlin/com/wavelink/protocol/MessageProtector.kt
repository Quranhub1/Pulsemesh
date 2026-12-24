package com.wavelink.protocol

/** Protects application message plaintext before it is placed in a relay envelope. */
interface MessageProtector {
    fun protect(plaintext: ByteArray, associatedData: ByteArray): ByteArray

    fun unprotect(ciphertext: ByteArray, associatedData: ByteArray): ByteArray?
}

/** AES-256-GCM message protector using a caller-supplied 256-bit key. */
class AesGcmMessageProtector(key: ByteArray) : MessageProtector {
    private val cipher = AesGcmAtRestCodec(key)

    override fun protect(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        cipher.encrypt(plaintext, associatedData)

    override fun unprotect(ciphertext: ByteArray, associatedData: ByteArray): ByteArray? =
        runCatching { cipher.decrypt(ciphertext, associatedData) }.getOrNull()
}