package com.wavelink.pulsemesh

/**
 * Stateful route decision layer above AdaptiveTransportPolicy.
 *
 * Call with fresh measurements from actual transport adapters. This class does not
 * create sockets or claim a link is connected; it only recommends an available route.
 * It retains a healthy route until a challenger wins repeatedly, preventing route flapping.
 */
class AdaptiveTransportCoordinator(private val challengerWinsRequired: Int = DEFAULT_CHALLENGER_WINS) {
    init { require(challengerWinsRequired >= 1) }

    data class Decision(val intent: TransferIntent, val selected: MeshTransport?,
        val previous: MeshTransport?, val changed: Boolean, val reason: String)

    private data class RouteState(var active: MeshTransport? = null,
        var challenger: MeshTransport? = null, var challengerWins: Int = 0)
    private val routes = mutableMapOf<TransferIntent, RouteState>()

    @Synchronized
    fun choose(intent: TransferIntent, observations: List<TransportHealth>): Decision {
        val state = routes.getOrPut(intent) { RouteState() }
        val previous = state.active
        val viable = observations.filter { it.available && it.failureRate < MAX_FAILURE_RATE }
        val best = AdaptiveTransportPolicy.select(intent, viable)
        if (best == null) {
            state.active = null; state.challenger = null; state.challengerWins = 0
            return Decision(intent, null, previous, previous != null, "No transport satisfies intent constraints")
        }
        val current = viable.firstOrNull { it.transport == state.active }
        if (current == null) {
            state.active = best.transport; state.challenger = null; state.challengerWins = 0
            return Decision(intent, best.transport, previous, previous != best.transport,
                if (previous == null) "Selected best available route" else "Active route unavailable; failover required")
        }
        if (best.transport == current.transport) {
            state.challenger = null; state.challengerWins = 0
            return Decision(intent, current.transport, previous, false, "Current route remains preferred")
        }
        if (state.challenger == best.transport) state.challengerWins++
        else { state.challenger = best.transport; state.challengerWins = 1 }
        if (state.challengerWins >= challengerWinsRequired) {
            state.active = best.transport; state.challenger = null; state.challengerWins = 0
            return Decision(intent, best.transport, previous, true, "Challenger remained preferred; migration recommended")
        }
        return Decision(intent, current.transport, previous, false,
            "Retaining healthy route while challenger stabilizes (" + state.challengerWins + "/" + challengerWinsRequired + ")")
    }

    @Synchronized fun clear(intent: TransferIntent) { routes.remove(intent) }
    @Synchronized fun clearAll() { routes.clear() }

    companion object { private const val DEFAULT_CHALLENGER_WINS = 3; private const val MAX_FAILURE_RATE = 0.85f }
}
