package com.wavelink.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AuthenticatedPeerHandshakeTest {
    private fun identity(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    @Test
    fun verifiesPinnedIdentityAndSignedEphemeralKey() {
        val initiatorIdentity = identity()
        val responderIdentity = identity()
        val initiatorEphemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val responderEphemeral = EphemeralSecureSession.generateEphemeralKeyPair()

        val initiatorOffer = AuthenticatedPeerHandshake.createOffer(
            initiatorIdentity.private, initiatorIdentity.public, initiatorEphemeral, true
        )
        val responderOffer = AuthenticatedPeerHandshake.createOffer(
            responderIdentity.private, responderIdentity.public, responderEphemeral, false
        )

        val verifiedResponderKey = AuthenticatedPeerHandshake.verifyOffer(
            AuthenticatedPeerHandshake.decode(responderOffer.encode()),
            AuthenticatedPeerHandshake.fingerprint(responderIdentity.public),
            expectedRemoteIsInitiator = false
        )
        val verifiedInitiatorKey = AuthenticatedPeerHandshake.verifyOffer(
            AuthenticatedPeerHandshake.decode(initiatorOffer.encode()),
            AuthenticatedPeerHandshake.fingerprint(initiatorIdentity.public),
            expectedRemoteIsInitiator = true
        )

        assertArrayEquals(responderEphemeral.publicKeyEncoded, verifiedResponderKey)
        assertArrayEquals(initiatorEphemeral.publicKeyEncoded, verifiedInitiatorKey)

        val initiatorSession = EphemeralSecureSession.establish(
            initiatorEphemeral, verifiedResponderKey, true
        )
        val responderSession = EphemeralSecureSession.establish(
            responderEphemeral, verifiedInitiatorKey, false
        )
        try {
            val packet = initiatorSession.encrypt("authenticated hello".toByteArray())
            assertArrayEquals("authenticated hello".toByteArray(), responderSession.decrypt(packet))
        } finally {
            initiatorSession.close()
            responderSession.close()
        }
    }

    @Test
    fun exchangesSignedOffersOverTcpAndCreatesMatchingSessions() {
        val initiatorIdentity = identity()
        val responderIdentity = identity()
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { listener ->
            val responderFuture = executor.submit<EphemeralSecureSession> {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    AuthenticatedPeerHandshake.exchange(
                        socket.getInputStream(),
                        socket.getOutputStream(),
                        responderIdentity.private,
                        responderIdentity.public,
                        AuthenticatedPeerHandshake.fingerprint(initiatorIdentity.public),
                        isInitiator = false
                    )
                }
            }
            val initiatorSession = Socket("127.0.0.1", listener.localPort).use { socket ->
                socket.soTimeout = 5_000
                AuthenticatedPeerHandshake.exchange(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    initiatorIdentity.private,
                    initiatorIdentity.public,
                    AuthenticatedPeerHandshake.fingerprint(responderIdentity.public),
                    isInitiator = true
                )
            }
            val responderSession = responderFuture.get(10, TimeUnit.SECONDS)
            try {
                val packet = initiatorSession.encrypt("paired over tcp".toByteArray())
                assertArrayEquals("paired over tcp".toByteArray(), responderSession.decrypt(packet))
            } finally {
                initiatorSession.close()
                responderSession.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun acceptsAnyOfSeveralPinnedFingerprints() {
        val initiatorIdentity = identity()
        val responderIdentity = identity()
        val outsiderIdentity = identity()
        val executor = Executors.newSingleThreadExecutor()
        ServerSocket(0).use { listener ->
            val responderFuture = executor.submit<EphemeralSecureSession> {
                listener.accept().use { socket ->
                    socket.soTimeout = 5_000
                    AuthenticatedPeerHandshake.exchangeFingerprints(
                        socket.getInputStream(),
                        socket.getOutputStream(),
                        responderIdentity.private,
                        responderIdentity.public,
                        listOf(
                            AuthenticatedPeerHandshake.fingerprint(initiatorIdentity.public),
                            AuthenticatedPeerHandshake.fingerprint(outsiderIdentity.public)
                        ),
                        isInitiator = false
                    )
                }
            }
            val initiatorSession = Socket("127.0.0.1", listener.localPort).use { socket ->
                socket.soTimeout = 5_000
                AuthenticatedPeerHandshake.exchange(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    initiatorIdentity.private,
                    initiatorIdentity.public,
                    AuthenticatedPeerHandshake.fingerprint(responderIdentity.public),
                    isInitiator = true
                )
            }
            val responderSession = responderFuture.get(10, TimeUnit.SECONDS)
            try {
                val packet = initiatorSession.encrypt("multi-pin".toByteArray())
                assertArrayEquals("multi-pin".toByteArray(), responderSession.decrypt(packet))
            } finally {
                initiatorSession.close()
                responderSession.close()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun rejectsWrongIdentityFingerprintAndUnexpectedRole() {
        val peer = identity()
        val other = identity()
        val ephemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val offer = AuthenticatedPeerHandshake.createOffer(
            peer.private, peer.public, ephemeral, false
        )

        assertThrows(IllegalArgumentException::class.java) {
            AuthenticatedPeerHandshake.verifyOffer(
                offer,
                AuthenticatedPeerHandshake.fingerprint(other.public),
                expectedRemoteIsInitiator = false
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            AuthenticatedPeerHandshake.verifyOffer(
                offer,
                AuthenticatedPeerHandshake.fingerprint(peer.public),
                expectedRemoteIsInitiator = true
            )
        }
    }

    @Test
    fun rejectsModifiedEphemeralKey() {
        val peer = identity()
        val ephemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val offer = AuthenticatedPeerHandshake.createOffer(
            peer.private, peer.public, ephemeral, false
        )
        val modified = offer.copy(ephemeralPublicKey = offer.ephemeralPublicKey.copyOf().apply {
            this[this.lastIndex] = (this.last().toInt() xor 1).toByte()
        })

        assertThrows(IllegalArgumentException::class.java) {
            AuthenticatedPeerHandshake.verifyOffer(
                modified,
                AuthenticatedPeerHandshake.fingerprint(peer.public),
                expectedRemoteIsInitiator = false
            )
        }
    }
}
