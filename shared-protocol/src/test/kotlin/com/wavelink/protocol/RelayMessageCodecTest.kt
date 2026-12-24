package com.wavelink.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.UUID

class RelayMessageCodecTest {
    @Test
    fun roundTripsTextAndMetadata() {
        val message = RelayMessage(
            id = UUID.randomUUID(),
            senderShortId = 100,
            recipientShortId = 200,
            createdAtMs = 1_700_000_000_000L,
            text = "hello ✓  café"
        )
        assertArrayEquals(
            message.text.toByteArray(Charsets.UTF_8),
            RelayMessageCodec.decode(RelayMessageCodec.encode(message)).text.toByteArray(Charsets.UTF_8)
        )
        val decoded = RelayMessageCodec.decode(RelayMessageCodec.encode(message))
        assertEquals(message.id, decoded.id)
        assertEquals(message.senderShortId, decoded.senderShortId)
        assertEquals(message.recipientShortId, decoded.recipientShortId)
        assertEquals(message.createdAtMs, decoded.createdAtMs)
    }

    @Test
    fun roundTripsNearMaximumText() {
        val text = "a".repeat(RelayMessage.MAX_TEXT_BYTES)
        val message = RelayMessage.create(1, 2, text)
        assertEquals(text, RelayMessageCodec.decode(RelayMessageCodec.encode(message)).text)
    }

    @Test
    fun rejectsTruncatedTrailingAndBadMagic() {
        val encoded = RelayMessageCodec.encode(RelayMessage.create(1, 2, "hello"))
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessageCodec.decode(encoded.copyOf(encoded.size - 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessageCodec.decode(encoded + byteArrayOf(0))
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessageCodec.decode(encoded.copyOf().also { it[0] = 0 })
        }
    }

    @Test
    fun rejectsInvalidMetadataAndOversizedText() {
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessage(UUID.randomUUID(), 0, 2, 1L, "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessage(UUID.randomUUID(), 1, -1, 1L, "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessage(UUID.randomUUID(), 1, 2, 0L, "x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RelayMessage.create(1, 2, "a".repeat(RelayMessage.MAX_TEXT_BYTES + 1))
        }
    }
}