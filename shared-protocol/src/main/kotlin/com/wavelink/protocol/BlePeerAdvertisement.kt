package com.wavelink.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * BLE service-data payload. Legacy v1 records (7 bytes) remain readable; v2 appends
 * a short display name so nearby Pulsemesh installations show a consistent label.
 */
data class BlePeerAdvertisement(
    val peerShortId: Int,
    val capabilities: Int,
    val batteryPercent: Int,
    val deviceName: String = ""
) {
    init {
        require(capabilities in 0..0xFFFF) { "Capabilities must fit an unsigned 16-bit value" }
        require(batteryPercent in 0..100) { "Battery percentage must be between 0 and 100" }
    }

    fun toBytes(): ByteArray {
        val safeName = deviceName.trim()
            .replace(Regex("[^A-Za-z0-9 _-]"), "")
            .take(MAX_NAME_BYTES)
            .toByteArray(StandardCharsets.US_ASCII)
        return ByteBuffer.allocate(HEADER_SIZE + 1 + safeName.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(peerShortId)
            .putShort(capabilities.toShort())
            .put(batteryPercent.toByte())
            .put(safeName.size.toByte())
            .put(safeName)
            .array()
    }

    companion object {
        const val SIZE = 7
        private const val HEADER_SIZE = 7
        private const val MAX_NAME_BYTES = 16

        /** Returns null for truncated records or invalid battery values. */
        fun fromBytes(bytes: ByteArray): BlePeerAdvertisement? {
            if (bytes.size < SIZE) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val peerShortId = buffer.int
            val capabilities = buffer.short.toInt() and 0xFFFF
            val battery = buffer.get().toInt() and 0xFF
            if (battery !in 0..100) return null
            if (bytes.size == SIZE) return BlePeerAdvertisement(peerShortId, capabilities, battery)
            if (bytes.size < HEADER_SIZE + 1) return null
            val nameLength = buffer.get().toInt() and 0xFF
            if (nameLength > MAX_NAME_BYTES || buffer.remaining() != nameLength) return null
            val nameBytes = ByteArray(nameLength).also(buffer::get)
            val name = String(nameBytes, StandardCharsets.US_ASCII).trim()
            return BlePeerAdvertisement(peerShortId, capabilities, battery, name)
        }
    }
}
