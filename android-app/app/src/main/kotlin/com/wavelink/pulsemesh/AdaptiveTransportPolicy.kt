package com.wavelink.pulsemesh

/** Transport candidates are scored from measured quality, not merely advertised signal. */
enum class MeshTransport { NEARBY, WIFI_DIRECT, LOCAL_WIFI, BLE, LORA_MESHTASTIC, WIFI_HALOW, BLE_CODED_PHY, APRS_PACKET_RADIO, WIFI_AWARE, WIFI_60_GHZ, USB4_DIRECT, OPTICAL_QR, DTN_RELAY, UWB_RANGING, ULTRASONIC_PAIRING }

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

/**
 * Conservative transport selector. BLE is reserved for small control/message payloads;
 * bulk transfers prefer high-throughput links. A candidate with repeated failures is penalized.
 */
object AdaptiveTransportPolicy {
    fun select(intent: TransferIntent, candidates: List<TransportHealth>): TransportHealth? =
        candidates.asSequence()
            .filter { it.available && it.failureRate < 0.85f }
            .filter { TransportCapabilityCatalog.supports(it.transport, intent) }
            .filter { candidate -> intent != TransferIntent.FILE || candidate.throughputKbps > 0 }
            .filter { candidate -> intent != TransferIntent.VOICE || candidate.latencyMs in 1..1_000 }
            .maxByOrNull { score(intent, it) }

    private fun score(intent: TransferIntent, health: TransportHealth): Double {
        val latencyWeight = if (intent == TransferIntent.VOICE) 3.0 else 1.0
        val throughputWeight = if (intent == TransferIntent.FILE) 2.0 else 0.15
        val latencyScore = 1_000.0 / (health.latencyMs.coerceAtLeast(1))
        val throughputScore = kotlin.math.ln1p(health.throughputKbps.toDouble())
        val failurePenalty = health.failureRate * 1_500.0
        val batteryPenalty = health.batteryCost * 120.0
        val lowPowerRadioBonus = if (health.transport in setOf(MeshTransport.BLE, MeshTransport.BLE_CODED_PHY, MeshTransport.LORA_MESHTASTIC, MeshTransport.APRS_PACKET_RADIO) &&
            intent in setOf(TransferIntent.CONTROL, TransferIntent.MESSAGE)) 15.0 else 0.0
        return latencyScore * latencyWeight + throughputScore * throughputWeight -
            failurePenalty - batteryPenalty + lowPowerRadioBonus
    }
}
