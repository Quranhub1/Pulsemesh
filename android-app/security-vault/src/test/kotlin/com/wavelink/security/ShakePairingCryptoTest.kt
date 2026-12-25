package com.wavelink.security

import org.junit.Assert.*
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.security.SecureRandom

class ShakePairingCryptoTest {
    private fun identity(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun bytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)

    @Test
    fun bothPeersDeriveIdenticalSasAndLinkKeyFromSignedTranscript() {
        val aliceIdentity = identity()
        val bobIdentity = identity()
        val aliceEphemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val bobEphemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val aliceNonce = bytes(32)
        val bobNonce = bytes(32)
        val aliceId = bytes(16)
        val bobId = bytes(16)
        val aliceMotion = byteArrayOf(2, 4, 6, 8)
        val bobMotion = byteArrayOf(2, 4, 6, 8)
        val aliceCommit = ShakePairingCrypto.createMotionCommitment(aliceMotion, aliceNonce, aliceId)
        val bobCommit = ShakePairingCrypto.createMotionCommitment(bobMotion, bobNonce, bobId)
        val aliceHello = ShakePairingCrypto.createHello(
            aliceIdentity.private, aliceIdentity.public, aliceEphemeral.publicKeyEncoded,
            aliceNonce, aliceId, aliceCommit, true
        )
        val bobHello = ShakePairingCrypto.createHello(
            bobIdentity.private, bobIdentity.public, bobEphemeral.publicKeyEncoded,
            bobNonce, bobId, bobCommit, false
        )
        val verifiedBob = ShakePairingCrypto.verifyHello(
            ShakePairingCrypto.decode(bobHello.encode()),
            ShakePairingCrypto.fingerprint(bobIdentity.public.encoded), false
        )
        val verifiedAlice = ShakePairingCrypto.verifyHello(
            ShakePairingCrypto.decode(aliceHello.encode()),
            ShakePairingCrypto.fingerprint(aliceIdentity.public.encoded), true
        )
        val alice = ShakePairingCrypto.deriveResult(
            aliceEphemeral.keyPair.private, aliceHello, verifiedBob, bobHello
        )
        val bob = ShakePairingCrypto.deriveResult(
            bobEphemeral.keyPair.private, bobHello, verifiedAlice, aliceHello
        )
        try {
            assertEquals(alice.sasCode, bob.sasCode)
            assertArrayEquals(alice.linkKey, bob.linkKey)
            assertArrayEquals(alice.transcriptHash, bob.transcriptHash)
        } finally {
            alice.destroy()
            bob.destroy()
        }
    }

    @Test
    fun commitmentDetectsChangedMotionReveal() {
        val nonce = bytes(32)
        val peerId = bytes(16)
        val summary = byteArrayOf(1, 3, 5, 7)
        val commitment = ShakePairingCrypto.createMotionCommitment(summary, nonce, peerId)
        assertTrue(ShakePairingCrypto.verifyMotionReveal(summary, nonce, peerId, commitment))
        assertFalse(ShakePairingCrypto.verifyMotionReveal(
            byteArrayOf(1, 3, 5, 8), nonce, peerId, commitment
        ))
    }

    @Test
    fun rejectsModifiedSignedHelloAndWrongIdentityPin() {
        val identity = identity()
        val ephemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val nonce = bytes(32)
        val peerId = bytes(16)
        val commitment = ShakePairingCrypto.createMotionCommitment(byteArrayOf(9), nonce, peerId)
        val hello = ShakePairingCrypto.createHello(
            identity.private, identity.public, ephemeral.publicKeyEncoded,
            nonce, peerId, commitment, false
        )
        val modifiedBytes = hello.encode()
        // Locate the commitment after the two length-prefixed keys and fixed nonce/peer ID.
        val input = java.nio.ByteBuffer.wrap(modifiedBytes)
        input.position(2)
        val identityLength = input.short.toInt() and 0xffff
        input.position(input.position() + identityLength)
        val ephemeralLength = input.short.toInt() and 0xffff
        input.position(input.position() + ephemeralLength + 32 + 16)
        modifiedBytes[input.position()] = (modifiedBytes[input.position()].toInt() xor 1).toByte()
        val modified = ShakePairingCrypto.decode(modifiedBytes)
        assertThrows(IllegalArgumentException::class.java) {
            ShakePairingCrypto.verifyHello(
                modified, ShakePairingCrypto.fingerprint(identity.public.encoded), false
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShakePairingCrypto.verifyHello(
                hello, ShakePairingCrypto.fingerprint(identity().public.encoded), false
            )
        }
    }

    @Test
    fun rejectsTamperedEncodedHello() {
        val identity = identity()
        val ephemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val nonce = bytes(32)
        val peerId = bytes(16)
        val commitment = ShakePairingCrypto.createMotionCommitment(byteArrayOf(1), nonce, peerId)
        val encoded = ShakePairingCrypto.createHello(
            identity.private, identity.public, ephemeral.publicKeyEncoded,
            nonce, peerId, commitment, true
        ).encode()
        encoded[encoded.lastIndex] = (encoded.last().toInt() xor 1).toByte()
        val decoded = ShakePairingCrypto.decode(encoded)
        assertThrows(IllegalArgumentException::class.java) {
            ShakePairingCrypto.verifyHello(
                decoded, ShakePairingCrypto.fingerprint(identity.public.encoded), true
            )
        }
    }
}
