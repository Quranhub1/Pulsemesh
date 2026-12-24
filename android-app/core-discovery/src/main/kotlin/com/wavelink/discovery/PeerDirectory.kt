package com.wavelink.discovery

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PeerTransport {
    BLE,
    LAN,
    WIFI_DIRECT
}

data class PeerEndpoint(
    val transport: PeerTransport,
    val host: String,
    val port: Int? = null
) {
    init {
        require(host.isNotBlank()) { "Endpoint host must not be blank" }
        require(port == null || port in 1..65535) { "Endpoint port must be between 1 and 65535" }
    }
}

data class PeerSnapshot(
    val peerShortId: Int,
    val displayName: String?,
    val rssi: Int?,
    val capabilities: Int,
    val batteryPercent: Int?,
    val lastSeenEpochMs: Long,
    val endpoints: Map<PeerTransport, PeerEndpoint>
)

/**
 * In-memory peer directory that merges discovery and transport observations by stable short ID.
 *
 * BLE discovery, LAN service discovery, and Wi-Fi Direct group negotiation can update the same
 * record without overwriting endpoints learned through another transport. The exposed StateFlow
 * is immutable to consumers. Call [pruneStale] from the application lifecycle on a periodic
 * schedule; this class intentionally does not own a timer or Android lifecycle component.
 */
class PeerDirectory(
    private val staleAfterMs: Long = DEFAULT_STALE_AFTER_MS
) {
    private val lock = Any()
    private val records = linkedMapOf<Int, PeerSnapshot>()
    private val mutablePeers = MutableStateFlow<List<PeerSnapshot>>(emptyList())

    val peers: StateFlow<List<PeerSnapshot>> = mutablePeers.asStateFlow()

    init {
        require(staleAfterMs > 0L) { "Peer stale timeout must be positive" }
    }

    fun observeBle(peer: DiscoveredPeer) = synchronized(lock) {
        val current = records[peer.peerShortId]
        val endpoints = current?.endpoints.orEmpty() +
            (PeerTransport.BLE to PeerEndpoint(PeerTransport.BLE, peer.deviceAddress))
        records[peer.peerShortId] = PeerSnapshot(
            peerShortId = peer.peerShortId,
            displayName = current?.displayName,
            rssi = peer.rssi,
            capabilities = peer.capabilities,
            batteryPercent = peer.batteryPercent,
            lastSeenEpochMs = maxOf(current?.lastSeenEpochMs ?: 0L, peer.lastSeenEpochMs),
            endpoints = endpoints
        )
        publish()
    }

    fun observeEndpoint(
        peerShortId: Int,
        endpoint: PeerEndpoint,
        nowMs: Long = System.currentTimeMillis(),
        displayName: String? = null
    ) = synchronized(lock) {
        val current = records[peerShortId]
        records[peerShortId] = PeerSnapshot(
            peerShortId = peerShortId,
            displayName = displayName ?: current?.displayName,
            rssi = current?.rssi,
            capabilities = current?.capabilities ?: 0,
            batteryPercent = current?.batteryPercent,
            lastSeenEpochMs = maxOf(current?.lastSeenEpochMs ?: 0L, nowMs),
            endpoints = current?.endpoints.orEmpty() + (endpoint.transport to endpoint)
        )
        publish()
    }

    fun removeEndpoint(peerShortId: Int, transport: PeerTransport) = synchronized(lock) {
        val current = records[peerShortId] ?: return@synchronized
        val remaining = current.endpoints - transport
        if (remaining.isEmpty()) records.remove(peerShortId)
        else records[peerShortId] = current.copy(endpoints = remaining)
        publish()
    }

    fun get(peerShortId: Int): PeerSnapshot? = synchronized(lock) { records[peerShortId] }

    /** Removes peers that have not been observed within the configured freshness window. */
    fun pruneStale(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val cutoff = nowMs - staleAfterMs
        val before = records.size
        records.entries.removeAll { it.value.lastSeenEpochMs < cutoff }
        val removed = before - records.size
        if (removed > 0) publish()
        removed
    }

    fun clear() = synchronized(lock) {
        records.clear()
        publish()
    }

    private fun publish() {
        mutablePeers.value = records.values.sortedByDescending { it.lastSeenEpochMs }
    }

    companion object {
        const val DEFAULT_STALE_AFTER_MS = 45_000L
    }
}
