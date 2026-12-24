package com.wavelink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class RelayEnvelopeTest {
    private fun generateKeys(): Pair<KeyPair, KeyPair> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val first = generator.generateKeyPair()
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return first to generator.generateKeyPair()
    }

    private fun envelope(
        keys: Pair<KeyPair, KeyPair>,
        payload: ByteArray = byteArrayOf(1, 2, 3),
        hopCount: Int = 0,
        maxHops: Int = 3,
        expiresInMs: Long = 60_000,
        now: Long = 1_000L,
        createdAtMs: Long = now,
        messageId: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
    ): RelayEnvelope = RelayEnvelope.sign(
        messageId = messageId,
        senderShortId = 10,
        recipientShortId = 20,
        senderIdentityPublicKey = keys.first.public.encoded,
        createdAtMs = createdAtMs,
        expiresAtMs = createdAtMs + expiresInMs,
        hopCount = hopCount,
        maxHops = maxHops,
        payload = payload,
        identityPrivateKey = keys.first.private
    )

    @Test
    fun signedEnvelopeRoundTripsAndVerifies() {
        val original = envelope(generateKeys())
        val decoded = RelayEnvelope.decode(original.encode())

        assertEquals(original.messageId, decoded.messageId)
        assertEquals(original.senderShortId, decoded.senderShortId)
        assertEquals(original.recipientShortId, decoded.recipientShortId)
        assertArrayEquals(original.senderIdentityPublicKey, decoded.senderIdentityPublicKey)
        assertEquals(original.createdAtMs, decoded.createdAtMs)
        assertEquals(original.expiresAtMs, decoded.expiresAtMs)
        assertEquals(original.hopCount, decoded.hopCount)
        assertEquals(original.maxHops, decoded.maxHops)
        assertArrayEquals(original.payload, decoded.payload)
        assertArrayEquals(original.signature, decoded.signature)
        assertTrue(decoded.verify())
    }

    @Test
    fun payloadRoutingAndExpiryAreCoveredBySignature() {
        val original = envelope(generateKeys())
        assertFalse(original.copy(payload = byteArrayOf(1, 2, 4)).verify())
        assertFalse(original.copy(recipientShortId = 21).verify())
        assertFalse(original.copy(senderShortId = 11).verify())
        assertFalse(original.copy(expiresAtMs = original.expiresAtMs + 1).verify())
        assertFalse(original.copy(senderIdentityPublicKey = generateKeys().second.public.encoded).verify())
        // Hop count is intentionally unsigned so relays can increment it while forwarding.
        assertTrue(original.copy(hopCount = 1).verify())
    }

    @Test
    fun decodeRejectsTruncatedTrailingAndInvalidData() {
        val encoded = envelope(generateKeys()).encode()
        assertThrowsIllegalArgumentException { RelayEnvelope.decode(encoded.copyOfRange(0, encoded.size - 1)) }
        assertThrowsIllegalArgumentException { RelayEnvelope.decode(encoded + byteArrayOf(0)) }
        assertThrowsIllegalArgumentException { RelayEnvelope.decode(ByteArray(10)) }
        assertThrowsIllegalArgumentException {
            RelayEnvelope.decode(encoded.copyOf().also { it[0] = 0 })
        }
    }

    private fun assertThrowsIllegalArgumentException(block: () -> Unit) {
        var thrown = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("Expected IllegalArgumentException", thrown)
    }

    @Test
    fun forwarderForwardsStoresAndDeduplicates() {
        val network = TestNetwork(maxHops = 3)
        val external = RelayPeerEndpoint("sender", 99)
        val first = network.aForwarder.receive(envelope(network.keys), source = external)
        assertTrue("Expected forwarded receipt, was $first", first is RelayReceipt.StoredAndForwarded)
        assertEquals(listOf(network.b), network.deliveries)
        assertEquals(1, network.cacheA.size)
        assertEquals(1, network.cacheB.size)

        assertEquals(
            RelayReceipt.Duplicate,
            network.aForwarder.receive(envelope(network.keys), source = external)
        )
        assertEquals(
            RelayReceipt.Duplicate,
            network.bForwarder.receive(envelope(network.keys), source = network.a)
        )
    }

    @Test
    fun forwarderRejectsExpiredHopLimitAndForgedPayload() {
        val network = TestNetwork(maxHops = 2)
        val external = RelayPeerEndpoint("sender", 99)
        val noOps = object : RelayTransport {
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
            cache = network.cacheA,
            transport = noOps,
            localEndpoint = network.a,
            maxHops = 2,
            clock = { 1_000L }
        )

        assertEquals(
            RelayReceipt.Expired,
            forwarder.receive(
                envelope(network.keys, createdAtMs = 1_000L - 120_000, expiresInMs = 10_000),
                source = external
            )
        )
        assertEquals(
            RelayReceipt.HopLimitExceeded,
            forwarder.receive(
                envelope(network.keys, hopCount = 2, maxHops = 2),
                source = external
            )
        )
        val forged = envelope(network.keys).copy(payload = byteArrayOf(9, 9, 9))
        assertEquals(
            RelayReceipt.Rejected("Invalid envelope signature"),
            forwarder.receive(forged, source = external)
        )
        assertEquals(0, network.cacheA.size)
    }

    private class TestNetwork(maxHops: Int) {
        val a = RelayPeerEndpoint("a", 1)
        val b = RelayPeerEndpoint("b", 2)
        val cacheA = MapRelayCache()
        val cacheB = MapRelayCache()
        val deliveries = mutableListOf<RelayPeerEndpoint>()
        lateinit var aForwarder: RelayForwarder
        lateinit var bForwarder: RelayForwarder

        val keys: Pair<KeyPair, KeyPair> = makeKeys()

        private fun makeKeys(): Pair<KeyPair, KeyPair> {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            val first = generator.generateKeyPair()
            generator.initialize(ECGenParameterSpec("secp256r1"))
            return first to generator.generateKeyPair()
        }

        val transport = object : RelayTransport {
            override fun nextPeers(
                envelope: RelayEnvelope,
                source: RelayPeerEndpoint?
            ): List<RelayPeerEndpoint> = listOf(a, b)

            override fun send(
                endpoint: RelayPeerEndpoint,
                envelope: RelayEnvelope,
                source: RelayPeerEndpoint?
            ) {
                deliveries += endpoint
                when (endpoint) {
                    a -> aForwarder.receive(envelope, source = source, nowMs = 1_000L)
                    b -> bForwarder.receive(envelope, source = source, nowMs = 1_000L)
                    else -> error("Unknown relay endpoint: $endpoint")
                }
            }
        }

        init {
            aForwarder = RelayForwarder(
                cacheA, transport, localEndpoint = a, maxHops = maxHops, clock = { 1_000L }
            )
            bForwarder = RelayForwarder(
                cacheB, transport, localEndpoint = b, maxHops = maxHops, clock = { 1_000L }
            )
        }
    }

    private class MapRelayCache : RelayCache {
        private val values = ConcurrentHashMap<String, ByteArray>()
        override fun put(id: String, targetShortId: Int, payload: ByteArray, nowMs: Long): Boolean {
            values[id] = payload
            return true
        }

        override fun get(id: String): ByteArray? = values[id]
        val size: Int get() = values.size
    }
}
