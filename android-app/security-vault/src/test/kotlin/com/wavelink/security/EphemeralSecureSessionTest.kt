package com.wavelink.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class EphemeralSecureSessionTest {
    @Test
    fun peersDeriveMatchingDirectionalKeysAndExchangeMessages() {
        val aliceKeys = EphemeralSecureSession.generateEphemeralKeyPair()
        val bobKeys = EphemeralSecureSession.generateEphemeralKeyPair()
        val alice = EphemeralSecureSession.establish(aliceKeys, bobKeys.publicKeyEncoded, true)
        val bob = EphemeralSecureSession.establish(bobKeys, aliceKeys.publicKeyEncoded, false)

        try {
            val first = alice.encrypt("hello bob".toByteArray())
            assertArrayEquals("hello bob".toByteArray(), bob.decrypt(first))

            val reply = bob.encrypt("hello alice".toByteArray())
            assertArrayEquals("hello alice".toByteArray(), alice.decrypt(reply))
        } finally {
            alice.close()
            bob.close()
        }
    }

    @Test
    fun rejectsReplayedPackets() {
        val a = EphemeralSecureSession.generateEphemeralKeyPair()
        val b = EphemeralSecureSession.generateEphemeralKeyPair()
        val sender = EphemeralSecureSession.establish(a, b.publicKeyEncoded, true)
        val receiver = EphemeralSecureSession.establish(b, a.publicKeyEncoded, false)
        try {
            val packet = sender.encrypt(byteArrayOf(1, 2, 3))
            receiver.decrypt(packet)
            assertThrows(IllegalArgumentException::class.java) { receiver.decrypt(packet) }
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun rejectsModifiedCiphertextWithoutAdvancingReceiveSequence() {
        val a = EphemeralSecureSession.generateEphemeralKeyPair()
        val b = EphemeralSecureSession.generateEphemeralKeyPair()
        val sender = EphemeralSecureSession.establish(a, b.publicKeyEncoded, true)
        val receiver = EphemeralSecureSession.establish(b, a.publicKeyEncoded, false)
        try {
            val packet = sender.encrypt(byteArrayOf(4, 5, 6))
            packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
            assertThrows(javax.crypto.AEADBadTagException::class.java) { receiver.decrypt(packet) }
        } finally {
            sender.close()
            receiver.close()
        }
    }
}
