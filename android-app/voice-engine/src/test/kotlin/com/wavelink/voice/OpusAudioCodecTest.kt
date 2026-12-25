package com.wavelink.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusAudioCodecTest {
    @Test
    fun encodesAndDecodesTwentyMillisecondMonoFrame() {
        val codec = OpusAudioCodec(16_000)
        val pcm = ByteArray(640)
        for (index in 0 until 320) {
            val sample = (12_000.0 * kotlin.math.sin(2.0 * Math.PI * 440.0 * index / 16_000.0)).toInt()
            pcm[index * 2] = sample.toByte()
            pcm[index * 2 + 1] = (sample shr 8).toByte()
        }

        val encoded = codec.encode(pcm)
        val decoded = codec.decode(encoded)

        assertEquals(OpusAudioCodec.CODEC_ID, codec.id)
        assertTrue("Opus should compress a 20 ms voice frame", encoded.size < pcm.size)
        assertEquals(pcm.size, decoded.size)
        assertTrue("Decoded speech frame should contain non-silent samples", decoded.any { it.toInt() != 0 })
    }

    @Test
    fun concealmentAdvancesDecoderAndReturnsOnePcmFrame() {
        val codec = OpusAudioCodec(16_000)
        val encoded = codec.encode(ByteArray(640))
        val decoded = codec.decode(encoded)
        assertEquals(640, decoded.size)
        val concealed = codec.conceal(decoded, 320)
        assertEquals(640, concealed.size)
        val afterLoss = codec.decode(encoded)
        assertEquals(640, afterLoss.size)
    }

    @Test
    fun rejectsIncorrectFrameDuration() {
        val codec = OpusAudioCodec(16_000)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            codec.encode(ByteArray(320))
        }
    }

    @Test
    fun rejectsUnsupportedSampleRate() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            OpusAudioCodec(11_025)
        }
    }
}
