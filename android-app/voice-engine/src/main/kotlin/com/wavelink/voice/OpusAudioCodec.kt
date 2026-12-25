package com.wavelink.voice

import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder

/**
 * Stateful mono Opus codec for fixed-duration 16-bit little-endian PCM frames.
 *
 * Encoder and decoder state are independent, so capture and receive may use separate sides.
 * The individual encoder/decoder calls are synchronized because Concentus instances are not
 * thread-safe.
 *
 * Not selected by call signaling yet: the receive path must reorder datagrams before invoking
 * this stateful decoder. Enabling it earlier would let packet reordering corrupt decoder state.
 */
class OpusAudioCodec(
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
    private val channels: Int = 1
) : AudioCodec {
    override val id: Int = CODEC_ID
    private val frameSamples: Int
    private val encoder: OpusEncoder
    private val decoder: OpusDecoder

    init {
        require(sampleRateHz in SUPPORTED_SAMPLE_RATES) { "Unsupported Opus sample rate: $sampleRateHz" }
        require(channels == 1) { "Pulsemesh currently supports mono Opus only" }
        frameSamples = sampleRateHz / 50
        encoder = OpusEncoder(sampleRateHz, channels, OpusApplication.OPUS_APPLICATION_VOIP)
        decoder = OpusDecoder(sampleRateHz, channels)
    }

    @Synchronized
    override fun encode(pcm16LittleEndian: ByteArray): ByteArray {
        require(pcm16LittleEndian.size == frameSamples * BYTES_PER_SAMPLE) {
            "Opus requires exactly one 20 ms PCM frame (${frameSamples * BYTES_PER_SAMPLE} bytes)"
        }
        val pcm = ShortArray(frameSamples) { index ->
            val low = pcm16LittleEndian[index * 2].toInt() and 0xFF
            val high = pcm16LittleEndian[index * 2 + 1].toInt()
            ((high shl 8) or low).toShort()
        }
        val encoded = ByteArray(MAX_PACKET_BYTES)
        val length = encoder.encode(pcm, 0, frameSamples, encoded, 0, encoded.size)
        require(length in 1..encoded.size) { "Opus encoder returned an invalid packet length: $length" }
        return encoded.copyOf(length)
    }

    @Synchronized
    override fun decode(encoded: ByteArray): ByteArray {
        require(encoded.isNotEmpty() && encoded.size <= MAX_PACKET_BYTES) { "Invalid Opus packet size" }
        val pcm = ShortArray(frameSamples)
        val decodedSamples = decoder.decode(encoded, 0, encoded.size, pcm, 0, frameSamples, false)
        require(decodedSamples == frameSamples) {
            "Opus returned $decodedSamples samples; expected $frameSamples"
        }
        return ByteArray(frameSamples * BYTES_PER_SAMPLE).also { output ->
            for (index in 0 until frameSamples) {
                val sample = pcm[index].toInt()
                output[index * 2] = sample.toByte()
                output[index * 2 + 1] = (sample shr 8).toByte()
            }
        }
    }

    /** Advances the Opus decoder through one lost 20 ms frame using codec-native PLC. */
    @Synchronized
    override fun conceal(lastDecodedPcm: ByteArray?, frameSamples: Int): ByteArray {
        require(frameSamples == this.frameSamples) { "Unexpected Opus concealment frame size" }
        val pcm = ShortArray(frameSamples)
        val decodedSamples = decoder.decode(null, 0, 0, pcm, 0, frameSamples, false)
        require(decodedSamples == frameSamples) {
            "Opus PLC returned $decodedSamples samples; expected $frameSamples"
        }
        return ByteArray(frameSamples * BYTES_PER_SAMPLE).also { output ->
            for (index in 0 until frameSamples) {
                val sample = pcm[index].toInt()
                output[index * 2] = sample.toByte()
                output[index * 2 + 1] = (sample shr 8).toByte()
            }
        }
    }

    companion object {
        const val CODEC_ID = 2
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        private const val BYTES_PER_SAMPLE = 2
        private const val MAX_PACKET_BYTES = 1_275
        private val SUPPORTED_SAMPLE_RATES = setOf(8_000, 12_000, 16_000, 24_000, 48_000)
    }
}
