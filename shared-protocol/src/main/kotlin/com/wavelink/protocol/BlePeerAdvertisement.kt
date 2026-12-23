package com.wavelink.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Version-1 BLE service-data payload shared by the scanner and advertiser.
 *
 * Wire format (big-endian): peer short ID (4 bytes), capability flags (2 bytes),
 * battery percentage (1 byte). BLE presence data is public and is not an identity proof.
 */
data class BlePeerAdvertisement(
    val peerShortId: Int,
    val capabilities: Int,
    val batteryPercent: Int
) {
    init {
        require(capabilities in 0..0xFFFF) { "Capabilities must fit an unsigned 16-bit value" }
        require(batteryPercent in 0..100) { "Battery percentage must be between 0 and 100" }
    }

    fun toBytes(): ByteArray = ByteBuffer.allocate(SIZE)
        .order(ByteOrder.BIG_ENDIAN)
        .putInt(peerShortId)
        .putShort(capabilities.toShort())
        .put(batteryPercent.toByte())
        .array()

    companion object {
        const val SIZE = 7

        /** Returns null for truncated records or invalid battery values. */
        fun fromBytes(bytes: ByteArray): BlePeerAdvertisement? {
            if (bytes.size < SIZE) return null
            val buffer = ByteBuffer.wrap(bytes, 0, SIZE).order(ByteOrder.BIG_ENDIAN)
            val peerShortId = buffer.int
            val capabilities = buffer.short.toInt() and 0xFFFF
            val battery = buffer.get().toInt() and 0xFF
            if (battery !in 0..100) return null
            return BlePeerAdvertisement(peerShortId, capabilities, battery)
        }
    }
}
