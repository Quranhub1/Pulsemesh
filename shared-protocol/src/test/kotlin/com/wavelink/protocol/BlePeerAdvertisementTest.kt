package com.wavelink.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class BlePeerAdvertisementTest {
    @Test
    fun payloadRoundTripsAllFields() {
        val expected = BlePeerAdvertisement(
            peerShortId = 0x12345678,
            capabilities = 0x800F,
            batteryPercent = 87
        )
        assertEquals(expected, BlePeerAdvertisement.fromBytes(expected.toBytes()))
    }

    @Test
    fun rejectsTruncatedPayload() {
        assertNull(BlePeerAdvertisement.fromBytes(ByteArray(BlePeerAdvertisement.SIZE - 1)))
    }

    @Test
    fun rejectsOutOfRangeBattery() {
        val payload = BlePeerAdvertisement(1, 0, 100).toBytes()
        payload[6] = 101
        assertNull(BlePeerAdvertisement.fromBytes(payload))
    }

    @Test
    fun rejectsInvalidLocalValues() {
        assertFailsWith<IllegalArgumentException> {
            BlePeerAdvertisement(1, 0x10000, 50)
        }
        assertFailsWith<IllegalArgumentException> {
            BlePeerAdvertisement(1, 0, 101)
        }
    }
}
