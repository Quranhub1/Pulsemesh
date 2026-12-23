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
    fun datagramModeAllowsReorderingAndRejectsReplays() {
        val a = EphemeralSecureSession.generateEphemeralKeyPair()
        val b = EphemeralSecureSession.generateEphemeralKeyPair()
        val sender = EphemeralSecureSession.establish(a, b.publicKeyEncoded, true)
        val receiver = EphemeralSecureSession.establish(b, a.publicKeyEncoded, false)
        try {
            val packets = (0..3).map { sender.encryptDatagram(byteArrayOf(it.toByte())) }
            assertArrayEquals(byteArrayOf(3), receiver.decryptDatagram(packets[3]))
            assertArrayEquals(byteArrayOf(1), receiver.decryptDatagram(packets[1]))
            assertArrayEquals(byteArrayOf(2), receiver.decryptDatagram(packets[2]))
            assertArrayEquals(byteArrayOf(0), receiver.decryptDatagram(packets[0]))
            assertThrows(IllegalArgumentException::class.java) {
                receiver.decryptDatagram(packets[2])
            }
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun datagramAuthenticationFailureDoesNotConsumeSequenceAndUsesSeparateKeys() {
        val a = EphemeralSecureSession.generateEphemeralKeyPair()
        val b = EphemeralSecureSession.generateEphemeralKeyPair()
        val sender = EphemeralSecureSession.establish(a, b.publicKeyEncoded, true)
        val receiver = EphemeralSecureSession.establish(b, a.publicKeyEncoded, false)
        try {
            val streamPacket = sender.encrypt(byteArrayOf(9, 8, 7))
            assertThrows(javax.crypto.AEADBadTagException::class.java) {
                receiver.decryptDatagram(streamPacket)
            }

            val datagram = sender.encryptDatagram(byteArrayOf(1, 3, 5))
            val modified = datagram.copyOf().apply {
                this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte()
            }
            assertThrows(javax.crypto.AEADBadTagException::class.java) {
                receiver.decryptDatagram(modified)
            }
            assertArrayEquals(byteArrayOf(1, 3, 5), receiver.decryptDatagram(datagram))
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun datagramReplayWindowRejectsPacketsOlderThanSixtyFourSequences() {
        val a = EphemeralSecureSession.generateEphemeralKeyPair()
        val b = EphemeralSecureSession.generateEphemeralKeyPair()
        val sender = EphemeralSecureSession.establish(a, b.publicKeyEncoded, true)
        val receiver = EphemeralSecureSession.establish(b, a.publicKeyEncoded, false)
        try {
            val packets = (0..64).map { sender.encryptDatagram(byteArrayOf(it.toByte())) }
            receiver.decryptDatagram(packets.last())
            assertThrows(IllegalArgumentException::class.java) {
                receiver.decryptDatagram(packets.first())
            }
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
