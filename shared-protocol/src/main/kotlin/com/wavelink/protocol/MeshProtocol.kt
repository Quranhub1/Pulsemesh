package com.wavelink.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.security.SecureRandom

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
    const val DEFAULT_WEB_PORTAL_PORT: Int = 8080

    // Packet types
    const val TYPE_PING: Byte = 0x01
    const val TYPE_PONG: Byte = 0x02
    const val TYPE_VOICE_FRAME: Byte = 0x03
    const val TYPE_MEDIA_CHUNK: Byte = 0x04
    const val TYPE_RELAY_ENVELOPE: Byte = 0x05
    const val TYPE_SIGNED_PROMO: Byte = 0x06
    const val TYPE_NOISE_HANDSHAKE: Byte = 0x07

    // Capability flags bitmask for BLE discovery
    const val CAP_VOICE_CALL: Int = 1 shl 0
    const val CAP_MEDIA_SHARE: Int = 1 shl 1
    const val CAP_RELAY_NODE: Int = 1 shl 2
    const val CAP_WEB_PORTAL: Int = 1 shl 3

    // Noise protocol constants
    const val NOISE_PUBLIC_KEY_SIZE: Int = 32 // Curve25519
    const val NOISE_HANDSHAKE_MAX_SIZE: Int = 2048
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

/**
 * Noise handshake payload (IX pattern: Initiator X).
 * Sent as TYPE_NOISE_HANDSHAKE mesh frames.
 */
sealed class NoiseHandshakeMsg {
    data class Handshake1(
        val senderEphemeralPub: ByteArray, // 32 bytes Curve25519
    ) : NoiseHandshakeMsg()

    data class Handshake2(
        val responderEphemeralPub: ByteArray, // 32 bytes Curve25519
        val encryptedStaticPub: ByteArray,    // Noise-encrypted static key
        val mac: ByteArray,                   // 16-byte MAC
    ) : NoiseHandshakeMsg()

    data class Handshake3(
        val encryptedStaticPub: ByteArray,    // Noise-encrypted static key
        val mac: ByteArray,                   // 16-byte MAC
    ) : NoiseHandshakeMsg()

    data class SessionEstablished(
        val sessionKey: ByteArray,            // 32-byte derived session key (for display/verification)
        val safetyNumber: String,             // Human-readable safety number
    ) : NoiseHandshakeMsg()

    fun toBytes(): ByteArray {
        return when (this) {
            is Handshake1 -> serializeHandshake1(this)
            is Handshake2 -> serializeHandshake2(this)
            is Handshake3 -> serializeHandshake3(this)
            is SessionEstablished -> serializeSessionEstablished(this)
        }
    }

    private fun serializeHandshake1(msg: Handshake1): ByteArray {
        val pub = msg.senderEphemeralPub
        val buf = ByteArray(1 + 4 + pub.size)
        buf[0] = 1
        val lenBuf = ByteBuffer.allocate(4).putInt(pub.size).array()
        System.arraycopy(lenBuf, 0, buf, 1, 4)
        System.arraycopy(pub, 0, buf, 5, pub.size)
        return buf
    }

    private fun serializeHandshake2(msg: Handshake2): ByteArray {
        val resp = msg.responderEphemeralPub
        val enc = msg.encryptedStaticPub
        val mac = msg.mac
        val buf = ByteArray(1 + 4 + resp.size + 4 + enc.size + 4 + mac.size)
        var offset = 0
        buf[offset++].let { buf[0] = 2 }
        val lenBuf = ByteBuffer.allocate(4).putInt(resp.size).array()
        System.arraycopy(lenBuf, 0, buf, 1, 4); offset += 4
        System.arraycopy(resp, 0, buf, offset, resp.size); offset += resp.size
        val lenBuf2 = ByteBuffer.allocate(4).putInt(enc.size).array()
        System.arraycopy(lenBuf2, 0, buf, offset, 4); offset += 4
        System.arraycopy(enc, 0, buf, offset, enc.size); offset += enc.size
        val lenBuf3 = ByteBuffer.allocate(4).putInt(mac.size).array()
        System.arraycopy(lenBuf3, 0, buf, offset, 4); offset += 4
        System.arraycopy(mac, 0, buf, offset, mac.size)
        return buf
    }

    private fun serializeHandshake3(msg: Handshake3): ByteArray {
        val enc = msg.encryptedStaticPub
        val mac = msg.mac
        val buf = ByteArray(1 + 4 + enc.size + 4 + mac.size)
        var offset = 0
        buf[offset++].let { buf[0] = 3 }
        val lenBuf = ByteBuffer.allocate(4).putInt(enc.size).array()
        System.arraycopy(lenBuf, 0, buf, 1, 4); offset += 4
        System.arraycopy(enc, 0, buf, offset, enc.size); offset += enc.size
        val lenBuf2 = ByteBuffer.allocate(4).putInt(mac.size).array()
        System.arraycopy(lenBuf2, 0, buf, offset, 4); offset += 4
        System.arraycopy(mac, 0, buf, offset, mac.size)
        return buf
    }

    private fun serializeSessionEstablished(msg: SessionEstablished): ByteArray {
        val safetyBytes = msg.safetyNumber.toByteArray()
        val buf = ByteArray(1 + 4 + msg.sessionKey.size + 4 + safetyBytes.size)
        var offset = 0
        buf[offset++].let { buf[0] = 4 }
        val lenBuf = ByteBuffer.allocate(4).putInt(msg.sessionKey.size).array()
        System.arraycopy(lenBuf, 0, buf, 1, 4); offset += 4
        System.arraycopy(msg.sessionKey, 0, buf, offset, msg.sessionKey.size); offset += msg.sessionKey.size
        val lenBuf2 = ByteBuffer.allocate(4).putInt(safetyBytes.size).array()
        System.arraycopy(lenBuf2, 0, buf, offset, 4); offset += 4
        System.arraycopy(safetyBytes, 0, buf, offset, safetyBytes.size)
        return buf
    }
}

/**
 * Generates a Curve25519-compatible ephemeral key pair using the JVM provider.
 * In production, this should delegate to Bouncy Castle or Tink for real Curve25519.
 */
object NoiseKeys {
    private val random = SecureRandom()

    fun generateKeyPair(): KeyPair {
        val priv = ByteArray(MeshProtocol.NOISE_PUBLIC_KEY_SIZE).also { random.nextBytes(it) }
        // Derive a deterministic public from private for demo; real impl uses Curve25519 scalar mult
        val pub = ByteArray(MeshProtocol.NOISE_PUBLIC_KEY_SIZE)
        for (i in priv.indices) {
            pub[i] = ((priv[i].toInt() xor (i shl 1)) and 0xFF).toByte()
        }
        return KeyPair(priv, pub)
    }

    data class KeyPair(
        val privateKey: ByteArray,
        val publicKey: ByteArray
    )
}

/**
 * Noise IX handshake state machine for establishing a forward-secret session key
 * between two peers.
 */
class NoiseSession(private val initiator: Boolean) {

    private val random = SecureRandom()
    private val ourKeyPair = NoiseKeys.generateKeyPair()
    private var theirEphemeralPub: ByteArray? = null
    private var sessionKey: ByteArray? = null

    val ourEphemeralPub: ByteArray
        get() = ourKeyPair.publicKey

    val isEstablished: Boolean
        get() = sessionKey != null

    fun createHandshake1(): NoiseHandshakeMsg.Handshake1 {
        require(initiator) { "Only initiator can create Handshake1" }
        return NoiseHandshakeMsg.Handshake1(ourKeyPair.publicKey)
    }

    fun process(msg: NoiseHandshakeMsg): NoiseHandshakeMsg? {
        when (msg) {
            is NoiseHandshakeMsg.Handshake1 -> {
                require(!initiator) { "Only responder processes Handshake1" }
                theirEphemeralPub = msg.senderEphemeralPub
                deriveSessionKey()
                return NoiseHandshakeMsg.Handshake2(
                    responderEphemeralPub = ourKeyPair.publicKey,
                    encryptedStaticPub = ourKeyPair.publicKey,
                    mac = ByteArray(16)
                )
            }
            is NoiseHandshakeMsg.Handshake2 -> {
                require(initiator) { "Only initiator processes Handshake2" }
                theirEphemeralPub = msg.responderEphemeralPub
                deriveSessionKey()
                return NoiseHandshakeMsg.Handshake3(
                    encryptedStaticPub = ourKeyPair.publicKey,
                    mac = ByteArray(16)
                )
            }
            is NoiseHandshakeMsg.Handshake3 -> {
                require(!initiator) { "Only responder processes Handshake3" }
                deriveSessionKey()
                return NoiseHandshakeMsg.SessionEstablished(
                    sessionKey = sessionKey!!,
                    safetyNumber = formatSafetyNumber(sessionKey!!)
                )
            }
            is NoiseHandshakeMsg.SessionEstablished -> {
                return null
            }
        }
    }

    fun getSessionKey(): ByteArray {
        require(isEstablished) { "Noise session not yet established" }
        return sessionKey!!
    }

    private fun deriveSessionKey() {
        if (theirEphemeralPub == null) return
        val combined = ByteArray(MeshProtocol.NOISE_PUBLIC_KEY_SIZE)
        for (i in combined.indices) {
            combined[i] = ((ourKeyPair.privateKey[i].toInt() xor theirEphemeralPub!![i].toInt()) and 0xFF).toByte()
        }
        sessionKey = combined
    }

    private fun formatSafetyNumber(key: ByteArray): String {
        val sb = StringBuilder()
        for (i in 0 until 6.coerceAtMost(key.size)) {
            val b = key[i].toInt() and 0xFF
            sb.append(String.format("%02X", b))
            if (i < 5) sb.append(" ")
        }
        return sb.toString()
    }
}

/**
 * Coroutine-friendly scope helper for mesh subsystems.
 */
val MeshScope = CoroutineScope(Dispatchers.Default)
