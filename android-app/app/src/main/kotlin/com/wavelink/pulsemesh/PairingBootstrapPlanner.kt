package com.wavelink.pulsemesh

/**
 * Converts an explicit local pairing gesture (for example ShakeToPair) into candidate
 * bootstrap channels. It does not authenticate or trust a peer; the signed identity
 * handshake and remote user consent remain mandatory after bootstrap.
 */
enum class PairingBootstrapRole { CONTROL_CHANNEL, OPTICAL_INVITATION, ACOUSTIC_INVITATION, PROXIMITY_EVIDENCE }

data class PairingBootstrapCandidate(
    val transport: MeshTransport,
    val role: PairingBootstrapRole,
    val measuredLatencyMs: Int
)

class PairingBootstrapPlanner {
    fun plan(
        shakeIntentConfirmed: Boolean,
        observations: List<TransportHealth>
    ): List<PairingBootstrapCandidate> {
        if (!shakeIntentConfirmed) return emptyList()
        val available = observations.filter { it.available && it.failureRate < MAX_FAILURE_RATE }
        val candidates = available.mapNotNull { health ->
            val role = when (health.transport) {
                MeshTransport.UWB_RANGING -> PairingBootstrapRole.PROXIMITY_EVIDENCE
                MeshTransport.OPTICAL_QR -> PairingBootstrapRole.OPTICAL_INVITATION
                MeshTransport.ULTRASONIC_PAIRING -> PairingBootstrapRole.ACOUSTIC_INVITATION
                else -> if (TransportCapabilityCatalog.supports(health.transport, TransferIntent.CONTROL)) {
                    PairingBootstrapRole.CONTROL_CHANNEL
                } else null
            } ?: return@mapNotNull null
            PairingBootstrapCandidate(health.transport, role, health.latencyMs)
        }
        return candidates.sortedWith(
            compareBy<PairingBootstrapCandidate> { if (it.role == PairingBootstrapRole.PROXIMITY_EVIDENCE) 1 else 0 }
                .thenBy { it.measuredLatencyMs }
        )
    }

    companion object { private const val MAX_FAILURE_RATE = 0.85f }
}
