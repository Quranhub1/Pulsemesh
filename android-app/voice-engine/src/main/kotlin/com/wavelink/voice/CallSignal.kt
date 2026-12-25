package com.wavelink.voice

import java.nio.ByteBuffer
import java.nio.BufferUnderflowException
import java.util.UUID

enum class CallSignalType {
    INVITE,
    ACCEPT,
    DECLINE,
    BYE,
    HOLD,
    UNHOLD
}

/**
 * Signaling message exchanged over an authenticated, encrypted [com.wavelink.security.EphemeralSecureSession].
 *
 * INVITE/ACCEPT carry the remote UDP endpoint and codec so the caller can start the media path.
 * All fields are length-prefixed/bounded and versioned; decoding rejects trailing or oversized data.
 */
data class CallSignal(
    val type: CallSignalType,
    val callId: UUID,
    val senderShortId: Int,
    val recipientShortId: Int,
    val senderIp: String,
    val senderUdpPort: Int,
    val codecId: Int,
    val sampleRateHz: Int,
    val createdAtMs: Long
) {
    init {
        require(type.ordinal < CALL_SIGNAL_TYPES) { "Unknown call signal type" }
        require(senderUdpPort == 0 || senderUdpPort in 1..65535) { "Invalid UDP port" }
        require(codecId in 0..2) { "Unsupported codec id" }
        require(sampleRateHz == 0 || sampleRateHz == 8_000 || sampleRateHz == 16_000 || sampleRateHz == 24_000 || sampleRateHz == 48_000) {
            "Unsupported sample rate"
        }
        if (type == CallSignalType.INVITE) {
            // The authenticated TCP peer address is authoritative; senderIp may be omitted
            // when Android does not expose a routable Wi-Fi Direct interface address.
            require(senderUdpPort in 1..65535) { "INVITE requires a UDP port" }
            require(codecId != 0) { "INVITE requires a codec" }
            require(sampleRateHz != 0) { "INVITE requires a sample rate" }
        } else if (type == CallSignalType.ACCEPT) {
            require(senderUdpPort in 1..65535) { "ACCEPT requires a UDP port" }
            require(codecId != 0) { "ACCEPT requires a codec" }
            require(sampleRateHz != 0) { "ACCEPT requires a sample rate" }
        } else {
            require(senderIp.isBlank() || senderUdpPort == 0) {
                "$type must not carry a media endpoint"
            }
        }
    }

    fun encode(): ByteArray {
        val ipBytes = senderIp.toByteArray(Charsets.UTF_8)
        require(ipBytes.size <= MAX_IP_BYTES) { "Call signal IP is too long" }
        val size = 2 + 1 + 16 + 4 + 4 + 2 + ipBytes.size + 4 + 4 + 4 + 8
        val buffer = ByteBuffer.allocate(size)
        buffer.put(MAGIC)
        buffer.put(VERSION.toByte())
        buffer.put((type.ordinal + 1).toByte())
        buffer.putLong(callId.mostSignificantBits)
        buffer.putLong(callId.leastSignificantBits)
        buffer.putInt(senderShortId)
        buffer.putInt(recipientShortId)
        buffer.putShort(ipBytes.size.toShort())
        buffer.put(ipBytes)
        buffer.putInt(senderUdpPort)
        buffer.putInt(codecId)
        buffer.putInt(sampleRateHz)
        buffer.putLong(createdAtMs)
        return buffer.array()
    }

    companion object {
        const val VERSION = 1
        private const val MAGIC: Byte = 0x43 // 'C'
        private const val CALL_SIGNAL_TYPES = 6
        private const val MAX_IP_BYTES = 1024

        fun decode(encoded: ByteArray): CallSignal =
            try {
                decodeUnchecked(encoded)
            } catch (_: BufferUnderflowException) {
                throw IllegalArgumentException("Truncated call signal")
            }

        private fun decodeUnchecked(encoded: ByteArray): CallSignal {
            require(encoded.size in 12..MAX_IP_BYTES + 64) { "Call signal is too short or too large" }
            val buffer = ByteBuffer.wrap(encoded)
            require(buffer.get() == MAGIC) { "Invalid call signal magic" }
            require(buffer.get().toInt() and 0xFF == VERSION) { "Unsupported call signal version" }
            val typeId = buffer.get().toInt() and 0xFF
            require(typeId in 1..CALL_SIGNAL_TYPES) { "Unknown call signal type" }
            val type = CallSignalType.entries[typeId - 1]
            val callId = UUID(buffer.getLong(), buffer.getLong())
            val senderShortId = buffer.getInt()
            val recipientShortId = buffer.getInt()
            val ipLength = buffer.getShort().toInt() and 0xFFFF
            require(ipLength in 0..MAX_IP_BYTES && buffer.remaining() >= ipLength) {
                "Invalid call signal IP length"
            }
            val ip = String(ByteArray(ipLength).also(buffer::get), Charsets.UTF_8)
            val senderUdpPort = buffer.getInt()
            val codecId = buffer.getInt()
            val sampleRateHz = buffer.getInt()
            val createdAtMs = buffer.getLong()
            require(!buffer.hasRemaining()) { "Unexpected trailing call signal data" }
            return CallSignal(
                type = type,
                callId = callId,
                senderShortId = senderShortId,
                recipientShortId = recipientShortId,
                senderIp = ip,
                senderUdpPort = senderUdpPort,
                codecId = codecId,
                sampleRateHz = sampleRateHz,
                createdAtMs = createdAtMs
            )
        }
    }
}
