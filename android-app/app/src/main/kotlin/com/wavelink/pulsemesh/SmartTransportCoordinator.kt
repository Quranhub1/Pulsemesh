package com.wavelink.pulsemesh

/**
 * Decision layer over already-established, authenticated transport links.
 * The session owner performs reconnect + the existing signed identity handshake before moving
 * sensitive traffic. This class never treats discovery as authentication.
 */
data class TransportPlan(
    val intent: TransferIntent,
    val selected: TransportHealth?,
    val fallbacks: List<TransportHealth>,
    val reason: String,
    val generation: Long
)

class SmartTransportCoordinator(private val minimumSwitchAdvantage: Double = 25.0) {
    init { require(minimumSwitchAdvantage >= 0.0) }

    private var activeTransport: MeshTransport? = null
    private val failedUntilRecovered = linkedSetOf<MeshTransport>()
    private var generation = 0L

    @Synchronized
    fun markActive(transport: MeshTransport) {
        check(transport !in failedUntilRecovered) { "A failed transport must be marked recovered before activation" }
        if (activeTransport != transport) {
            activeTransport = transport
            generation++
        }
    }

    @Synchronized
    fun markDisconnected(transport: MeshTransport) {
        if (activeTransport == transport) {
            activeTransport = null
            generation++
        }
    }

    /** Excludes a failed adapter until it explicitly reports recovery. */
    @Synchronized
    fun markFailed(transport: MeshTransport) {
        failedUntilRecovered += transport
        if (activeTransport == transport) activeTransport = null
        generation++
    }

    @Synchronized
    fun markRecovered(transport: MeshTransport) {
        if (failedUntilRecovered.remove(transport)) generation++
    }

    @Synchronized
    fun evaluate(intent: TransferIntent, candidates: List<TransportHealth>): TransportPlan {
        val ranked = AdaptiveTransportPolicy.rank(intent, candidates)
            .filterNot { it.transport in failedUntilRecovered }
        val best = ranked.firstOrNull()
        val active = ranked.firstOrNull { it.transport == activeTransport }
        val chosen = when {
            active == null -> best
            best == null -> active
            best.transport == active.transport -> active
            AdaptiveTransportPolicy.score(intent, best) - AdaptiveTransportPolicy.score(intent, active) >
                minimumSwitchAdvantage -> best
            else -> active
        }
        val fallbacks = ranked.filterNot { it.transport == chosen?.transport }
        val reason = when {
            chosen == null -> "No eligible authenticated transport is currently available"
            active == null -> "Selected highest-ranked available transport"
            chosen.transport == active.transport -> "Kept healthy active transport to avoid route churn"
            else -> "Switched because another transport exceeded the quality threshold"
        }
        return TransportPlan(intent, chosen, fallbacks, reason, generation)
    }
}
