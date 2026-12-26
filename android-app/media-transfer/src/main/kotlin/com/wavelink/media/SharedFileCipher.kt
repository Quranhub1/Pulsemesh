package com.wavelink.media

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec

/**
 * File-at-rest protection for shared and received media.
 *
 * The on-disk format is self-describing and authenticated:
 *
 * ```
 * offset  size  value
 * 0       4     magic "PMF1"
 * 4       1     format version (1)
 * 5       8     plaintext size (unsigned little-endian long)
 * 13      12    AES-GCM nonce
 * 25      n     ciphertext || 16-byte GCM tag
 * ```
 *
 * The filename is passed as AEAD associated data so a ciphertext cannot be renamed and
 * substituted. The key is supplied by the host: tests and JVM consumers can use a raw key,
 * while the Android app supplies a non-exportable Android Keystore AES key.
 *
 * Streams are deliberately streaming: a large file is never fully buffered in memory.
 */
abstract class SharedFileCipher {
    protected abstract fun createCipher(mode: Int, aad: ByteArray, iv: ByteArray?): Cipher

    fun encrypt(
        plaintext: InputStream,
        ciphertext: OutputStream,
        aad: ByteArray,
        plaintextSize: Long
    ) {
        require(plaintextSize >= 0L) { "plaintextSize must not be negative" }
        val cipher = createCipher(CIPHER_ENCRYPT_MODE, aad, null)
        val iv = cipher.iv
        require(iv.size == NONCE_BYTES) { "Unexpected GCM nonce size" }
        val bufferedCiphertext = java.io.BufferedOutputStream(ciphertext, STREAM_BUFFER_BYTES)
        bufferedCiphertext.write(MAGIC)
        bufferedCiphertext.write(VERSION)
        writeLong(bufferedCiphertext, plaintextSize)
        bufferedCiphertext.write(iv)
        CipherOutputStream(bufferedCiphertext, cipher).use { output ->
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            while (true) {
                val read = plaintext.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
            }
        }
    }

    fun decrypt(ciphertext: InputStream, plaintext: OutputStream, aad: ByteArray) {
        decryptStream(ciphertext, aad).use { input ->
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                plaintext.write(buffer, 0, read)
            }
        }
        plaintext.flush()
    }

    /**
     * Returns a stream that decrypts [ciphertext] after the 25-byte header. The caller must read
     * to EOF: the GCM tag is verified when the stream finishes.
     */
    fun decryptStream(ciphertext: InputStream, aad: ByteArray): InputStream {
        val buffered = BufferedInputStream(ciphertext, STREAM_BUFFER_BYTES)
        val header = readHeader(DataInputStream(buffered))
        val cipher = createCipher(CIPHER_DECRYPT_MODE, aad, header.nonce)
        return CipherInputStream(buffered, cipher)
    }

    /**
     * Returns the plaintext size and nonce for a shared file, or null when the file is not in
     * this format (for example a legacy unencrypted share). Throws if the header is malformed
     * or truncated.
     */
    fun peek(file: File): SharedFileHeader? {
        FileInputStream(file).use { input ->
            val buffer = ByteArray(HEADER_BYTES)
            val data = DataInputStream(BufferedInputStream(input, 256))
            val read = runCatching {
                var total = 0
                while (total < HEADER_BYTES) {
                    val count = data.read(buffer, total, HEADER_BYTES - total)
                    if (count < 0) break
                    total += count
                }
                total
            }.getOrDefault(-1)
            if (read < MAGIC.size) return null
            val magic = buffer.copyOfRange(0, MAGIC.size)
            if (!magic.contentEquals(MAGIC)) return null
            require(read == HEADER_BYTES) { "Truncated shared file header" }
            require(buffer[4] == VERSION.toByte()) { "Unsupported shared file version: ${buffer[4].toInt() and 0xff}" }
            val size = readLong(ByteArrayInputStream(buffer, 5, 8))
            require(size >= 0L) { "Invalid shared file plaintext size" }
            return SharedFileHeader(size, buffer.copyOfRange(13, HEADER_BYTES))
        }
    }

    fun isEncrypted(file: File): Boolean = peek(file) != null

    /** True when the file begins with the shared-file magic, even if its header is corrupt. */
    fun looksEncrypted(file: File): Boolean {
        val header = ByteArray(MAGIC.size)
        val read = FileInputStream(file).use { input ->
            var total = 0
            while (total < MAGIC.size) {
                val count = input.read(header, total, MAGIC.size - total)
                if (count < 0) break
                total += count
            }
            total
        }
        return read == MAGIC.size && header.contentEquals(MAGIC)
    }

    private fun readHeader(data: DataInputStream): SharedFileHeader {
        val header = ByteArray(HEADER_BYTES)
        data.readFully(header)
        require(header.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "Invalid shared file magic" }
        require(header[4] == VERSION.toByte()) { "Unsupported shared file version" }
        val size = readLong(ByteArrayInputStream(header, 5, 8))
        require(size >= 0L) { "Invalid shared file plaintext size" }
        return SharedFileHeader(size, header.copyOfRange(13, HEADER_BYTES))
    }

    private fun writeLong(out: OutputStream, value: Long) {
        val bytes = ByteArray(8)
        for (index in 0 until 8) bytes[index] = (value ushr (index * 8)).toByte()
        out.write(bytes)
    }

    private fun readLong(input: InputStream): Long {
        var value = 0L
        for (index in 0 until 8) value = value or ((input.read().toLong() and 0xff) shl (index * 8))
        return value
    }

    companion object {
        private val MAGIC = byteArrayOf(0x50, 0x4D, 0x46, 0x31) // PMF1
        private const val VERSION = 1
        private const val NONCE_BYTES = 12
        private val HEADER_BYTES = MAGIC.size + 1 + 8 + NONCE_BYTES
        private const val STREAM_BUFFER_BYTES = 256 * 1024
        private const val CIPHER_ENCRYPT_MODE = Cipher.ENCRYPT_MODE
        private const val CIPHER_DECRYPT_MODE = Cipher.DECRYPT_MODE
        private const val GCM_TAG_BITS = 128
    }
}

data class SharedFileHeader(
    val plaintextSize: Long,
    val nonce: ByteArray
)

class AesGcmSharedFileCipher(private val key: ByteArray) : SharedFileCipher() {
    init {
        require(key.size == 32) { "AES-256 key must be 32 bytes" }
    }

    private fun secretKey() = javax.crypto.spec.SecretKeySpec(key, "AES")

    override fun createCipher(mode: Int, aad: ByteArray, iv: ByteArray?): Cipher {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (iv == null) {
            cipher.init(mode, secretKey())
        } else {
            cipher.init(mode, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        }
        cipher.updateAAD(aad)
        return cipher
    }

    companion object {
        private const val GCM_TAG_BITS = 128
    }
}

/** Hashes a shared file's plaintext without writing an intermediate file. */
fun sha256SharedFile(file: File, cipher: SharedFileCipher, aad: ByteArray): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    cipher.decryptStream(file.inputStream(), aad).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest()
}