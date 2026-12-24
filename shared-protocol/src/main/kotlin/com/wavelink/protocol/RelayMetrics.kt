package com.wavelink.protocol

import java.util.concurrent.atomic.AtomicLong

data class RelayMetricsSnapshot(
    val received: Long = 0,
    val stored: Long = 0,
    val forwarded: Long = 0,
    val duplicates: Long = 0,
    val rejected: Long = 0
)

/** In-process counters for a relay node; safe for concurrent use. */
class RelayMetrics {
    private val received = AtomicLong()
    private val stored = AtomicLong()
    private val forwarded = AtomicLong()
    private val duplicates = AtomicLong()
    private val rejected = AtomicLong()

    fun recordReceived() {
        received.incrementAndGet()
    }

    fun recordStored() {
        stored.incrementAndGet()
    }

    fun recordForwarded() {
        forwarded.incrementAndGet()
    }

    fun recordDuplicate() {
        duplicates.incrementAndGet()
    }

    fun recordRejected() {
        rejected.incrementAndGet()
    }

    fun snapshot(): RelayMetricsSnapshot = RelayMetricsSnapshot(
        received = received.get(),
        stored = stored.get(),
        forwarded = forwarded.get(),
        duplicates = duplicates.get(),
        rejected = rejected.get()
    )
}