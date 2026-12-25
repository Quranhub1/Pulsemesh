package com.wavelink.pulsemesh

/** Transport candidates are scored from measured quality, not merely advertised signal. */
enum class MeshTransport { NEARBY, WIFI_DIRECT, LOCAL_WIFI, BLE }

data class TransportHealth(
    val transport: MeshTransport,
    val available: Boolean,
    val latencyMs: Int,
    val throughputKbps: Int,
    val failureRate: Float,
    val batteryCost: Float
) {
    init {
        require(latencyMs >= 0)
        require(throughputKbps >= 0)
        require(failureRate in 0f..1f)
        require(batteryCost in 0f..1f)
    }
}

enum class TransferIntent { CONTROL, MESSAGE, FILE, VOICE }

/** Ranks measured, established links. Discovery alone never makes a link eligible. */
object AdaptiveTransportPolicy {
    fun select(intent: TransferIntent, candidates: List<TransportHealth>): TransportHealth? =
        rank(intent, candidates).firstOrNull()

    fun rank(intent: TransferIntent, candidates: List<TransportHealth>): List<TransportHealth> =
        candidates.asSequence()
            .filter { it.available && it.failureRate < 0.85f }
            .filter { candidate ->
                when (intent) {
                    TransferIntent.FILE -> candidate.transport != MeshTransport.BLE && candidate.throughputKbps > 0
                    TransferIntent.VOICE -> candidate.transport != MeshTransport.BLE && candidate.latencyMs in 1..1_000
                    TransferIntent.MESSAGE, TransferIntent.CONTROL -> true
                }
            }
            .sortedByDescending { score(intent, it) }
            .toList()

    internal fun score(intent: TransferIntent, health: TransportHealth): Double {
        val latencyWeight = if (intent == TransferIntent.VOICE) 3.0 else 1.0
        val throughputWeight = if (intent == TransferIntent.FILE) 2.0 else 0.15
        val latencyScore = 1_000.0 / health.latencyMs.coerceAtLeast(1)
        val throughputScore = kotlin.math.ln1p(health.throughputKbps.toDouble())
        val failurePenalty = health.failureRate * 1_500.0
        val batteryPenalty = health.batteryCost * 120.0
        val bleBonus = if (health.transport == MeshTransport.BLE &&
            intent in setOf(TransferIntent.CONTROL, TransferIntent.MESSAGE)) 15.0 else 0.0
        return latencyScore * latencyWeight + throughputScore * throughputWeight -
            failurePenalty - batteryPenalty + bleBonus
    }
}
