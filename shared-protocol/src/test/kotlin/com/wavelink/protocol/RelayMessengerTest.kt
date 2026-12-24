package com.wavelink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class RelayMessengerTest {
    @Test
    fun deliversEncryptedMessageThroughRelayNode() {
        val protector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val keyA = generateKeyPair()
        val keyB = generateKeyPair()
        val nodeB = RelayNode(
            cache = InMemoryRelayCache(),
            peers = emptyList(),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        ).also { it.start() }
        val nodeA = RelayNode(
            cache = InMemoryRelayCache(),
            peers = listOf(RelayPeerEndpoint("127.0.0.1", nodeB.actualPort)),
            bindPort = 0,
            bindAddress = "127.0.0.1"
        ).also { it.start() }

        val received = mutableListOf<RelayMessage>()
        try {
            val messengerB = RelayMessenger(
                localShortId = 200,
                identityPrivateKey = keyB.private,
                identityPublicKey = keyB.public.encoded,
                protector = protector,
                sendEnvelope = { envelope -> nodeB.send(envelope) },
                onMessage = { message, _ -> received += message }
            )
            nodeB.addEnvelopeListener { envelope, source ->
                messengerB.onEnvelope(envelope, source)
            }

            val messengerA = RelayMessenger(
                localShortId = 100,
                identityPrivateKey = keyA.private,
                identityPublicKey = keyA.public.encoded,
                protector = protector,
                sendEnvelope = { envelope -> nodeA.send(envelope) },
                onMessage = { _, _ -> }
            )
            assertEquals(
                RelayReceipt.StoredAndForwarded,
                messengerA.sendText("hello ✓ through relay", 200)
            )

            awaitUntil(3_000) { received.isNotEmpty() }
            assertEquals(1, received.size)
            assertEquals("hello ✓ through relay", received.single().text)
            assertEquals(100, received.single().senderShortId)
            assertEquals(200, received.single().recipientShortId)
            val cachedEnvelopes = nodeB.cachedEnvelopesForTarget(200)
            assertEquals(1, cachedEnvelopes.size)
            assertEquals(received.single().id, cachedEnvelopes.single().messageId)
            assertEquals(1, received.size)
        } finally {
            nodeA.close()
            nodeB.close()
        }
    }

    @Test
    fun rejectsMessagesEncryptedWithAnotherKey() {
        val protector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val wrongProtector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val keyA = generateKeyPair()
        val keyB = generateKeyPair()
        val received = mutableListOf<RelayMessage>()
        val messengerB = RelayMessenger(
            localShortId = 200,
            identityPrivateKey = keyB.private,
            identityPublicKey = keyB.public.encoded,
            protector = wrongProtector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { message, _ -> received += message }
        )
        val messengerA = RelayMessenger(
            localShortId = 100,
            identityPrivateKey = keyA.private,
            identityPublicKey = keyA.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { _, _ -> }
        )

        val envelope = messengerA.createEnvelope("wrong key", 200)
        assertFalse(messengerB.onEnvelope(envelope, RelayPeerEndpoint("peer", 1)))
        assertTrue(received.isEmpty())
    }

    @Test
    fun messengerDeduplicatesByMessageId() {
        val protector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val keyA = generateKeyPair()
        val keyB = generateKeyPair()
        val received = mutableListOf<RelayMessage>()
        val messengerA = RelayMessenger(
            localShortId = 100,
            identityPrivateKey = keyA.private,
            identityPublicKey = keyA.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { _, _ -> }
        )
        val messengerB = RelayMessenger(
            localShortId = 200,
            identityPrivateKey = keyB.private,
            identityPublicKey = keyB.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { message, _ -> received += message }
        )
        val envelope = messengerA.createEnvelope("duplicate", 200)
        assertTrue(messengerB.onEnvelope(envelope, RelayPeerEndpoint("peer", 1)))
        assertFalse(messengerB.onEnvelope(envelope, RelayPeerEndpoint("peer", 1)))
        assertEquals(1, received.size)
    }

    @Test
    fun rejectsRecipientMismatchAndTamperedPayloads() {
        val protector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val keyA = generateKeyPair()
        val keyB = generateKeyPair()
        val messengerB = RelayMessenger(
            localShortId = 200,
            identityPrivateKey = keyB.private,
            identityPublicKey = keyB.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { _, _ -> }
        )
        val messengerA = RelayMessenger(
            localShortId = 100,
            identityPrivateKey = keyA.private,
            identityPublicKey = keyA.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { _, _ -> }
        )

        assertFalse(messengerB.onEnvelope(
            messengerA.createEnvelope("not for me", 300),
            RelayPeerEndpoint("peer", 1)
        ))

        val tampered = messengerA.createEnvelope("tampered", 200)
        val bytes = tampered.payload.copyOf()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        assertFalse(messengerB.onEnvelope(tampered.copy(payload = bytes), RelayPeerEndpoint("peer", 1)))

        assertFalse(messengerB.onEnvelope(
            messengerA.createEnvelope("re-routed", 200).copy(recipientShortId = 300),
            RelayPeerEndpoint("peer", 1)
        ))
    }

    @Test
    fun supportsBroadcastMessages() {
        val protector = AesGcmMessageProtector(AesGcmAtRestCodec.randomKey())
        val keyA = generateKeyPair()
        val keyB = generateKeyPair()
        val received = mutableListOf<RelayMessage>()
        val messengerB = RelayMessenger(
            localShortId = 200,
            identityPrivateKey = keyB.private,
            identityPublicKey = keyB.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { message, _ -> received += message }
        )
        val messengerA = RelayMessenger(
            localShortId = 100,
            identityPrivateKey = keyA.private,
            identityPublicKey = keyA.public.encoded,
            protector = protector,
            sendEnvelope = { envelope -> RelayReceipt.StoredAndForwarded },
            onMessage = { _, _ -> }
        )

        assertTrue(messengerB.onEnvelope(
            messengerA.createEnvelope("everyone", 0),
            RelayPeerEndpoint("peer", 1)
        ))
        assertEquals("everyone", received.single().text)
        assertEquals(0, received.single().recipientShortId)
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue("Condition was not met within ${timeoutMs}ms", condition())
    }

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }
}