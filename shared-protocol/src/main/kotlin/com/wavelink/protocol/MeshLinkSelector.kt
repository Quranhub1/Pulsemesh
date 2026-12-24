package com.wavelink.protocol

/**
 * Transport capabilities reported by the platform adapters.
 *
 * BLE is deliberately restricted to discovery/control and small messages; bulk media and
 * real-time voice must use an IP transport.
 */
enum class MeshLinkType { BLE, WIFI_DIRECT, LAN }

enum class MeshTrafficClass { DISCOVERY, MESSAGE, VOICE, FILE_TRANSFER }

data class MeshLinkCandidate(
    val peerId: String,
    val type: MeshLinkType,
    val connected: Boolean,
    val authenticated: Boolean,
    val rssiDbm: Int? = null,
    val estimatedBandwidthKbps: Int = 0,
    val latencyMs: Int = Int.MAX_VALUE,
    val batteryPercent: Int = 100,
    val consecutiveFailures: Int = 0,
    val metered: Boolean = false
) {
    init {
        require(peerId.isNotBlank())
        require(rssiDbm == null || rssiDbm in -127..0)
        require(estimatedBandwidthKbps >= 0)
        require(latencyMs >= 0)
        require(batteryPercent in 0..100)
        require(consecutiveFailures >= 0)
    }
}

data class MeshRouteDecision(
    val selected: MeshLinkCandidate?,
    val rankedCandidates: List<MeshLinkCandidate>,
    val reason: String
)

/**
 * Deterministic policy for choosing an already-established link.
 *
 * This class does not create Android connections. BLE/Wi-Fi Direct/LAN adapters own link
 * lifecycle and authentication; this policy only chooses among their current observations.
 * Authenticated links are required for all application traffic. Discovery is the sole
 * unauthenticated exception and must never carry private payloads.
 */
object MeshLinkSelector {
    fun select(
        candidates: List<MeshLinkCandidate>,
        traffic: MeshTrafficClass,
        payloadBytes: Int = 0,
        minimumBatteryPercent: Int = 5,
        currentPeerId: String? = null,
        switchMargin: Int = 12
    ): MeshRouteDecision {
        require(payloadBytes >= 0)
        require(minimumBatteryPercent in 0..100)
        require(switchMargin >= 0)

        val eligible = candidates
            .filter { it.connected && it.batteryPercent >= minimumBatteryPercent }
            .filter { candidate ->
                if (traffic == MeshTrafficClass.DISCOVERY) true else candidate.authenticated
            }
            .filter { candidate -> supports(candidate.type, traffic, payloadBytes) }
            .sortedWith(
                compareByDescending<MeshLinkCandidate> { score(it, traffic, payloadBytes) }
                    .thenBy { it.peerId }
            )

        if (eligible.isEmpty()) {
            return MeshRouteDecision(null, emptyList(), "No connected, eligible link for $traffic")
        }

        val best = eligible.first()
        val current = eligible.firstOrNull { it.peerId == currentPeerId && it.type == best.type }
            ?: eligible.firstOrNull { it.peerId == currentPeerId }

        // Avoid flapping between comparable links. Switch only when the new link is
        // materially better; a failed/ineligible current link is never retained.
        val selected = if (current != null &&
            score(best, traffic, payloadBytes) - score(current, traffic, payloadBytes) < switchMargin
        ) current else best

        return MeshRouteDecision(
            selected = selected,
            rankedCandidates = eligible,
            reason = if (selected == current && current != null && selected != best) {
                "Retained current link to avoid route flapping"
            } else {
                "Selected highest-scoring eligible link"
            }
        )
    }

    private fun supports(type: MeshLinkType, traffic: MeshTrafficClass, payloadBytes: Int): Boolean =
        when (traffic) {
            MeshTrafficClass.DISCOVERY -> true
            MeshTrafficClass.MESSAGE -> type != MeshLinkType.BLE || payloadBytes <= MAX_BLE_MESSAGE_BYTES
            MeshTrafficClass.VOICE -> type != MeshLinkType.BLE
            MeshTrafficClass.FILE_TRANSFER -> type == MeshLinkType.WIFI_DIRECT || type == MeshLinkType.LAN
        }

    private fun score(
        link: MeshLinkCandidate,
        traffic: MeshTrafficClass,
        payloadBytes: Int
    ): Int {
        val base = when (link.type) {
            MeshLinkType.BLE -> 15
            MeshLinkType.WIFI_DIRECT -> 75
            MeshLinkType.LAN -> 65
        }
        val bandwidth = (link.estimatedBandwidthKbps / 1_000).coerceIn(0, 25)
        val latency = (25 - link.latencyMs / 20).coerceIn(0, 25)
        val signal = link.rssiDbm?.let { ((it + 100) / 2).coerceIn(0, 20) } ?: 0
        val batteryPenalty = if (link.batteryPercent < LOW_BATTERY_THRESHOLD) 15 else 0
        val failurePenalty = (link.consecutiveFailures * 8).coerceAtMost(40)
        val meteredPenalty = if (link.metered) 10 else 0
        val trafficBonus = when (traffic) {
            MeshTrafficClass.DISCOVERY -> if (link.type == MeshLinkType.BLE) 20 else 0
            MeshTrafficClass.MESSAGE -> if (link.type == MeshLinkType.BLE && payloadBytes <= MAX_BLE_MESSAGE_BYTES) 8 else 0
            MeshTrafficClass.VOICE -> if (link.type == MeshLinkType.WIFI_DIRECT) 10 else 0
            MeshTrafficClass.FILE_TRANSFER -> if (link.type == MeshLinkType.WIFI_DIRECT) 10 else 0
        }
        return base + bandwidth + latency + signal + trafficBonus -
            batteryPenalty - failurePenalty - meteredPenalty
    }

    private const val MAX_BLE_MESSAGE_BYTES = 512
    private const val LOW_BATTERY_THRESHOLD = 20
}
