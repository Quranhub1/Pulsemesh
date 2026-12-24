package com.wavelink.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.PrivateKey
import java.util.UUID

/**
 * Signs and encrypts [RelayMessage] values for delivery through a [RelayEnvelope].
 *
 * The messenger owns content protection: the payload stored in the envelope is ciphertext, and
 * the associated data binds the ciphertext to the envelope's routing/metadata (excluding the
 * mutable hop count and payload itself). The caller supplies a [MessageProtector] and identity
 * keys; there is no plaintext fallback.
 */
class RelayMessenger(
    private val localShortId: Int,
    private val identityPrivateKey: PrivateKey,
    private val identityPublicKey: ByteArray,
    private val protector: MessageProtector,
    private val sendEnvelope: (RelayEnvelope) -> RelayReceipt,
    private val onMessage: (RelayMessage, RelayPeerEndpoint) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val seenMessages = mutableSetOf<UUID>()
    init {
        require(localShortId != 0) { "localShortId must be non-zero" }
        require(identityPublicKey.isNotEmpty()) { "identityPublicKey is required" }
    }

    fun sendText(
        text: String,
        recipientShortId: Int,
        expiresAtMs: Long = clock() + DEFAULT_TTL_MS
    ): RelayReceipt = sendEnvelope(createEnvelope(text, recipientShortId, expiresAtMs))

    /** Builds a signed envelope containing an encrypted message without sending it. */
    fun createEnvelope(
        text: String,
        recipientShortId: Int,
        expiresAtMs: Long = clock() + DEFAULT_TTL_MS
    ): RelayEnvelope {
        val now = clock()
        require(expiresAtMs > now) { "expiresAtMs must be in the future" }
        val message = RelayMessage.create(localShortId, recipientShortId, text, now)
        val base = RelayEnvelope(
            messageId = message.id,
            senderShortId = message.senderShortId,
            recipientShortId = message.recipientShortId,
            senderIdentityPublicKey = identityPublicKey,
            createdAtMs = message.createdAtMs,
            expiresAtMs = expiresAtMs,
            hopCount = 0,
            maxHops = MAX_HOPS,
            payload = ByteArray(0)
        )
        val ciphertext = protector.protect(RelayMessageCodec.encode(message), messageAssociatedData(base))
        return base.copy(payload = ciphertext).sign(identityPrivateKey)
    }

    /**
     * Handles an envelope already verified by a forwarder. Returns true when the message was
     * accepted and delivered to [onMessage].
     */
    fun onEnvelope(envelope: RelayEnvelope, source: RelayPeerEndpoint?): Boolean {
        if (envelope.isExpired(clock())) return false
        if (!envelope.verify()) return false
        if (envelope.recipientShortId != 0 && envelope.recipientShortId != localShortId) return false
        if (envelope.senderShortId == localShortId) return false

        val plaintext = protector.unprotect(envelope.payload, messageAssociatedData(envelope))
            ?: return false
        val message = runCatching { RelayMessageCodec.decode(plaintext) }.getOrNull() ?: return false
        if (message.id != envelope.messageId ||
            message.senderShortId != envelope.senderShortId ||
            message.recipientShortId != envelope.recipientShortId ||
            message.createdAtMs != envelope.createdAtMs
        ) {
            return false
        }
        synchronized(this) {
            if (!seenMessages.add(message.id)) return false
        }

        onMessage(message, source ?: RelayPeerEndpoint("unknown", 0))
        return true
    }

    companion object {
        private const val MAX_HOPS = 5
        private const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1000L
        private const val VERSION = 1
        private val CONTEXT = "pulsemesh-message-v1".toByteArray(StandardCharsets.UTF_8)

        private fun messageAssociatedData(envelope: RelayEnvelope): ByteArray {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { stream ->
                stream.write(CONTEXT)
                stream.writeByte(VERSION)
                stream.writeLong(envelope.messageId.mostSignificantBits)
                stream.writeLong(envelope.messageId.leastSignificantBits)
                stream.writeInt(envelope.senderShortId)
                stream.writeInt(envelope.recipientShortId)
                stream.writeShort(envelope.senderIdentityPublicKey.size)
                stream.write(envelope.senderIdentityPublicKey)
                stream.writeByte(envelope.maxHops)
                stream.writeLong(envelope.createdAtMs)
                stream.writeLong(envelope.expiresAtMs)
            }
            return out.toByteArray()
        }
    }
}