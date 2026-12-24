package com.wavelink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class TcpRelayTransportTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun forwardsThroughNodesAndIncrementsHopCount() {
        val nodeC = RelayNode(
            cache = InMemoryRelayCache(),
            peers = emptyList(),
            localEndpoint = RelayPeerEndpoint("127.0.0.1", 1),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeC.start()

        val nodeB = RelayNode(
            cache = InMemoryRelayCache(),
            peers = listOf(RelayPeerEndpoint("127.0.0.1", nodeC.actualPort)),
            localEndpoint = RelayPeerEndpoint("127.0.0.1", 1),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeB.start()

        val nodeA = RelayNode(
            cache = InMemoryRelayCache(),
            peers = listOf(RelayPeerEndpoint("127.0.0.1", nodeB.actualPort)),
            localEndpoint = RelayPeerEndpoint("127.0.0.1", 1),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeA.start()

        try {
            val envelope = signedEnvelope()
            assertEquals(RelayReceipt.StoredAndForwarded, nodeA.send(envelope))

            awaitUntil(3_000) { nodeC.cachedEnvelope(envelope.messageId.toString()) != null }
            val stored = nodeC.cachedEnvelope(envelope.messageId.toString())
            assertNotNull(stored)
            assertEquals(2, stored!!.hopCount)
            assertEquals(envelope.messageId, stored.messageId)
            assertArrayEquals(envelope.payload, stored.payload)
            assertEquals(20, stored.recipientShortId)

            val forwardedCopy = nodeB.cachedEnvelope(envelope.messageId.toString())
            assertNotNull(forwardedCopy)
            assertEquals(1, forwardedCopy!!.hopCount)
            assertEquals(1, nodeB.cachedCountForTarget(20))
        } finally {
            nodeA.close()
            nodeB.close()
            nodeC.close()
        }
    }

    @Test
    fun duplicateIsNotForwardedAgain() {
        val nodeC = RelayNode(
            cache = InMemoryRelayCache(),
            peers = emptyList(),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeC.start()

        val nodeB = RelayNode(
            cache = InMemoryRelayCache(),
            peers = listOf(RelayPeerEndpoint("127.0.0.1", nodeC.actualPort)),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeB.start()

        val nodeA = RelayNode(
            cache = InMemoryRelayCache(),
            peers = listOf(RelayPeerEndpoint("127.0.0.1", nodeB.actualPort)),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        nodeA.start()

        try {
            val envelope = signedEnvelope()
            assertEquals(RelayReceipt.StoredAndForwarded, nodeA.send(envelope))
            assertEquals(RelayReceipt.Duplicate, nodeA.send(envelope))

            awaitUntil(3_000) { nodeC.cachedEnvelope(envelope.messageId.toString()) != null }
            assertEquals(1, nodeB.cachedCountForTarget(20))
            assertEquals(1, nodeC.cachedCountForTarget(20))
        } finally {
            nodeA.close()
            nodeB.close()
            nodeC.close()
        }
    }

    @Test
    fun expiredEnvelopeIsRejectedByTheFirstRelay() {
        val node = RelayNode(
            cache = InMemoryRelayCache(),
            peers = emptyList(),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        )
        node.start()
        try {
            val keyPair = generateKeyPair()
            val expired = RelayEnvelope.sign(
                messageId = UUID.randomUUID(),
                senderShortId = 1,
                recipientShortId = 2,
                senderIdentityPublicKey = keyPair.public.encoded,
                createdAtMs = 1_000L,
                expiresAtMs = 2_000L,
                hopCount = 0,
                maxHops = 3,
                payload = byteArrayOf(9),
                identityPrivateKey = keyPair.private
            )
            assertEquals(RelayReceipt.Expired, node.send(expired, nowMs = 3_000L))
            assertNull(node.cachedEnvelope(expired.messageId.toString()))
        } finally {
            node.close()
        }
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    private fun signedEnvelope(): RelayEnvelope {
        val keyPair = generateKeyPair()
        return RelayEnvelope.sign(
            messageId = UUID.randomUUID(),
            senderShortId = 10,
            recipientShortId = 20,
            senderIdentityPublicKey = keyPair.public.encoded,
            createdAtMs = System.currentTimeMillis(),
            expiresAtMs = System.currentTimeMillis() + 60_000L,
            hopCount = 0,
            maxHops = 5,
            payload = byteArrayOf(9, 9, 9),
            identityPrivateKey = keyPair.private
        )
    }

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    private class InMemoryRelayCache : RelayCache {
        private data class Entry(val targetShortId: Int, val payload: ByteArray)
        private val entries = LinkedHashMap<String, Entry>()

        override fun put(id: String, targetShortId: Int, payload: ByteArray, nowMs: Long): Boolean {
            entries[id] = Entry(targetShortId, payload)
            return true
        }

        override fun get(id: String): ByteArray? = entries[id]?.payload

        override fun getForTarget(
            targetShortId: Int,
            nowMs: Long
        ): List<ByteArray> = entries.values
            .filter { it.targetShortId == 0 || it.targetShortId == targetShortId }
            .map { it.payload }
    }
}