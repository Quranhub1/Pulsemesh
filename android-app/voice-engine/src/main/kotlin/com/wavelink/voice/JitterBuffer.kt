package com.wavelink.voice

/**
 * A received voice frame with its transport sequence and arrival time.
 * [concealed] identifies locally reconstructed audio rather than a received frame.
 */
data class AudioPacket(
    val sequence: Long,
    val pcm: ByteArray,
    val receivedAtMs: Long,
    val concealed: Boolean = false
)

/** Snapshot of bounded jitter-buffer health counters. */
data class JitterBufferStats(
    val receivedPackets: Long,
    val concealedFrames: Long,
    val lateOrDuplicateDrops: Long,
    val overflowDrops: Long,
    val bufferedPackets: Int,
    val estimatedJitterMs: Double,
    val targetPlayoutDelayMs: Long
)

/**
 * Bounded reorder/jitter buffer with adaptive playout delay and repeat-frame concealment.
 *
 * Arrival variation is estimated from the difference between packet arrival spacing and
 * expected media spacing. The target delay rises quickly when jitter exceeds 1.5 frame
 * durations and falls slowly after sustained stable delivery. Both bounds are configurable.
 *
 * Missing frames are concealed after [maxGapMs] by repeating the last decoded frame (or
 * silence before the first decoded frame), allowing playback to advance instead of stalling.
 * This is basic PLC; it is not equivalent to codec-native Opus PLC/FEC.
 */
class JitterBuffer(
    private val capacity: Int = 32,
    private val initialPlayoutDelayMs: Long = 60,
    private val minPlayoutDelayMs: Long = 20,
    private val maxPlayoutDelayMs: Long = 200,
    private val maxGapMs: Long = 60,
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
    private var lastArrivalSequence: Long? = null
    private var lastArrivalTimeMs: Long? = null
    private var jitterMs = 0.0
    private var stablePackets = 0
    private var receivedPackets = 0L
    private var concealedFrames = 0L
    private var lateDropped = 0L
    private var overflowDropped = 0L

    /** Returns false for late, duplicate, or over-capacity packets. */
    @Synchronized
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
        receivedPackets++
        updateJitterEstimate(packet)
        return true
    }

    /** Returns the next frame ready for playback, or null while waiting. */
    @Synchronized
    fun poll(nowMs: Long): AudioPacket? {
        if (playhead == null) playhead = packets.keys.minOrNull() ?: return null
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

        val startedAt = gapSinceMs ?: nowMs.also { gapSinceMs = it }
        if (nowMs - startedAt < maxGapMs) return null
        val concealed = AudioPacket(
            sequence = head,
            pcm = conceal(lastPlayed),
            receivedAtMs = nowMs,
            concealed = true
        )
        playhead = head + 1
        gapSinceMs = null
        lastPlayed = concealed
        concealedFrames++
        return concealed
    }

    /** Clears stream state and counters for call teardown/restart. */
    @Synchronized
    fun clear() {
        packets.clear()
        playhead = null
        gapSinceMs = null
        lastPlayed = null
        lastArrivalSequence = null
        lastArrivalTimeMs = null
        jitterMs = 0.0
        stablePackets = 0
        receivedPackets = 0L
        concealedFrames = 0L
        lateDropped = 0L
        overflowDropped = 0L
        playoutDelayMs = initialPlayoutDelayMs
    }

    val bufferedCount: Int get() = packets.size
    val lateDroppedCount: Long get() = lateDropped
    val overflowDroppedCount: Long get() = overflowDropped
    val currentPlayoutDelayMs: Long get() = playoutDelayMs
    val estimatedJitterMs: Double get() = jitterMs

    @Synchronized
    fun stats(): JitterBufferStats = JitterBufferStats(
        receivedPackets = receivedPackets,
        concealedFrames = concealedFrames,
        lateOrDuplicateDrops = lateDropped,
        overflowDrops = overflowDropped,
        bufferedPackets = packets.size,
        estimatedJitterMs = jitterMs,
        targetPlayoutDelayMs = playoutDelayMs
    )

    private fun updateJitterEstimate(packet: AudioPacket) {
        val previousSequence = lastArrivalSequence
        val previousTime = lastArrivalTimeMs
        if (previousSequence != null && previousTime != null && packet.sequence > previousSequence) {
            val sequenceDelta = packet.sequence - previousSequence
            val arrivalDelta = packet.receivedAtMs - previousTime
            val variation = kotlin.math.abs(arrivalDelta - sequenceDelta * frameDurationMs).toDouble()
            jitterMs += (variation - jitterMs) / 16.0

            if (jitterMs > frameDurationMs * 1.5) {
                playoutDelayMs = (playoutDelayMs + 5).coerceAtMost(maxPlayoutDelayMs)
                stablePackets = 0
            } else {
                stablePackets++
                // Decrease conservatively to avoid oscillating the playout target.
                if (stablePackets >= 50) {
                    playoutDelayMs = (playoutDelayMs - 5).coerceAtLeast(minPlayoutDelayMs)
                    stablePackets = 0
                }
            }
        }
        if (previousSequence == null || packet.sequence > previousSequence) {
            lastArrivalSequence = packet.sequence
            lastArrivalTimeMs = packet.receivedAtMs
        }
    }

    private fun conceal(last: AudioPacket?): ByteArray {
        val source = last?.takeIf { it.pcm.isNotEmpty() }
        if (source != null) return source.pcm.copyOf()
        return ByteArray(silenceFrameBytes)
    }
}
