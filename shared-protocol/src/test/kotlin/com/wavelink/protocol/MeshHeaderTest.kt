package com.wavelink.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MeshHeaderTest {
    @Test
    fun headerRoundTripsAllFields() {
        val header = MeshHeader(
            type = MeshProtocol.TYPE_VOICE_FRAME,
            hopCount = 2,
            maxHops = 3,
            flags = 1,
            senderShortId = 0x10203040,
            targetShortId = 0x50607080,
            payloadLength = 320
        )

        assertEquals(header, MeshHeader.fromBytes(header.toBytes()))
    }

    @Test
    fun rejectsTruncatedHeader() {
        assertFailsWith<IllegalArgumentException> {
            MeshHeader.fromBytes(ByteArray(MeshHeader.HEADER_SIZE - 1))
        }
    }
}
