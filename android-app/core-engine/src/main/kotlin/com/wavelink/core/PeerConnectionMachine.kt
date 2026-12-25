package com.wavelink.core

/**
 * Platform-independent connection lifecycle for a single peer.
 *
 * A transport connection is deliberately not considered trusted until the
 * authentication handshake succeeds. UI and transport adapters should map
 * platform callbacks to [PeerConnectionEvent] values.
 */
enum class PeerConnectionState {
    DISCOVERED,
    CONNECTING,
    CONNECTED,
    AUTHENTICATING,
    TRUSTED,
    DISCONNECTING,
    DISCONNECTED,
    FAILED
}

data class PeerConnectionSnapshot(
    val peerId: String,
    val displayName: String,
    val state: PeerConnectionState,
    val revision: Long = 0,
    val failureReason: String? = null
) {
    val isTransportConnected: Boolean
        get() = state in setOf(
            PeerConnectionState.CONNECTED,
            PeerConnectionState.AUTHENTICATING,
            PeerConnectionState.TRUSTED,
            PeerConnectionState.DISCONNECTING
        )

    val isAuthenticated: Boolean
        get() = state == PeerConnectionState.TRUSTED
}

sealed interface PeerConnectionEvent {
    data object BeginConnection : PeerConnectionEvent
    data object TransportConnected : PeerConnectionEvent
    data object BeginAuthentication : PeerConnectionEvent
    data object AuthenticationSucceeded : PeerConnectionEvent
    data class AuthenticationFailed(val reason: String) : PeerConnectionEvent
    data object BeginDisconnect : PeerConnectionEvent
    data class ConnectionLost(val reason: String? = null) : PeerConnectionEvent
    data class Failed(val reason: String) : PeerConnectionEvent
    data object DiscoveredAgain : PeerConnectionEvent
}

data class PeerTransitionResult(
    val accepted: Boolean,
    val snapshot: PeerConnectionSnapshot,
    val reason: String? = null
)

/**
 * Thread-safe, deterministic state machine. State is maintained per peer so
 * connecting to one device cannot overwrite another device's lifecycle.
 */
class PeerConnectionMachine {
    private val peers = LinkedHashMap<String, PeerConnectionSnapshot>()

    @Synchronized
    fun discover(peerId: String, displayName: String): PeerConnectionSnapshot {
        require(peerId.isNotBlank()) { "peerId must not be blank" }
        val current = peers[peerId]
        val updated = if (current == null) {
            PeerConnectionSnapshot(
                peerId = peerId,
                displayName = displayName.ifBlank { peerId },
                state = PeerConnectionState.DISCOVERED
            )
        } else {
            current.copy(displayName = displayName.ifBlank { current.displayName })
        }
        peers[peerId] = updated
        return updated
    }

    @Synchronized
    fun apply(peerId: String, event: PeerConnectionEvent): PeerTransitionResult {
        val current = peers[peerId] ?: return PeerTransitionResult(
            accepted = false,
            snapshot = PeerConnectionSnapshot(
                peerId = peerId,
                displayName = peerId,
                state = PeerConnectionState.FAILED,
                failureReason = "Peer has not been discovered"
            ),
            reason = "Peer has not been discovered"
        )

        val nextState = transition(current.state, event)
        if (nextState == null) {
            return PeerTransitionResult(
                accepted = false,
                snapshot = current,
                reason = "Event $event is invalid while peer is ${current.state}"
            )
        }

        val failure = when (event) {
            is PeerConnectionEvent.AuthenticationFailed -> event.reason
            is PeerConnectionEvent.ConnectionLost -> event.reason
            is PeerConnectionEvent.Failed -> event.reason
            else -> null
        }
        val updated = current.copy(
            state = nextState,
            revision = current.revision + 1,
            failureReason = failure
        )
        peers[peerId] = updated
        return PeerTransitionResult(accepted = true, snapshot = updated)
    }

    @Synchronized
    fun get(peerId: String): PeerConnectionSnapshot? = peers[peerId]

    @Synchronized
    fun all(): List<PeerConnectionSnapshot> = peers.values.toList()

    @Synchronized
    fun remove(peerId: String): Boolean = peers.remove(peerId) != null

    private fun transition(
        state: PeerConnectionState,
        event: PeerConnectionEvent
    ): PeerConnectionState? = when (event) {
        PeerConnectionEvent.BeginConnection -> when (state) {
            PeerConnectionState.DISCOVERED,
            PeerConnectionState.DISCONNECTED,
            PeerConnectionState.FAILED -> PeerConnectionState.CONNECTING
            else -> null
        }
        PeerConnectionEvent.TransportConnected ->
            if (state == PeerConnectionState.CONNECTING) PeerConnectionState.CONNECTED else null
        PeerConnectionEvent.BeginAuthentication ->
            if (state == PeerConnectionState.CONNECTED) PeerConnectionState.AUTHENTICATING else null
        PeerConnectionEvent.AuthenticationSucceeded ->
            if (state == PeerConnectionState.AUTHENTICATING) PeerConnectionState.TRUSTED else null
        is PeerConnectionEvent.AuthenticationFailed ->
            if (state == PeerConnectionState.AUTHENTICATING) PeerConnectionState.FAILED else null
        PeerConnectionEvent.BeginDisconnect -> when (state) {
            PeerConnectionState.CONNECTED,
            PeerConnectionState.AUTHENTICATING,
            PeerConnectionState.TRUSTED -> PeerConnectionState.DISCONNECTING
            else -> null
        }
        is PeerConnectionEvent.ConnectionLost -> when (state) {
            PeerConnectionState.CONNECTING,
            PeerConnectionState.CONNECTED,
            PeerConnectionState.AUTHENTICATING,
            PeerConnectionState.TRUSTED,
            PeerConnectionState.DISCONNECTING -> PeerConnectionState.DISCONNECTED
            else -> null
        }
        is PeerConnectionEvent.Failed -> when (state) {
            PeerConnectionState.CONNECTING,
            PeerConnectionState.CONNECTED,
            PeerConnectionState.AUTHENTICATING,
            PeerConnectionState.TRUSTED,
            PeerConnectionState.DISCONNECTING -> PeerConnectionState.FAILED
            else -> null
        }
        PeerConnectionEvent.DiscoveredAgain -> when (state) {
            PeerConnectionState.DISCONNECTED,
            PeerConnectionState.FAILED -> PeerConnectionState.DISCOVERED
            else -> null
        }
    }
}
