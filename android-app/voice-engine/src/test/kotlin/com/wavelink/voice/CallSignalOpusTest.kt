package com.wavelink.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class CallSignalOpusTest {
    @Test
    fun opusCodecIdRoundTripsThroughCallSignaling() {
        val invite = CallSignal(
            type = CallSignalType.INVITE,
            callId = UUID.randomUUID(),
            senderShortId = 10,
            recipientShortId = 20,
            senderIp = "192.168.49.1",
            senderUdpPort = 48_111,
            codecId = OpusAudioCodec.CODEC_ID,
            sampleRateHz = 16_000,
            createdAtMs = 1_700_000_000_000L
        )

        val decoded = CallSignal.decode(invite.encode())

        assertEquals(OpusAudioCodec.CODEC_ID, decoded.codecId)
        assertEquals(16_000, decoded.sampleRateHz)
        assertEquals(invite.callId, decoded.callId)
    }
}
