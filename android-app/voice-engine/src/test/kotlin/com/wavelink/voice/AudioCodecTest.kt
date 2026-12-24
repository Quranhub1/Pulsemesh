package com.wavelink.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCodecTest {
    @Test
    fun pcmCodecIsIdentity() {
        val pcm = shortPcm(intArrayOf(0, 1, -1, 12345, -12345, 32767, -32768))
        val codec = PcmCodec()
        assertArrayEquals(pcm, codec.encode(pcm))
        assertArrayEquals(pcm, codec.decode(codec.encode(pcm)))
    }

    @Test
    fun logarithmicCodecRoundTripsQuietAndLoudSamples() {
        val codec = LogarithmicCodec()
        val input = shortPcm(intArrayOf(0, 1, -1, 100, -100, 1000, -1000, 20000, -20000, 32767, -32768))
        val encoded = codec.encode(input)
        val decoded = shortsToPcm(codec.decode(encoded))
        assertEquals(0, decoded[0])
        assertTrue(
            "Loud positive sample should survive, encoded=${encoded[9].toInt()} decoded=${decoded[9]}",
            decoded[9] > 28000
        )
        assertTrue(
            "Loud negative sample should survive, encoded=${encoded[10].toInt()} decoded=${decoded[10]}",
            decoded[10] < -28000
        )
        assertTrue("Large positive sample should be preserved, was ${decoded[7]}", kotlin.math.abs(decoded[7].toInt() - 20000) < 2000)
        assertTrue("Large negative sample should be preserved, was ${decoded[8]}", kotlin.math.abs(decoded[8].toInt() + 20000) < 2000)
        assertTrue("Small samples should be approximately preserved", kotlin.math.abs(decoded[3].toInt()) <= 200)
        assertTrue("Small samples should be approximately preserved", kotlin.math.abs(decoded[4].toInt()) <= 200)
    }

    @Test
    fun logarithmicCodecTracksASineWave() {
        val codec = LogarithmicCodec()
        val sampleRate = 16_000
        val frames = 16_000
        val amplitude = 20_000
        val pcm = ByteArray(frames * 2)
        for (index in 0 until frames) {
            val value = (amplitude * kotlin.math.sin(2.0 * Math.PI * 1000.0 * index / sampleRate))
                .toInt()
            pcm[index * 2] = value.toByte()
            pcm[index * 2 + 1] = (value ushr 8).toByte()
        }
        val decoded = shortsToPcm(codec.decode(codec.encode(pcm)))
        var sumSquares = 0L
        var referenceSquares = 0L
        for (index in 0 until frames) {
            val error = decoded[index].toInt() - samplePcm(pcm, index)
            sumSquares += error * error
            referenceSquares += samplePcm(pcm, index) * samplePcm(pcm, index)
        }
        val rmsError = kotlin.math.sqrt(sumSquares.toDouble() / frames)
        val signalRms = kotlin.math.sqrt(referenceSquares.toDouble() / frames)
        assertTrue("Codec RMS error $rmsError too large", rmsError < signalRms * 0.2)
        assertTrue("Decoded signal should not be silent", rmsError < 2000)
    }

    @Test
    fun logarithmicCodecRejectsOddPcmLength() {
        assertThrows(IllegalArgumentException::class.java) {
            LogarithmicCodec().encode(ByteArray(3))
        }
    }

    private fun shortPcm(values: IntArray): ByteArray {
        val out = ByteArray(values.size * 2)
        for (index in values.indices) {
            out[index * 2] = values[index].toByte()
            out[index * 2 + 1] = (values[index] ushr 8).toByte()
        }
        return out
    }

    private fun shortsToPcm(bytes: ByteArray): IntArray =
        IntArray(bytes.size / 2) { index ->
            val low = bytes[index * 2].toInt() and 0xFF
            val high = bytes[index * 2 + 1].toInt() and 0xFF
            val raw = (high shl 8) or low
            if (raw > 32_767) raw - 65_536 else raw
        }

    private fun samplePcm(pcm: ByteArray, index: Int): Int {
        val low = pcm[index * 2].toInt() and 0xFF
        val high = pcm[index * 2 + 1].toInt() and 0xFF
        val raw = (high shl 8) or low
        return if (raw > 32_767) raw - 65_536 else raw
    }
}
