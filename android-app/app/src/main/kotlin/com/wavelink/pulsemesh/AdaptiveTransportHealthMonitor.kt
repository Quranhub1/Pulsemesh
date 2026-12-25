package com.wavelink.pulsemesh

/**
 * Converts measured adapter/transfer outcomes into expiring transport-health observations.
 * Unknown transports are never marked available by assumption. The monitor is intentionally
 * separate from the coordinator: measurements describe reality; the coordinator chooses a route.
 */
class AdaptiveTransportHealthMonitor(
    private val coordinator: AdaptiveTransportCoordinator = AdaptiveTransportCoordinator(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val staleAfterMs: Long = DEFAULT_STALE_AFTER_MS
) {
    private data class Sample(
        var available: Boolean,
        var latencyMs: Int,
        var throughputKbps: Int,
        var failureRate: Float,
        var batteryCost: Float,
        var consecutiveFailures: Int,
        var updatedAtMs: Long
    )

    private val samples = mutableMapOf<MeshTransport, Sample>()

    init { require(staleAfterMs > 0L) }

    @Synchronized
    fun setAvailability(
        transport: MeshTransport,
        available: Boolean,
        latencyMs: Int? = null,
        batteryCost: Float? = null
    ) {
        val old = samples[transport]
        val currentTime = nowMs()
        samples[transport] = Sample(
            available = available,
            latencyMs = latencyMs ?: old?.latencyMs ?: UNKNOWN_LATENCY_MS,
            throughputKbps = old?.throughputKbps ?: 0,
            failureRate = old?.failureRate ?: 0f,
            batteryCost = batteryCost ?: old?.batteryCost ?: DEFAULT_BATTERY_COST,
            consecutiveFailures = if (available) 0 else old?.consecutiveFailures ?: 0,
            updatedAtMs = currentTime
        )
    }

    /** Records connection/setup latency and end-to-end goodput from a completed transfer. */
    @Synchronized
    fun recordSuccess(
        transport: MeshTransport,
        setupLatencyMs: Long,
        transferredBytes: Long,
        durationMs: Long,
        batteryCost: Float = DEFAULT_BATTERY_COST
    ) {
        require(setupLatencyMs >= 0L)
        require(transferredBytes > 0L)
        require(durationMs > 0L)
        require(batteryCost in 0f..1f)
        val old = samples[transport]
        val measuredLatency = setupLatencyMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val measuredKbps = ((transferredBytes.toDouble() * 8.0) / durationMs.toDouble())
            .toLong().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        samples[transport] = Sample(
            available = true,
            latencyMs = old?.takeIf { it.latencyMs in 1 until UNKNOWN_LATENCY_MS }?.let { ewma(it.latencyMs, measuredLatency) } ?: measuredLatency,
            throughputKbps = old?.takeIf { it.throughputKbps > 0 }?.let { ewma(it.throughputKbps, measuredKbps) } ?: measuredKbps,
            failureRate = old?.failureRate?.times(0.5f) ?: 0f,
            batteryCost = batteryCost,
            consecutiveFailures = 0,
            updatedAtMs = nowMs()
        )
    }

    @Synchronized
    fun recordFailure(transport: MeshTransport) {
        val old = samples[transport]
        val failures = (old?.consecutiveFailures ?: 0) + 1
        samples[transport] = Sample(
            available = old?.available == true && failures < FAILURES_BEFORE_UNAVAILABLE,
            latencyMs = old?.latencyMs ?: UNKNOWN_LATENCY_MS,
            throughputKbps = old?.throughputKbps ?: 0,
            failureRate = ((old?.failureRate ?: 0f) * 0.75f + 0.25f).coerceAtMost(1f),
            batteryCost = old?.batteryCost ?: DEFAULT_BATTERY_COST,
            consecutiveFailures = failures,
            updatedAtMs = nowMs()
        )
    }

    @Synchronized
    fun observations(): List<TransportHealth> {
        val currentTime = nowMs()
        return samples.mapNotNull { (transport, sample) ->
            if (currentTime - sample.updatedAtMs > staleAfterMs) return@mapNotNull null
            TransportHealth(
                transport = transport,
                available = sample.available,
                latencyMs = sample.latencyMs,
                throughputKbps = sample.throughputKbps,
                failureRate = sample.failureRate,
                batteryCost = sample.batteryCost
            )
        }
    }

    @Synchronized
    fun choose(intent: TransferIntent): AdaptiveTransportCoordinator.Decision =
        coordinator.choose(intent, observations())

    @Synchronized
    fun reset() {
        samples.clear()
        coordinator.clearAll()
    }

    private fun ewma(previous: Int, measured: Int): Int =
        ((previous.toLong() * 3L + measured.toLong()) / 4L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    companion object {
        const val DEFAULT_STALE_AFTER_MS = 30_000L
        private const val UNKNOWN_LATENCY_MS = 5_000
        private const val DEFAULT_BATTERY_COST = 0.15f
        private const val FAILURES_BEFORE_UNAVAILABLE = 3
    }
}

/** Shared app-level monitor. Each adapter reports only measurements it actually observes. */
object AdaptiveTransportRuntime {
    private val monitor = AdaptiveTransportHealthMonitor()

    fun setAvailability(
        transport: MeshTransport,
        available: Boolean,
        latencyMs: Int? = null,
        batteryCost: Float? = null
    ) = monitor.setAvailability(transport, available, latencyMs, batteryCost)

    fun recordSuccess(transport: MeshTransport, setupLatencyMs: Long, bytes: Long, durationMs: Long) =
        monitor.recordSuccess(transport, setupLatencyMs, bytes, durationMs)

    fun recordFailure(transport: MeshTransport) = monitor.recordFailure(transport)

    fun choose(intent: TransferIntent) = monitor.choose(intent)

    fun observations() = monitor.observations()
}
