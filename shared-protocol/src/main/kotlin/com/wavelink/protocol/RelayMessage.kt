package com.wavelink.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * An application message carried inside a [RelayEnvelope].
 *
 * The envelope provides routing, sender authentication, TTL, and hop limits. This message
 * carries the conversational payload. [RelayMessenger] encrypts the encoded message with a
 * [MessageProtector] before placing it in the envelope, so relays observe only opaque bytes.
 */
data class RelayMessage(
    val id: UUID,
    val senderShortId: Int,
    val recipientShortId: Int,
    val createdAtMs: Long,
    val text: String
) {
    init {
        require(senderShortId != 0) { "Sender short ID must be non-zero" }
        require(recipientShortId >= 0) { "Recipient short ID must be non-negative" }
        require(createdAtMs > 0L) { "createdAtMs must be positive" }
        val encoded = text.toByteArray(StandardCharsets.UTF_8)
        require(encoded.isNotEmpty() && encoded.size <= MAX_TEXT_BYTES) {
            "Message text must be 1..$MAX_TEXT_BYTES UTF-8 bytes"
        }
    }

    companion object {
        const val MAX_TEXT_BYTES = 8 * 1024

        fun create(
            senderShortId: Int,
            recipientShortId: Int,
            text: String,
            nowMs: Long = System.currentTimeMillis()
        ): RelayMessage = RelayMessage(
            id = UUID.randomUUID(),
            senderShortId = senderShortId,
            recipientShortId = recipientShortId,
            createdAtMs = nowMs,
            text = text
        )
    }
}

object RelayMessageCodec {
    private const val MAGIC = 0x504D5347 // "PMSG"
    private const val VERSION = 1

    fun encode(message: RelayMessage): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { stream ->
            stream.writeInt(MAGIC)
            stream.writeByte(VERSION)
            stream.writeLong(message.id.mostSignificantBits)
            stream.writeLong(message.id.leastSignificantBits)
            stream.writeInt(message.senderShortId)
            stream.writeInt(message.recipientShortId)
            stream.writeLong(message.createdAtMs)
            val encoded = message.text.toByteArray(StandardCharsets.UTF_8)
            stream.writeInt(encoded.size)
            stream.write(encoded)
        }
        return out.toByteArray()
    }

    fun decode(payload: ByteArray): RelayMessage {
        require(payload.isNotEmpty()) { "Message payload is empty" }
        try {
            DataInputStream(ByteArrayInputStream(payload)).use { input ->
                val magic = input.readInt()
                require(magic == MAGIC) { "Invalid relay message magic" }
                val version = input.readUnsignedByte()
                require(version == VERSION) { "Unsupported relay message version: $version" }
                val message = RelayMessage(
                    id = UUID(input.readLong(), input.readLong()),
                    senderShortId = input.readInt(),
                    recipientShortId = input.readInt(),
                    createdAtMs = input.readLong(),
                    text = input.readText(RelayMessage.MAX_TEXT_BYTES)
                )
                require(input.available() == 0) { "Trailing bytes in relay message" }
                return message
            }
        } catch (_: java.io.EOFException) {
            throw IllegalArgumentException("Truncated relay message")
        }
    }

    private fun DataInputStream.readText(maxBytes: Int): String {
        val length = readInt()
        require(length in 1..maxBytes) { "Invalid message text length: $length" }
        val bytes = ByteArray(length)
        readFully(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}