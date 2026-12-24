package com.wavelink.relay

import com.wavelink.protocol.AtRestCodec
import com.wavelink.protocol.RelayCache
import java.nio.ByteBuffer

/**
 * Wraps a [RelayCache] so persisted payloads are ciphertext at rest.
 *
 * The encrypted record carries its cache ID in a small authenticated framing header. The ID is
 * needed to reconstruct associated data when reading a batch through [RelayCache.getForTarget],
 * whose legacy API returns payload bytes without their keys. The ID itself is not secret; its
 * integrity is protected by AES-GCM associated data.
 */
class EncryptedRelayCacheStore(
    private val delegate: RelayCache,
    private val codec: AtRestCodec
) : RelayCache {

    override fun put(
        id: String,
        targetShortId: Int,
        payload: ByteArray,
        nowMs: Long
    ): Boolean {
        val sealed = codec.encrypt(payload, associatedData(id))
        return delegate.put(id, targetShortId, frame(id, sealed), nowMs)
    }

    override fun get(id: String): ByteArray? {
        val stored = delegate.get(id) ?: return null
        val record = unframe(stored)
        val ciphertext = if (record == null) stored else {
            if (record.first != id) return null
            record.second
        }
        return runCatching { codec.decrypt(ciphertext, associatedData(id)) }.getOrNull()
    }

    /**
     * Returns decrypted cached payloads for this target. Legacy unframed records are skipped:
     * without their cache IDs there is no safe way to reconstruct their authenticated data.
     */
    override fun getForTarget(targetShortId: Int, nowMs: Long): List<ByteArray> =
        delegate.getForTarget(targetShortId, nowMs).mapNotNull { stored ->
            val record = unframe(stored) ?: return@mapNotNull null
            runCatching { codec.decrypt(record.second, associatedData(record.first)) }.getOrNull()
        }

    private fun frame(id: String, ciphertext: ByteArray): ByteArray {
        val idBytes = id.toByteArray(Charsets.UTF_8)
        require(idBytes.size in 1..MAX_ID_BYTES) { "Cache ID is too long to frame" }
        return ByteBuffer.allocate(MAGIC.size + Short.SIZE_BYTES + idBytes.size + ciphertext.size)
            .put(MAGIC)
            .putShort(idBytes.size.toShort())
            .put(idBytes)
            .put(ciphertext)
            .array()
    }

    private fun unframe(bytes: ByteArray): Pair<String, ByteArray>? {
        if (bytes.size < MAGIC.size + Short.SIZE_BYTES ||
            !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)
        ) return null
        return runCatching {
            val buffer = ByteBuffer.wrap(bytes)
            buffer.position(MAGIC.size)
            val idLength = buffer.short.toInt() and 0xFFFF
            require(idLength in 1..MAX_ID_BYTES && buffer.remaining() > idLength)
            val idBytes = ByteArray(idLength).also(buffer::get)
            val id = idBytes.toString(Charsets.UTF_8)
            require(id.toByteArray(Charsets.UTF_8).contentEquals(idBytes))
            val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
            id to ciphertext
        }.getOrNull()
    }

    private fun associatedData(id: String): ByteArray =
        ASSOCIATED_DATA_PREFIX + id.toByteArray(Charsets.UTF_8)

    companion object {
        private val MAGIC = byteArrayOf(0x50, 0x4D, 0x45, 0x31) // "PME1"
        private const val MAX_ID_BYTES = 128
        private val ASSOCIATED_DATA_PREFIX =
            "pulsemesh-relay-cache-v1\\u0000".toByteArray(Charsets.UTF_8)
    }
}
