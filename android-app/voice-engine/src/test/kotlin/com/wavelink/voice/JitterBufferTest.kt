package com.wavelink.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {
    private val t0 = 1_000L
    private fun packet(sequence: Long, receivedAtMs: Long, size: Int = 4) =
        AudioPacket(sequence, ByteArray(size) { sequence.toByte() }, receivedAtMs)

    @Test fun playsInOrderDespiteReordering() {
        val buffer = JitterBuffer(capacity = 8, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 100, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(2, t0 + 5)))
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(1, t0 + 2)))
        assertNull(buffer.poll(t0 + 5))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertEquals(1, buffer.poll(t0 + 20)!!.sequence)
        val finalPacket = buffer.poll(t0 + 20)!!
        assertEquals(2, finalPacket.sequence)
        assertEquals(2, finalPacket.payload.last().toInt())
        assertNull(buffer.poll(t0 + 20))
    }

    @Test
    fun startupWindowAllowsEarlierReorderedPacketsBeforePlayheadLocks() {
        val buffer = JitterBuffer(capacity = 8, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 100, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(2, t0)))
        assertNull(buffer.poll(t0 + 5))
        assertTrue(buffer.enqueue(packet(0, t0 + 2)))
        assertTrue(buffer.enqueue(packet(1, t0 + 3)))
        assertEquals(0, buffer.poll(t0 + 12)!!.sequence)
        assertEquals(1, buffer.poll(t0 + 20)!!.sequence)
        assertEquals(2, buffer.poll(t0 + 20)!!.sequence)
    }

    @Test fun concealsGapAfterTimeoutAndResumes() {
        val buffer = JitterBuffer(capacity = 8, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 100, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(2, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertNull(buffer.poll(t0 + 150))
        val concealed = buffer.poll(t0 + 251)!!
        assertTrue(concealed.concealed)
        assertEquals(1, concealed.sequence)
        assertEquals(2, buffer.poll(t0 + 251)!!.sequence)
        assertEquals(1L, buffer.stats().concealedFrames)
    }

    @Test fun marksMissingFrameForCodecSpecificConcealment() {
        val buffer = JitterBuffer(capacity = 8, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 50, silenceFrameBytes = 4)
        val first = ByteArray(4) { 7 }
        assertTrue(buffer.enqueue(AudioPacket(0, first, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertNull(buffer.poll(t0 + 60))
        val concealed = buffer.poll(t0 + 110)!!
        assertTrue(concealed.concealed)
        assertTrue(concealed.payload.isEmpty())
    }

    @Test fun dropsLateAndDuplicatePackets() {
        val buffer = JitterBuffer(capacity = 8, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 100, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertFalse(buffer.enqueue(packet(0, t0 + 1)))
        assertFalse(buffer.enqueue(packet(0, t0 + 2)))
        assertTrue(buffer.enqueue(packet(1, t0 + 3)))
        assertEquals(1, buffer.poll(t0 + 20)!!.sequence)
        assertEquals(2L, buffer.lateDroppedCount)
    }

    @Test fun dropsNewestWhenFull() {
        val buffer = JitterBuffer(capacity = 2, initialPlayoutDelayMs = 10,
            minPlayoutDelayMs = 0, maxGapMs = 100, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(1, t0)))
        assertFalse(buffer.enqueue(packet(2, t0)))
        assertEquals(2, buffer.bufferedCount)
        assertEquals(1L, buffer.overflowDroppedCount)
    }

    @Test fun adaptsDelayUpOnSustainedArrivalVariationAndRespectsMaximum() {
        val buffer = JitterBuffer(capacity = 64, initialPlayoutDelayMs = 40,
            minPlayoutDelayMs = 20, maxPlayoutDelayMs = 70, frameDurationMs = 20,
            maxGapMs = 40, silenceFrameBytes = 4)
        for (sequence in 0L..30L) {
            // A 100 ms packet spacing instead of the expected 20 ms produces high variation.
            assertTrue(buffer.enqueue(packet(sequence, t0 + sequence * 100)))
        }
        assertTrue(buffer.estimatedJitterMs > 30.0)
        assertEquals(70L, buffer.currentPlayoutDelayMs)
    }

    @Test fun clearResetsCountersAndAdaptiveState() {
        val buffer = JitterBuffer(capacity = 4, initialPlayoutDelayMs = 40,
            minPlayoutDelayMs = 20, maxPlayoutDelayMs = 80, silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(1, t0 + 100)))
        buffer.clear()
        assertEquals(0L, buffer.stats().receivedPackets)
        assertEquals(0.0, buffer.estimatedJitterMs, 0.0)
        assertEquals(40L, buffer.currentPlayoutDelayMs)
        assertNull(buffer.poll(t0 + 100))
    }
}
