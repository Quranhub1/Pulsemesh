package com.wavelink.security

import com.wavelink.protocol.MeshProtocol
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Encrypted file store that wraps [CryptoEngine] to persist payloads at rest.
 *
 * Each file is stored as: `nonce (12 bytes) || ciphertext`. The original plaintext
 * is never written to disk. A `.meta` sidecar stores the payload length and target
 * peer ID so the relay layer can route decrypted payloads correctly.
 *
 * This class is thread-safe: all public methods are synchronized on an internal lock.
 */
class EncryptedFileStore(
    private val storeDir: File,
    private val crypto: CryptoEngine
) {

    private val lock = Any()

    init {
        require(storeDir.exists() || storeDir.mkdirs()) {
            "Could not create encrypted store directory: ${storeDir.absolutePath}"
        }
        require(storeDir.isDirectory && storeDir.canWrite()) {
            "Encrypted store path is not a writable directory: ${storeDir.absolutePath}"
        }
    }

    /**
     * Encrypts [payload] and stores it under [id], addressed to [targetShortId].
     * Returns true if the payload was stored successfully.
     */
    fun put(
        id: String,
        targetShortId: Int,
        payload: ByteArray
    ): Boolean = synchronized(lock) {
        if (!isValidId(id) || payload.isEmpty()) return@synchronized false

        val encrypted = crypto.encrypt(payload)
        val payloadFile = File(storeDir, "$id.bin.enc")
        val metaFile = File(storeDir, "$id.meta")

        try {
            payloadFile.outputStream().use { out ->
                out.write(encrypted)
            }
            val meta = buildString {
                appendLine("id=$id")
                appendLine("targetShortId=$targetShortId")
                appendLine("createdAtMs=${System.currentTimeMillis()}")
                appendLine("sizeBytes=${payload.size}")
            }
            metaFile.outputStream().use { out ->
                out.write(meta.toByteArray(Charsets.UTF_8))
            }
            true
        } catch (_: Exception) {
            payloadFile.delete()
            metaFile.delete()
            false
        }
    }

    /**
     * Decrypts and returns payloads addressed to [targetShortId].
     * A target ID of zero matches broadcast entries.
     */
    fun getForTarget(targetShortId: Int): List<ByteArray> = synchronized(lock) {
        val result = mutableListOf<ByteArray>()

        storeDir.listFiles()
            ?.filter { it.name.endsWith(".meta") }
            ?.forEach { metaFile ->
                val properties = java.util.Properties()
                metaFile.inputStream().use { properties.load(it) }
                val id = properties.getProperty("id") ?: return@forEach
                val target = properties.getProperty("targetShortId")?.toIntOrNull() ?: return@forEach

                if (target != 0 && target != targetShortId) return@forEach

                val payloadFile = File(storeDir, "$id.bin.enc")
                if (!payloadFile.isFile) return@forEach

                try {
                    val encrypted = payloadFile.readBytes()
                    val plaintext = crypto.decrypt(encrypted)
                    result.add(plaintext)
                } catch (_: Exception) {
                    // Corrupted or tampered entry: skip it.
                }
            }

        result
    }

    /** Removes the entry stored under [id]. Returns true if something was removed. */
    fun remove(id: String): Boolean = synchronized(lock) {
        val payloadFile = File(storeDir, "$id.bin.enc")
        val metaFile = File(storeDir, "$id.meta")
        val payloadDeleted = payloadFile.delete()
        val metaDeleted = metaFile.delete()
        payloadDeleted || metaDeleted
    }

    /** Returns the number of entries currently stored. */
    fun count(): Int = synchronized(lock) {
        storeDir.listFiles()?.count { it.name.endsWith(".meta") } ?: 0
    }

    private fun isValidId(id: String): Boolean =
        id.length in 1..128 &&
            id != "." && id != ".." &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    companion object {
        const val DEFAULT_STORE_DIR_NAME = "pulsemesh_encrypted_store"
    }
}
