package com.wavelink.voice

/**
 * Converts 16-bit PCM frames to a compact wire representation and back.
 *
 * Implementations must be deterministic and must not depend on call state. The voice engine
 * encodes each captured PCM frame before encryption and decodes each received frame before
 * jitter-buffer playback. Codec IDs are negotiated by call signaling.
 */
interface AudioCodec {
    /** Wire identifier for this codec (0 = PCM, 1 = interim logarithmic). */
    val id: Int

    /** Encodes little-endian signed 16-bit PCM. */
    fun encode(pcm16LittleEndian: ByteArray): ByteArray

    /** Decodes one in-order wire frame to little-endian signed 16-bit PCM. Stateful codecs must be called in sequence order. */
    fun decode(encoded: ByteArray): ByteArray

    /** Reconstructs one missing frame. Stateless codecs default to repeating the last decoded frame or silence. */
    fun conceal(lastDecodedPcm: ByteArray?, frameSamples: Int): ByteArray {
        require(frameSamples > 0)
        val expectedBytes = frameSamples * 2
        return lastDecodedPcm?.takeIf { it.size == expectedBytes }?.copyOf() ?: ByteArray(expectedBytes)
    }
}

/** Uncompressed little-endian PCM; the default for backwards-compatible calls. */
class PcmCodec : AudioCodec {
    override val id: Int = 0

    override fun encode(pcm16LittleEndian: ByteArray): ByteArray = pcm16LittleEndian.copyOf()

    override fun decode(encoded: ByteArray): ByteArray = encoded.copyOf()
}

/**
 * Interim 8-bit logarithmic codec.
 *
 * This is a compact stand-in, not a production speech codec: it has no packet loss concealment,
 * frame loss detection, or Opus-style in-band FEC. Use [PcmCodec] until an Opus integration is
 * available. The code is a simple 7-bit magnitude plus sign mapping with a logarithmic amplitude
 * curve, quantizing 16-bit PCM to 8 bits.
 */
class LogarithmicCodec : AudioCodec {
    override val id: Int = 1

    private val encodeCodes = IntArray(65_536)
    private val decodeSamples = IntArray(256)

    init {
        val sums = LongArray(128)
        val counts = IntArray(128)
        for (magnitude in 0..32_767) {
            val code = encodePositiveCode(magnitude)
            encodeCodes[magnitude + 32_768] = code
            sums[code] += magnitude
            counts[code]++
        }
        for (negative in -32_768..-1) {
            val magnitude = (-negative).coerceAtMost(32_767)
            encodeCodes[negative + 32_768] = 255 - encodePositiveCode(magnitude)
        }
        for (code in 0..127) {
            decodeSamples[code] = if (counts[code] > 0) (sums[code] / counts[code]).toInt() else 0
        }
        for (code in 128..255) {
            decodeSamples[code] = -decodeSamples[255 - code]
        }
        decodeSamples[0] = 0
        decodeSamples[255] = 0
    }

    override fun encode(pcm16LittleEndian: ByteArray): ByteArray {
        require(pcm16LittleEndian.size % 2 == 0) { "PCM frame must contain an even number of bytes" }
        val out = ByteArray(pcm16LittleEndian.size / 2)
        var index = 0
        var offset = 0
        while (offset < pcm16LittleEndian.size) {
            val raw = (pcm16LittleEndian[offset].toInt() and 0xFF) or
                (pcm16LittleEndian[offset + 1].toInt() shl 8)
            val sample = if (raw > 32_767) raw - 65_536 else raw
            out[index++] = encodeCodes[sample + 32_768].toByte()
            offset += 2
        }
        return out
    }

    override fun decode(encoded: ByteArray): ByteArray {
        val out = ByteArray(encoded.size * 2)
        for (index in encoded.indices) {
            val sample = decodeSamples[encoded[index].toInt() and 0xFF]
            out[index * 2] = sample.toByte()
            out[index * 2 + 1] = (sample ushr 8).toByte()
        }
        return out
    }

    private fun encodePositiveCode(magnitude: Int): Int {
        val normalized = magnitude.toDouble() / 32_768.0
        val code = (127.0 * log10(1.0 + 9.0 * normalized) / log10(10.0)).toInt()
        return code.coerceIn(0, 127)
    }

    private fun log10(value: Double): Double = kotlin.math.log10(value)
}
