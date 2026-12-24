package com.wavelink.relay

import com.wavelink.protocol.AesGcmAtRestCodec
import com.wavelink.protocol.RelayCache
import com.wavelink.protocol.RelayEnvelope
import com.wavelink.protocol.RelayForwarder
import com.wavelink.protocol.RelayPeerEndpoint
import com.wavelink.protocol.RelayReceipt
import com.wavelink.protocol.RelayTransport
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID

class EncryptedRelayCacheStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun storesCiphertextAndRoundTripsPayloads() {
        val directory = temporaryFolder.newFolder("cache")
        val key = AesGcmAtRestCodec.randomKey()
        val cache = EncryptedRelayCacheStore(RelayCacheStore(directory), AesGcmAtRestCodec(key))
        val payload = "top-secret-relay-payload".toByteArray()

        val now = System.currentTimeMillis()
        assertTrue(cache.put("message-1", 42, payload, now))
        assertArrayEquals(payload, cache.get("message-1"))

        val raw = File(directory, "message-1.bin").readBytes()
        assertFalse("Relay cache must not persist plaintext payloads", String(raw).contains("top-secret-relay-payload"))
        assertFalse("Ciphertext should equal the plaintext", raw.contentEquals(payload))
    }

    @Test
    fun rejectsTamperedEntriesAndWrongKeys() {
        val directory = temporaryFolder.newFolder("cache")
        val key = AesGcmAtRestCodec.randomKey()
        val cache = EncryptedRelayCacheStore(RelayCacheStore(directory), AesGcmAtRestCodec(key))
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7)
        assertTrue(cache.put("message-1", 42, payload, System.currentTimeMillis()))

        val tampered = File(directory, "message-1.bin").readBytes().copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0xFF).toByte()
        File(directory, "message-1.bin").writeBytes(tampered)
        assertNull(cache.get("message-1"))

        val wrongKey = EncryptedRelayCacheStore(
            RelayCacheStore(directory),
            AesGcmAtRestCodec(AesGcmAtRestCodec.randomKey())
        )
        assertNull(wrongKey.get("message-1"))
    }

    @Test
    fun forwarderStoresAndReadsEncryptedEnvelope() {
        val directory = temporaryFolder.newFolder("cache-forward")
        val key = AesGcmAtRestCodec.randomKey()
        val cache: RelayCache = EncryptedRelayCacheStore(RelayCacheStore(directory), AesGcmAtRestCodec(key))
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
        val now = System.currentTimeMillis()
        val forwarder = RelayForwarder(
            cache,
            transport,
            localEndpoint = RelayPeerEndpoint("relay", 48110),
            maxHops = 3,
            clock = { now }
        )
        val envelope = signedEnvelope(now)

        assertEquals(
            RelayReceipt.StoredAndForwarded,
            forwarder.receive(envelope, source = RelayPeerEndpoint("peer", 48111), nowMs = now)
        )
        assertArrayEquals(envelope.encode(), cache.get(envelope.messageId.toString()))
        assertEquals(
            RelayReceipt.Duplicate,
            forwarder.receive(envelope, source = RelayPeerEndpoint("peer", 48111), nowMs = now)
        )
    }

    @Test
    fun getForTargetDecryptsOfflineEnvelopesFromEncryptedCache() {
        val directory = temporaryFolder.newFolder("cache-target")
        val key = AesGcmAtRestCodec.randomKey()
        val cache = EncryptedRelayCacheStore(
            RelayCacheStore(directory),
            AesGcmAtRestCodec(key)
        )
        val addressed = "for-peer-42".toByteArray()
        val broadcast = "broadcast".toByteArray()
        val otherPeer = "for-peer-99".toByteArray()

        assertTrue(cache.put("message-42", 42, addressed, System.currentTimeMillis()))
        assertTrue(cache.put("message-all", 0, broadcast, System.currentTimeMillis()))
        assertTrue(cache.put("message-99", 99, otherPeer, System.currentTimeMillis()))

        val delivered = cache.getForTarget(42)
        assertEquals(2, delivered.size)
        assertTrue(delivered.any { it.contentEquals(addressed) })
        assertTrue(delivered.any { it.contentEquals(broadcast) })
        assertFalse(delivered.any { it.contentEquals(otherPeer) })
    }

    @Test
    fun entriesSurviveCacheReopen() {
        val directory = temporaryFolder.newFolder("cache")
        val key = AesGcmAtRestCodec.randomKey()
        val first = EncryptedRelayCacheStore(RelayCacheStore(directory), AesGcmAtRestCodec(key))
        val payload = "persisted".toByteArray()
        assertTrue(first.put("message-2", 7, payload, System.currentTimeMillis()))

        val reopened = EncryptedRelayCacheStore(RelayCacheStore(directory), AesGcmAtRestCodec(key))
        assertArrayEquals(payload, reopened.get("message-2"))
        assertEquals(payload.size.toLong(), reopened.get("message-2")!!.size.toLong())
    }

    private fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    private fun signedEnvelope(now: Long): RelayEnvelope {
        val keyPair = generateKeyPair()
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