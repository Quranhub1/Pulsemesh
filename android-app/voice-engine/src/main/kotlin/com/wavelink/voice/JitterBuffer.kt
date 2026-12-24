package com.wavelink.voice

/**
 * A received voice frame with its transport sequence and arrival time.
 *
 * [sequence] is the authenticated datagram sequence when a secure session is used, or a
 * receiver-local sequence for plaintext audio. [concealed] marks gap-reconstruction output so
 * callers can distinguish real audio from loss concealment.
 */
data class AudioPacket(
    val sequence: Long,
    val pcm: ByteArray,
    val receivedAtMs: Long,
    val concealed: Boolean = false
)

/**
 * Bounded reorder/jitter buffer for a single voice stream.
 *
 * Packets are played in sequence order after a configurable playout delay. If a packet is
 * missing, the buffer emits concealment output (repeat of the last good frame, or silence if
 * there is none) after [maxGapMs] instead of stalling the player. Late duplicates and packets
 * older than the playhead are dropped; when the buffer is full the newest packet is dropped.
 *
 * This class is JVM-testable and has no Android dependencies.
 */
class JitterBuffer(
    private val capacity: Int = 32,
    private val initialPlayoutDelayMs: Long = 60,
    private val minPlayoutDelayMs: Long = 0,
    private val maxPlayoutDelayMs: Long = 200,
    private val maxGapMs: Long = 200,
    private val frameDurationMs: Long = 20,
    private val silenceFrameBytes: Int = 640
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
        require(initialPlayoutDelayMs in minPlayoutDelayMs..maxPlayoutDelayMs) {
            "Initial playout delay must be within the allowed range"
        }
        require(maxGapMs >= 0)
        require(frameDurationMs > 0)
        require(silenceFrameBytes > 0)
    }

    private val packets = java.util.TreeMap<Long, AudioPacket>()
    private var playhead: Long? = null
    private var gapSinceMs: Long? = null
    private var lastPlayed: AudioPacket? = null
    private var playoutDelayMs = initialPlayoutDelayMs
    private var lateDropped = 0
    private var overflowDropped = 0

    /**
     * Adds a packet. Returns false if it was late, duplicated, or the buffer was full.
     */
    fun enqueue(packet: AudioPacket): Boolean {
        val head = playhead
        if (head != null && packet.sequence < head) {
            lateDropped++
            return false
        }
        if (packets.containsKey(packet.sequence)) {
            lateDropped++
            return false
        }
        if (packets.size >= capacity) {
            overflowDropped++
            return false
        }
        packets[packet.sequence] = packet
        return true
    }

    /**
     * Returns the next packet ready for playback, or null if the buffer is waiting for a
     * playout delay or a missing packet. The returned packet may be concealed.
     */
    fun poll(nowMs: Long): AudioPacket? {
        if (playhead == null) {
            playhead = packets.keys.minOrNull() ?: return null
        }
        val head = playhead!!
        val current = packets[head]
        if (current != null) {
            if (nowMs < current.receivedAtMs + playoutDelayMs) return null
            packets.remove(head)
            playhead = head + 1
            gapSinceMs = null
            lastPlayed = current
            return current
        }

        // The playhead is missing. Start a gap timer and, after the limit, advance with
        // concealment so playback continues instead of stalling.
        val startedAt = gapSinceMs ?: nowMs.also { gapSinceMs = it }
        if (nowMs - startedAt < maxGapMs) return null
        val concealed = AudioPacket(
            sequence = head,
            pcm = conceal(lastPlayed),
            receivedAtMs = nowMs,
            concealed = true
        )
        packets.remove(head)
        playhead = head + 1
        gapSinceMs = null
        lastPlayed = concealed
        return concealed
    }

    /** Clears buffered audio and resets the playhead (for call teardown/restart). */
    fun clear() {
        packets.clear()
        playhead = null
        gapSinceMs = null
        lastPlayed = null
    }

    val bufferedCount: Int get() = packets.size
    val lateDroppedCount: Int get() = lateDropped
    val overflowDroppedCount: Int get() = overflowDropped
    val currentPlayoutDelayMs: Long get() = playoutDelayMs

    private fun conceal(last: AudioPacket?): ByteArray {
        // Repeat the last good frame when possible; otherwise emit one frame of silence.
        val source = last?.takeIf { !it.concealed } ?: last
        if (source != null && source.pcm.isNotEmpty()) return source.pcm.copyOf()
        return ByteArray(silenceFrameBytes)
    }
}
