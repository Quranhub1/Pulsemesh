package com.wavelink.voice

import com.wavelink.security.AuthenticatedPeerHandshake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CallSignalTest {
    private fun signal(type: CallSignalType, ip: String = "", port: Int = 0, codecId: Int = 1) = CallSignal(
        type = type,
        callId = UUID.fromString("00000000-0000-0000-0000-0000000000aa"),
        senderShortId = 100,
        recipientShortId = 200,
        senderIp = ip,
        senderUdpPort = port,
        codecId = codecId,
        sampleRateHz = 16_000,
        createdAtMs = 1_700_000_000_000L
    )

    @Test
    fun inviteAndAcceptRoundTrip() {
        val invite = signal(CallSignalType.INVITE, "10.8.0.2", 48111)
        assertEquals(invite, CallSignal.decode(invite.encode()))

        val accept = signal(CallSignalType.ACCEPT, "10.8.0.1", 48111)
        assertEquals(accept, CallSignal.decode(accept.encode()))
    }

    @Test
    fun controlSignalsRoundTripWithoutMediaEndpoint() {
        val decline = signal(CallSignalType.DECLINE)
        val bye = signal(CallSignalType.BYE)
        val hold = signal(CallSignalType.HOLD)
        val unhold = signal(CallSignalType.UNHOLD)
        assertEquals(decline, CallSignal.decode(decline.encode()))
        assertEquals(bye, CallSignal.decode(bye.encode()))
        assertEquals(hold, CallSignal.decode(hold.encode()))
        assertEquals(unhold, CallSignal.decode(unhold.encode()))
    }

    @Test
    fun decodeRejectsTruncatedTrailingAndInvalidFields() {
        val encoded = signal(CallSignalType.INVITE, "10.8.0.2", 48111).encode()
        assertThrows { CallSignal.decode(encoded.copyOfRange(0, encoded.size - 1)) }
        assertThrows { CallSignal.decode(encoded + byteArrayOf(0)) }
        assertThrows { CallSignal.decode(ByteArray(8)) }
        assertThrows { CallSignal.decode(encoded.copyOf().also { it[0] = 0 }) }
        assertThrows { CallSignal.decode(encoded.copyOf().also { it[2] = 99 }) }
        assertThrows { CallSignal.decode(signal(CallSignalType.INVITE, "10.8.0.2", 70_000).encode()) }
        assertThrows {
            CallSignal.decode(
                signal(CallSignalType.INVITE, "10.8.0.2", 48111, codecId = 3).encode()
            )
        }
    }

    @Test
    fun opusCodecSignalRoundTrips() {
        val opusInvite = signal(CallSignalType.INVITE, "10.8.0.2", 48111, codecId = 2)
        assertEquals(opusInvite, CallSignal.decode(opusInvite.encode()))
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}

class SecureSignalChannelTest {
    private fun keys(): Pair<KeyPair, KeyPair> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val first = generator.generateKeyPair()
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return first to generator.generateKeyPair()
    }

    @Test
    fun secureChannelExchangesSignalsInBothDirections() {
        val (serverIdentity, clientIdentity) = keys()
        val serverFingerprint = AuthenticatedPeerHandshake.fingerprint(serverIdentity.public)
        val clientFingerprint = AuthenticatedPeerHandshake.fingerprint(clientIdentity.public)
        val serverSocket = ServerSocket(0)
        val serverInvite = AtomicReference<CallSignal?>()
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            try {
                val accepted = serverSocket.accept()
                val channel = SecureSignalChannel.accept(
                    accepted,
                    serverIdentity.private,
                    serverIdentity.public,
                    clientFingerprint,
                    timeoutMs = 5_000
                ) ?: run { serverDone.countDown(); return@Thread }
                val invite = channel.receive()
                serverInvite.set(invite)
                channel.send(
                    CallSignal(
                        type = CallSignalType.ACCEPT,
                        callId = UUID.randomUUID(),
                        senderShortId = 200,
                        recipientShortId = 100,
                        senderIp = "10.8.0.1",
                        senderUdpPort = 48111,
                        codecId = 1,
                        sampleRateHz = 16_000,
                        createdAtMs = System.currentTimeMillis()
                    )
                )
                channel.close()
            } finally {
                serverDone.countDown()
            }
        }
        serverThread.start()

        val channel = SecureSignalChannel.connect(
            "127.0.0.1",
            serverSocket.localPort,
            clientIdentity.private,
            clientIdentity.public,
            serverFingerprint,
            isInitiator = true,
            timeoutMs = 5_000
        )
        val invite = CallSignal(
            type = CallSignalType.INVITE,
            callId = UUID.randomUUID(),
            senderShortId = 100,
            recipientShortId = 200,
            senderIp = "10.8.0.2",
            senderUdpPort = 48111,
            codecId = 1,
            sampleRateHz = 16_000,
            createdAtMs = System.currentTimeMillis()
        )
        channel.send(invite)
        val accept = channel.receive()
        channel.close()

        assertTrue("Server did not finish", serverDone.await(5, TimeUnit.SECONDS))
        assertEquals(invite, serverInvite.get())
        assertNotNull("Client did not receive ACCEPT", accept)
        serverSocket.close()
    }

    @Test
    fun serverSideWrongPinIsRejected() {
        val (serverIdentity, clientIdentity) = keys()
        val other = keys().first
        val serverSocket = ServerSocket(0)
        val serverChannel = AtomicReference<SecureSignalChannel?>()
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            try {
                val accepted = serverSocket.accept()
                serverChannel.set(
                    SecureSignalChannel.accept(
                        accepted,
                        serverIdentity.private,
                        serverIdentity.public,
                        AuthenticatedPeerHandshake.fingerprint(other.public),
                        timeoutMs = 5_000
                    )
                )
                accepted.close()
            } finally {
                serverDone.countDown()
            }
        }
        serverThread.start()

        val client = SecureSignalChannel.connect(
            "127.0.0.1",
            serverSocket.localPort,
            clientIdentity.private,
            clientIdentity.public,
            AuthenticatedPeerHandshake.fingerprint(serverIdentity.public),
            isInitiator = true,
            timeoutMs = 5_000
        )
        client.close()
        assertTrue("Server did not finish", serverDone.await(5, TimeUnit.SECONDS))
        assertNull("Server accepted an unpinned client", serverChannel.get())
        serverSocket.close()
    }

    @Test
    fun clientSideWrongPinIsRejected() {
        val (serverIdentity, clientIdentity) = keys()
        val other = keys().first
        val serverSocket = ServerSocket(0)
        val serverThread = Thread {
            val accepted = serverSocket.accept()
            val channel = SecureSignalChannel.accept(
                accepted,
                serverIdentity.private,
                serverIdentity.public,
                AuthenticatedPeerHandshake.fingerprint(clientIdentity.public),
                timeoutMs = 5_000
            )
            // The channel is established, but the client must reject this server identity
            // because it does not match the client's pinned fingerprint.
            Thread.sleep(200)
            channel?.close()
            accepted.close()
        }
        serverThread.start()

        var threw = false
        try {
            SecureSignalChannel.connect(
                "127.0.0.1",
                serverSocket.localPort,
                clientIdentity.private,
                clientIdentity.public,
                AuthenticatedPeerHandshake.fingerprint(other.public),
                isInitiator = true,
                timeoutMs = 5_000
            )
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("Client accepted an unpinned server", threw)
        serverSocket.close()
        serverThread.join(5_000)
    }
}
