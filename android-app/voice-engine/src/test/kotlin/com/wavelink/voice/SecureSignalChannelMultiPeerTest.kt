package com.wavelink.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SecureSignalChannelMultiPeerTest {
    private fun identity(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    @Test
    fun acceptsAnyPinnedClientAndMatchesSession() {
        val initiator = identity()
        val responder = identity()
        val outsider = identity()
        val executor = Executors.newSingleThreadExecutor()

        ServerSocket(0).use { listener ->
            val responderFuture = executor.submit<SecureSignalChannel> {
                listener.accept().use { socket ->
                    SecureSignalChannel.accept(
                        socket,
                        responder.private,
                        responder.public,
                        listOf(
                            com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(initiator.public),
                            com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(outsider.public)
                        ),
                        timeoutMs = 5_000
                    )!!
                }
            }

            val initiatorChannel = SecureSignalChannel.connect(
                host = "127.0.0.1",
                port = listener.localPort,
                identityPrivateKey = initiator.private,
                identityPublicKey = initiator.public,
                expectedFingerprints = listOf(
                    com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(responder.public)
                ),
                isInitiator = true,
                timeoutMs = 5_000
            )
            val responderChannel = responderFuture.get(10, TimeUnit.SECONDS)
            assertNotNull(responderChannel)

            try {
                val packet = initiatorChannel.session().encrypt("multi-pin".toByteArray())
                assertArrayEquals(
                    "multi-pin".toByteArray(),
                    responderChannel.session().decrypt(packet)
                )
            } finally {
                initiatorChannel.close()
                responderChannel.close()
                executor.shutdownNow()
            }
        }
    }
}