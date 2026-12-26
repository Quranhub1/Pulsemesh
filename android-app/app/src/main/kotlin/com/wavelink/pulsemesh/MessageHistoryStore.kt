package com.wavelink.pulsemesh

import com.wavelink.protocol.AtRestCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Bounded, encrypted-at-rest message history. The codec is backed by Android Keystore;
 * plaintext is held only in memory while encoding/decoding and is never written to disk.
 */
class MessageHistoryStore(
    private val file: File,
    private val codec: AtRestCodec
) {
    private val lock = Any()

    fun load(): List<ReceivedMessage> = synchronized(lock) {
        if (!file.isFile) return emptyList()
        runCatching {
            val plaintext = codec.decrypt(file.readBytes(), ASSOCIATED_DATA)
            DataInputStream(ByteArrayInputStream(plaintext)).use { input ->
                require(input.readInt() == MAGIC) { "Invalid message history header" }
                val count = input.readInt()
                require(count in 0..MAX_MESSAGES) { "Invalid message history count" }
                val messages = ArrayList<ReceivedMessage>(count)
                repeat(count) {
                    val sender = input.readInt()
                    val timestamp = input.readLong()
                    val length = input.readInt()
                    require(length in 1..MAX_TEXT_BYTES) { "Invalid message history text length" }
                    val bytes = ByteArray(length)
                    input.readFully(bytes)
                    messages += ReceivedMessage(
                        text = String(bytes, StandardCharsets.UTF_8),
                        senderShortId = sender,
                        receivedAtMs = timestamp
                    )
                }
                require(input.available() == 0) { "Trailing bytes in message history" }
                messages
            }
        }.getOrDefault(emptyList())
    }

    fun save(messages: List<ReceivedMessage>) = synchronized(lock) {
        val bounded = messages.take(MAX_MESSAGES)
        val plaintext = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(MAGIC)
                output.writeInt(bounded.size)
                bounded.forEach { message ->
                    val text = message.text.toByteArray(StandardCharsets.UTF_8)
                    require(text.size in 1..MAX_TEXT_BYTES) { "Message exceeds history limit" }
                    output.writeInt(message.senderShortId)
                    output.writeLong(message.receivedAtMs)
                    output.writeInt(text.size)
                    output.write(text)
                }
            }
        }.toByteArray()
        val encrypted = codec.encrypt(plaintext, ASSOCIATED_DATA)
        file.parentFile?.let { require(it.exists() || it.mkdirs()) }
        val temporary = File(file.parentFile, file.name + ".tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(encrypted)
                stream.fd.sync()
            }
            if (!temporary.renameTo(file)) {
                FileOutputStream(file).use { stream ->
                    stream.write(encrypted)
                    stream.fd.sync()
                }
                temporary.delete()
            }
        } catch (error: Exception) {
            temporary.delete()
            throw error
        }
    }

    companion object {
        private const val MAGIC = 0x504D4849 // "PMHI"
        private const val MAX_MESSAGES = 500
        private const val MAX_TEXT_BYTES = 8 * 1024
        private val ASSOCIATED_DATA =
            "pulsemesh-message-history-v1".toByteArray(StandardCharsets.UTF_8)
    }
}
