package com.wavelink.protocol

import java.nio.ByteBuffer

object MeshProtocol {
    // Hard system constraints from architecture specification
    const val MAX_LIVE_VOICE_HOPS: Int = 3
    const val DEFAULT_RELAY_CACHE_BYTES: Long = 250L * 1024L * 1024L // 250 MB
    const val RELAY_TTL_MILLIS: Long = 24L * 60L * 60L * 1000L // 24 hours
    const val LOW_BATTERY_LEAF_THRESHOLD: Int = 25 // Below 25% -> receive/leaf only

    // Default local ports (offline LAN / Wi-Fi Direct)
    const val DEFAULT_CONTROL_TCP_PORT: Int = 48110
    const val DEFAULT_VOICE_UDP_PORT: Int = 48111
    const val DEFAULT_MEDIA_TCP_PORT: Int = 48112
    const val DEFAULT_RELAY_TCP_PORT: Int = 48113
    const val DEFAULT_WEB_PORTAL_PORT: Int = 8080

    // Packet types
    const val TYPE_PING: Byte = 0x01
    const val TYPE_PONG: Byte = 0x02
    const val TYPE_VOICE_FRAME: Byte = 0x03
    const val TYPE_MEDIA_CHUNK: Byte = 0x04
    const val TYPE_RELAY_ENVELOPE: Byte = 0x05
    const val TYPE_SIGNED_PROMO: Byte = 0x06

    // Capability flags bitmask for BLE discovery
    const val CAP_VOICE_CALL: Int = 1 shl 0
    const val CAP_MEDIA_SHARE: Int = 1 shl 1
    const val CAP_RELAY_NODE: Int = 1 shl 2
    const val CAP_WEB_PORTAL: Int = 1 shl 3
}

/**
 * 16-byte compact binary frame header:
 * [0]     : type (1 byte)
 * [1]     : hopCount (1 byte)
 * [2]     : maxHops (1 byte)
 * [3]     : flags (1 byte)
 * [4..7]  : senderShortId (4 bytes, Int)
 * [8..11] : targetShortId (4 bytes, Int; 0 = broadcast/relay)
 * [12..15]: payloadLength (4 bytes, Int)
 */
data class MeshHeader(
    val type: Byte,
    val hopCount: Byte,
    val maxHops: Byte,
    val flags: Byte,
    val senderShortId: Int,
    val targetShortId: Int,
    val payloadLength: Int
) {
    fun toBytes(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE)
        buf.put(type)
        buf.put(hopCount)
        buf.put(maxHops)
        buf.put(flags)
        buf.putInt(senderShortId)
        buf.putInt(targetShortId)
        buf.putInt(payloadLength)
        return buf.array()
    }

    companion object {
        const val HEADER_SIZE = 16

        fun fromBytes(bytes: ByteArray): MeshHeader {
            require(bytes.size >= HEADER_SIZE) { "Buffer smaller than 16-byte header" }
            val buf = ByteBuffer.wrap(bytes, 0, HEADER_SIZE)
            return MeshHeader(
                type = buf.get(),
                hopCount = buf.get(),
                maxHops = buf.get(),
                flags = buf.get(),
                senderShortId = buf.getInt(),
                targetShortId = buf.getInt(),
                payloadLength = buf.getInt()
            )
        }
    }
}
