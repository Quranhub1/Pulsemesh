package com.wavelink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MeshHeaderTest {

    @Test
    fun toBytesAndFromBytesRoundtrip() {
        val original = MeshHeader(
            type = MeshProtocol.TYPE_VOICE_FRAME,
            hopCount = 1,
            maxHops = 3,
            flags = 0x01,
            senderShortId = 0x12345678.toInt(),
            targetShortId = 0x87654321.toInt(),
            payloadLength = 320
        )

        val bytes = original.toBytes()
        assertEquals(MeshHeader.HEADER_SIZE, bytes.size)

        val restored = MeshHeader.fromBytes(bytes)
        assertEquals(original.type, restored.type)
        assertEquals(original.hopCount, restored.hopCount)
        assertEquals(original.maxHops, restored.maxHops)
        assertEquals(original.flags, restored.flags)
        assertEquals(original.senderShortId, restored.senderShortId)
        assertEquals(original.targetShortId, restored.targetShortId)
        assertEquals(original.payloadLength, restored.payloadLength)
    }

    @Test
    fun toBytesProducesConsistentLayout() {
        val header = MeshHeader(
            type = 0x03,
            hopCount = 0,
            maxHops = 3,
            flags = 0,
            senderShortId = 1,
            targetShortId = 2,
            payloadLength = 100
        )

        val bytes = header.toBytes()

        // [0] type
        assertEquals(0x03.toByte(), bytes[0])
        // [1] hopCount
        assertEquals(0.toByte(), bytes[1])
        // [2] maxHops
        assertEquals(3.toByte(), bytes[2])
        // [3] flags
        assertEquals(0.toByte(), bytes[3])
        // [4..7] senderShortId = 1 (big-endian)
        assertEquals(0.toByte(), bytes[4])
        assertEquals(0.toByte(), bytes[5])
        assertEquals(0.toByte(), bytes[6])
        assertEquals(1.toByte(), bytes[7])
        // [8..11] targetShortId = 2
        assertEquals(2.toByte(), bytes[11])
        // [12..15] payloadLength = 100
        assertEquals(0.toByte(), bytes[12])
        assertEquals(0.toByte(), bytes[13])
        assertEquals(0.toByte(), bytes[14])
        assertEquals(100.toByte(), bytes[15])
    }

    @Test
    fun fromBytesRejectsShortBuffer() {
        try {
            MeshHeader.fromBytes(ByteArray(15))
            throw AssertionError("Expected IllegalArgumentException but no exception was thrown")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun headerSizeIsSixteen() {
        assertEquals(16, MeshHeader.HEADER_SIZE)
    }
}
