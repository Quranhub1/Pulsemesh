package com.wavelink.relay

import com.wavelink.protocol.AtRestCodec
import com.wavelink.protocol.RelayCache

/**
 * Wraps a [RelayCache] so persisted payloads are ciphertext at rest.
 *
 * The ciphertext format includes a random nonce and is bound to the cache entry ID. The
 * underlying cache still stores opaque bytes, so this wrapper can use any key management
 * strategy (Android Keystore, a provisioned key, or an in-memory key in tests).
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
        return delegate.put(id, targetShortId, sealed, nowMs)
    }

    override fun get(id: String): ByteArray? {
        val sealed = delegate.get(id) ?: return null
        return runCatching { codec.decrypt(sealed, associatedData(id)) }.getOrNull()
    }

    private fun associatedData(id: String): ByteArray =
        ASSOCIATED_DATA_PREFIX + id.toByteArray(Charsets.UTF_8)

    companion object {
        private val ASSOCIATED_DATA_PREFIX = "pulsemesh-relay-cache-v1\u0000".toByteArray(Charsets.UTF_8)
    }
}