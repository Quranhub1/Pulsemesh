package com.wavelink.media

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Streaming SHA-256 utilities for verifying completed transfers without loading files into memory. */
object TransferIntegrity {
    private const val BUFFER_SIZE = 64 * 1024
    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256(file: File): ByteArray {
        require(file.isFile && file.canRead()) { "File is missing or unreadable" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    fun sha256Hex(file: File): String = sha256(file).toHex()

    /** Compares a file digest with a 64-character hexadecimal SHA-256 value. */
    fun verify(file: File, expectedSha256Hex: String): Boolean {
        if (expectedSha256Hex.length != 64 || !expectedSha256Hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return false
        }
        val expected = ByteArray(32) { index ->
            expectedSha256Hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return MessageDigest.isEqual(sha256(file), expected)
    }

    private fun ByteArray.toHex(): String = buildString(size * 2) {
        for (byte in this@toHex) {
            val value = byte.toInt() and 0xff
            append(HEX[value ushr 4])
            append(HEX[value and 0x0f])
        }
    }
}
