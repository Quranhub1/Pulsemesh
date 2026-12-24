package com.wavelink.protocol

import java.nio.ByteBuffer
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.util.UUID

/**
 * An end-to-end encrypted message envelope that a relay can forward without reading it.
 *
 * Routing metadata (message ID, sender/recipient, TTL, hop count) and a hash of the encrypted
 * payload are signed by the sender's identity key. Relays verify this signature before forwarding
 * so they cannot alter routing or substitute ciphertext. The payload itself is opaque to the
 * relay; the final recipient is responsible for pinning the sender identity and decrypting it.
 *
 * This is transport-agnostic: the application supplies a [RelayTransport] for next-hop delivery.
 */
data class RelayEnvelope(
    val version: Int = 1,
    val messageId: UUID,
    val senderShortId: Int,
    val recipientShortId: Int, // 0 = broadcast
    val senderIdentityPublicKey: ByteArray,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val hopCount: Int,
    val maxHops: Int,
    val payload: ByteArray,
    val signature: ByteArray = ByteArray(0)
) {
    init {
        require(version == PROTOCOL_VERSION) { "Unsupported relay envelope version" }
        require(senderIdentityPublicKey.size in 1..MAX_KEY_BYTES) {
            "Sender identity key has invalid size"
        }
        require(signature.isEmpty() || signature.size in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES) {
            "Signature has invalid size"
        }
        require(payload.size in 0..MAX_PAYLOAD_BYTES) { "Payload has invalid size" }
        require(maxHops in 1..255) { "maxHops must be 1..255" }
        require(hopCount in 0..maxHops) { "hopCount must be between 0 and maxHops" }
        require(expiresAtMs > createdAtMs) { "expiresAtMs must be after createdAtMs" }
    }

    /** Canonical bytes signed by the sender, excluding the signature and hop count. */
    fun canonicalBytes(): ByteArray {
        val canonicalSize = DOMAIN.size + 1 + 16 + 4 + 4 + 2 + senderIdentityPublicKey.size +
            8 + 8 + 1 + 32
        val buffer = ByteBuffer.allocate(canonicalSize)
        buffer.put(DOMAIN)
        buffer.put(version.toByte())
        buffer.putLong(messageId.mostSignificantBits)
        buffer.putLong(messageId.leastSignificantBits)
        buffer.putInt(senderShortId)
        buffer.putInt(recipientShortId)
        buffer.putShort(senderIdentityPublicKey.size.toShort())
        buffer.put(senderIdentityPublicKey)
        buffer.putLong(createdAtMs)
        buffer.putLong(expiresAtMs)
        buffer.put(maxHops.toByte())
        buffer.put(sha256(payload))
        return buffer.array()
    }

    /** Signs a copy of this envelope with the sender's identity private key. */
    fun sign(identityPrivateKey: PrivateKey): RelayEnvelope {
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(identityPrivateKey)
            update(canonicalBytes())
            sign()
        }
        return copy(signature = signature)
    }

    /** Verifies the signature with the included sender key, or with [signerPublicKey] when provided. */
    fun verify(signerPublicKey: PublicKey? = null): Boolean {
        if (signature.isEmpty()) return false
        return runCatching {
            val key = signerPublicKey ?: decodePublicKey(senderIdentityPublicKey)
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(canonicalBytes())
                verify(signature)
            }
        }.getOrDefault(false)
    }

    fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs

    fun encode(): ByteArray {
        val encodedSize = 1 + 1 + 16 + 4 + 4 + 2 + senderIdentityPublicKey.size + 8 + 8 +
            1 + 1 + 4 + payload.size + 2 + signature.size
        val body = ByteBuffer.allocate(encodedSize)
            .put(MAGIC)
            .put(version.toByte())
            .putLong(messageId.mostSignificantBits)
            .putLong(messageId.leastSignificantBits)
            .putInt(senderShortId)
            .putInt(recipientShortId)
            .putShort(senderIdentityPublicKey.size.toShort())
            .put(senderIdentityPublicKey)
            .putLong(createdAtMs)
            .putLong(expiresAtMs)
            .put(hopCount.toByte())
            .put(maxHops.toByte())
            .putInt(payload.size)
            .put(payload)
            .putShort(signature.size.toShort())
            .put(signature)
            .array()
        require(body.size == encodedSize) { "Relay envelope encoding size mismatch" }
        return body
    }

    companion object {
        const val PROTOCOL_VERSION = 1
        private const val MAGIC: Byte = 0x50 // 'P'
        private val DOMAIN = "Pulsemesh relay envelope v1".toByteArray(Charsets.UTF_8)
        const val MAX_KEY_BYTES = 1024
        const val MAX_SIGNATURE_BYTES = 1024
        const val MIN_SIGNATURE_BYTES = 64
        const val MAX_PAYLOAD_BYTES = 256 * 1024

        private const val ENCODED_MAX =
            1 + 1 + 16 + 4 + 4 + 2 + MAX_KEY_BYTES + 8 + 8 + 1 + 1 + 4 + MAX_PAYLOAD_BYTES +
                2 + MAX_SIGNATURE_BYTES

        fun decode(encoded: ByteArray): RelayEnvelope {
            require(encoded.size in 12..ENCODED_MAX) { "Relay envelope is too short or too large" }
            val buffer = ByteBuffer.wrap(encoded)
            require(buffer.get() == MAGIC) { "Invalid relay envelope magic" }
            val version = buffer.get().toInt() and 0xFF
            require(version == PROTOCOL_VERSION) { "Unsupported relay envelope version" }
            val messageId = UUID(buffer.getLong(), buffer.getLong())
            val senderShortId = buffer.getInt()
            val recipientShortId = buffer.getInt()
            val keyLength = buffer.getShort().toInt() and 0xFFFF
            require(keyLength in 1..MAX_KEY_BYTES && buffer.remaining() >= keyLength) {
                "Invalid sender key length"
            }
            val senderKey = ByteArray(keyLength).also(buffer::get)
            val createdAtMs = buffer.getLong()
            val expiresAtMs = buffer.getLong()
            val hopCount = buffer.get().toInt() and 0xFF
            val maxHops = buffer.get().toInt() and 0xFF
            val payloadLength = buffer.getInt()
            require(payloadLength in 0..MAX_PAYLOAD_BYTES && buffer.remaining() >= payloadLength) {
                "Invalid relay payload length"
            }
            val payload = ByteArray(payloadLength).also(buffer::get)
            val signatureLength = buffer.getShort().toInt() and 0xFFFF
            require(signatureLength == 0 || (signatureLength in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES)) {
                "Invalid relay signature length"
            }
            require(buffer.remaining() >= signatureLength) { "Missing relay signature" }
            val signature = ByteArray(signatureLength).also(buffer::get)
            require(!buffer.hasRemaining()) { "Unexpected trailing relay envelope data" }
            return RelayEnvelope(
                version = version,
                messageId = messageId,
                senderShortId = senderShortId,
                recipientShortId = recipientShortId,
                senderIdentityPublicKey = senderKey,
                createdAtMs = createdAtMs,
                expiresAtMs = expiresAtMs,
                hopCount = hopCount,
                maxHops = maxHops,
                payload = payload,
                signature = signature
            )
        }

        fun sign(
            messageId: UUID,
            senderShortId: Int,
            recipientShortId: Int,
            senderIdentityPublicKey: ByteArray,
            createdAtMs: Long,
            expiresAtMs: Long,
            hopCount: Int,
            maxHops: Int,
            payload: ByteArray,
            identityPrivateKey: PrivateKey
        ): RelayEnvelope {
            val envelope = RelayEnvelope(
                messageId = messageId,
                senderShortId = senderShortId,
                recipientShortId = recipientShortId,
                senderIdentityPublicKey = senderIdentityPublicKey,
                createdAtMs = createdAtMs,
                expiresAtMs = expiresAtMs,
                hopCount = hopCount,
                maxHops = maxHops,
                payload = payload
            )
            return envelope.sign(identityPrivateKey)
        }

        private fun decodePublicKey(encoded: ByteArray): PublicKey =
            java.security.KeyFactory.getInstance("EC")
                .generatePublic(java.security.spec.X509EncodedKeySpec(encoded))

        private fun sha256(bytes: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}

/** A network peer that can receive relay envelopes. */
data class RelayPeerEndpoint(
    val host: String,
    val port: Int
) {
    init { require(port in 1..65535) { "Relay port must be between 1 and 65535" } }
}

/** Delivers envelopes to the next relay hop. Implementations must not loop back to [source]. */
interface RelayTransport {
    fun nextPeers(envelope: RelayEnvelope, source: RelayPeerEndpoint?): List<RelayPeerEndpoint>
    fun send(endpoint: RelayPeerEndpoint, envelope: RelayEnvelope, source: RelayPeerEndpoint?)
}

/** Persistent key/value store used for duplicate suppression and relay caching. */
interface RelayCache {
    fun put(id: String, targetShortId: Int, payload: ByteArray, nowMs: Long): Boolean
    fun get(id: String): ByteArray?

    /** Returns payloads addressed to [targetShortId]; broadcast entries (target 0) are included. */
    fun getForTarget(targetShortId: Int, nowMs: Long = System.currentTimeMillis()): List<ByteArray> = emptyList()
}

sealed interface RelayReceipt {
    data object StoredAndForwarded : RelayReceipt
    data object Duplicate : RelayReceipt
    data object Expired : RelayReceipt
    data object HopLimitExceeded : RelayReceipt
    data class Rejected(val reason: String) : RelayReceipt
}

/**
 * Stores an envelope for duplicate suppression/offline delivery and forwards it to the next
 * hop. The envelope is stored unmodified; forwarding uses a copy with an incremented hop count.
 */
class RelayForwarder(
    private val cache: RelayCache,
    private val transport: RelayTransport,
    private val localEndpoint: RelayPeerEndpoint? = null,
    private val maxHops: Int = MeshProtocol.MAX_LIVE_VOICE_HOPS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val metrics: RelayMetrics = RelayMetrics()
) {
    init {
        require(maxHops > 0) { "maxHops must be positive" }
    }

    fun receive(
        envelope: RelayEnvelope,
        source: RelayPeerEndpoint? = null,
        nowMs: Long = clock()
    ): RelayReceipt {
        metrics.recordReceived()
        if (envelope.isExpired(nowMs)) {
            metrics.recordRejected()
            return RelayReceipt.Expired
        }
        if (envelope.hopCount >= maxHops) {
            metrics.recordRejected()
            return RelayReceipt.HopLimitExceeded
        }
        if (!envelope.verify()) {
            metrics.recordRejected()
            return RelayReceipt.Rejected("Invalid envelope signature")
        }

        val id = envelope.messageId.toString()
        if (cache.get(id) != null) {
            metrics.recordDuplicate()
            return RelayReceipt.Duplicate
        }

        val stored = envelope.encode()
        if (!cache.put(id, envelope.recipientShortId, stored, nowMs)) {
            metrics.recordRejected()
            return RelayReceipt.Rejected("Relay cache rejected envelope")
        }

        metrics.recordStored()
        val forwarded = envelope.copy(hopCount = envelope.hopCount + 1)
        val forwardSource = localEndpoint ?: source
        val next = transport.nextPeers(forwarded, source)
            .filter { it != localEndpoint && it != source }
        for (endpoint in next) {
            // Relay forwarding is best effort: one unreachable peer must not prevent the
            // envelope from being stored or delivered to the remaining peers.
            runCatching { transport.send(endpoint, forwarded, forwardSource) }
        }
        metrics.recordForwarded()
        return RelayReceipt.StoredAndForwarded
    }
}
