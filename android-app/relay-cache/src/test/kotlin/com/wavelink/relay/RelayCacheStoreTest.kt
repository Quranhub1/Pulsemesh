package com.wavelink.relay

import com.wavelink.protocol.RelayCache
import com.wavelink.protocol.RelayEnvelope
import com.wavelink.protocol.RelayForwarder
import com.wavelink.protocol.RelayPeerEndpoint
import com.wavelink.protocol.RelayReceipt
import com.wavelink.protocol.RelayTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class RelayCacheStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun storeImplementsRelayCacheAndRoundTripsPayloads() {
        val cache: RelayCache = RelayCacheStore(temporaryFolder.newFolder("cache"))
        val payload = byteArrayOf(1, 2, 3, 4)
        assertTrue(cache.put("message-1", 42, payload, System.currentTimeMillis()))
        assertArrayEquals(payload, cache.get("message-1"))
        assertNull(cache.get("missing"))
    }

    @Test
    fun expiredEntriesAreNotReturned() {
        val cache = RelayCacheStore(temporaryFolder.newFolder("cache"), ttlMillis = 0)
        assertTrue(cache.put("message-1", 42, byteArrayOf(1), System.currentTimeMillis()))
        assertNull(cache.get("message-1"))
    }

    @Test
    fun forwarderUsesPersistentCacheForDeduplication() {
        val cache: RelayCache = RelayCacheStore(temporaryFolder.newFolder("cache"))
        val endpoint = RelayPeerEndpoint("relay", 48110)
        val source = RelayPeerEndpoint("peer", 48111)
        val now = System.currentTimeMillis()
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
        val forwarder = RelayForwarder(
            cache, transport, localEndpoint = endpoint, maxHops = 3, clock = { now }
        )
        val envelope = signedEnvelope(now)
        assertEquals(
            RelayReceipt.StoredAndForwarded,
            forwarder.receive(envelope, source = source, nowMs = now)
        )
        assertArrayEquals(envelope.encode(), cache.get(envelope.messageId.toString()))
        assertEquals(
            RelayReceipt.Duplicate,
            forwarder.receive(envelope, source = source, nowMs = now)
        )
    }

    private fun signedEnvelope(now: Long): RelayEnvelope {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair: KeyPair = generator.generateKeyPair()
        return RelayEnvelope.sign(
            messageId = UUID.randomUUID(),
            senderShortId = 10,
            recipientShortId = 20,
            senderIdentityPublicKey = keyPair.public.encoded,
            createdAtMs = now,
            expiresAtMs = now + 60_000L,
            hopCount = 0,
            maxHops = 3,
            payload = byteArrayOf(9, 9, 9),
            identityPrivateKey = keyPair.private
        )
    }
}
