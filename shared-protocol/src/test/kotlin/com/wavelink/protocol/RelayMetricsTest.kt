package com.wavelink.protocol

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class RelayMetricsTest {
    @Test
    fun forwarderTracksStoredForwardedDuplicateAndRejected() {
        val cache = InMemoryRelayCache()
        val transport = object : RelayTransport {
            override fun nextPeers(
                envelope: RelayEnvelope,
                source: RelayPeerEndpoint?
            ): List<RelayPeerEndpoint> = emptyList()

            override fun send(
                endpoint: RelayPeerEndpoint,
                envelope: RelayEnvelope,
                source: RelayPeerEndpoint?
            ) = Unit
        }
        val metrics = RelayMetrics()
        val forwarder = RelayForwarder(
            cache,
            transport,
            localEndpoint = RelayPeerEndpoint("relay", 48110),
            maxHops = 3,
            metrics = metrics
        )
        val envelope = signedEnvelope()

        assertEquals(RelayReceipt.StoredAndForwarded, forwarder.receive(envelope, nowMs = envelope.createdAtMs + 1_000L))
        assertEquals(1, metrics.snapshot().received)
        assertEquals(1, metrics.snapshot().stored)
        assertEquals(1, metrics.snapshot().forwarded)

        assertEquals(RelayReceipt.Duplicate, forwarder.receive(envelope, nowMs = envelope.createdAtMs + 2_000L))
        assertEquals(2, metrics.snapshot().received)
        assertEquals(1, metrics.snapshot().duplicates)

        val expired = signedEnvelope(createdAtMs = System.currentTimeMillis() - 20_000L, ttlMs = 1_000L)
        assertEquals(RelayReceipt.Expired, forwarder.receive(expired, nowMs = System.currentTimeMillis() + 3_000L))
        assertEquals(3, metrics.snapshot().received)
        assertEquals(1, metrics.snapshot().rejected)
    }

    private fun signedEnvelope(
        createdAtMs: Long = System.currentTimeMillis(),
        ttlMs: Long = 60_000L
    ): RelayEnvelope {
        val generator = java.security.KeyPairGenerator.getInstance("EC")
        generator.initialize(java.security.spec.ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        return RelayEnvelope.sign(
            messageId = UUID.randomUUID(),
            senderShortId = 10,
            recipientShortId = 20,
            senderIdentityPublicKey = keyPair.public.encoded,
            createdAtMs = createdAtMs,
            expiresAtMs = createdAtMs + ttlMs,
            hopCount = 0,
            maxHops = 3,
            payload = byteArrayOf(1, 2, 3),
            identityPrivateKey = keyPair.private
        )
    }
}