package com.wavelink.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JitterBufferTest {
    private val t0 = 1_000L

    private fun packet(sequence: Long, receivedAtMs: Long, size: Int = 4): AudioPacket =
        AudioPacket(sequence, ByteArray(size) { it.toByte() }, receivedAtMs)

    @Test
    fun playsInOrderDespiteReordering() {
        val buffer = JitterBuffer(
            capacity = 8,
            initialPlayoutDelayMs = 10,
            maxGapMs = 100,
            frameDurationMs = 20,
            silenceFrameBytes = 4
        )
        assertTrue(buffer.enqueue(packet(2, t0 + 5)))
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(1, t0 + 2)))

        assertNull("Should wait for the playout delay", buffer.poll(t0 + 5))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertEquals(1, buffer.poll(t0 + 20)!!.sequence)
        assertEquals(2, buffer.poll(t0 + 20)!!.sequence)
        assertNull(buffer.poll(t0 + 20))
    }

    @Test
    fun concealsGapAfterTimeoutAndResumes() {
        val buffer = JitterBuffer(
            capacity = 8,
            initialPlayoutDelayMs = 10,
            maxGapMs = 100,
            frameDurationMs = 20,
            silenceFrameBytes = 4
        )
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(2, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)

        assertNull("Should wait for the gap timeout", buffer.poll(t0 + 150))
        val concealed = buffer.poll(t0 + 251)!!
        assertTrue("Expected concealment, got ${concealed.sequence}", concealed.concealed)
        assertEquals(1, concealed.sequence)
        assertEquals(2, buffer.poll(t0 + 251)!!.sequence)
    }

    @Test
    fun repeatsLastFrameForConcealmentWhenAvailable() {
        val buffer = JitterBuffer(
            capacity = 8,
            initialPlayoutDelayMs = 10,
            maxGapMs = 50,
            frameDurationMs = 20,
            silenceFrameBytes = 4
        )
        val first = ByteArray(4) { 7 }
        assertTrue(buffer.enqueue(AudioPacket(0, first, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)

        assertNull(buffer.poll(t0 + 60))
        val concealed = buffer.poll(t0 + 50 + 60)!!
        assertTrue(concealed.concealed)
        assertArrayEquals(first, concealed.pcm)
    }

    @Test
    fun dropsLateAndDuplicatePackets() {
        val buffer = JitterBuffer(
            capacity = 8,
            initialPlayoutDelayMs = 10,
            maxGapMs = 100,
            silenceFrameBytes = 4
        )
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertEquals(0, buffer.poll(t0 + 10)!!.sequence)
        assertFalse("Duplicate should be dropped", buffer.enqueue(packet(0, t0 + 1)))
        assertFalse("Late packet should be dropped", buffer.enqueue(packet(0, t0 + 2)))
        assertTrue(buffer.enqueue(packet(1, t0 + 3)))
        assertEquals(1, buffer.poll(t0 + 20)!!.sequence)
        assertEquals(2, buffer.lateDroppedCount)
    }

    @Test
    fun dropsNewestWhenFull() {
        val buffer = JitterBuffer(
            capacity = 2,
            initialPlayoutDelayMs = 10,
            maxGapMs = 100,
            silenceFrameBytes = 4
        )
        assertTrue(buffer.enqueue(packet(0, t0)))
        assertTrue(buffer.enqueue(packet(1, t0)))
        assertFalse("Newest packet should be dropped when full", buffer.enqueue(packet(2, t0)))
        assertEquals(2, buffer.bufferedCount)
        assertEquals(1, buffer.overflowDroppedCount)
    }

    @Test
    fun clearResetsBuffer() {
        val buffer = JitterBuffer(silenceFrameBytes = 4)
        assertTrue(buffer.enqueue(packet(0, t0)))
        buffer.clear()
        assertEquals(0, buffer.bufferedCount)
        assertNull(buffer.poll(t0))
    }
}
