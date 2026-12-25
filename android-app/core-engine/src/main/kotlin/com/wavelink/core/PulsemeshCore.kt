package com.wavelink.core

/**
 * Platform adapters keep Android APIs outside the core:
 * - [PeerTransport] owns Wi-Fi Direct / LAN socket establishment.
 * - [PeerAuthenticator] owns the cryptographic handshake and trust decision.
 */
interface PeerTransport {
    suspend fun connect(peerId: String)
    suspend fun disconnect(peerId: String)
}

interface PeerAuthenticator {
    suspend fun authenticate(peerId: String)
}

sealed interface CoreConnectionResult {
    data class Connected(val peer: PeerConnectionSnapshot) : CoreConnectionResult
    data class Rejected(val peer: PeerConnectionSnapshot, val reason: String) : CoreConnectionResult
}

/**
 * Coordinates transport and authentication in a strict order. A transport
 * connection is never exposed as a trusted session until authentication passes.
 */
class PulsemeshCore(
    private val transport: PeerTransport,
    private val authenticator: PeerAuthenticator,
    val peers: PeerConnectionMachine = PeerConnectionMachine()
) {
    fun onPeerDiscovered(peerId: String, displayName: String): PeerConnectionSnapshot =
        peers.discover(peerId, displayName)

    suspend fun connectAndAuthenticate(peerId: String): CoreConnectionResult {
        val starting = peers.apply(peerId, PeerConnectionEvent.BeginConnection)
        if (!starting.accepted) {
            return CoreConnectionResult.Rejected(
                starting.snapshot,
                starting.reason ?: "Connection could not be started"
            )
        }

        return try {
            transport.connect(peerId)
            val connected = peers.apply(peerId, PeerConnectionEvent.TransportConnected)
            if (!connected.accepted) {
                transport.disconnect(peerId)
                return CoreConnectionResult.Rejected(
                    connected.snapshot,
                    connected.reason ?: "Transport connection state was rejected"
                )
            }

            val authenticating = peers.apply(peerId, PeerConnectionEvent.BeginAuthentication)
            if (!authenticating.accepted) {
                transport.disconnect(peerId)
                return CoreConnectionResult.Rejected(
                    authenticating.snapshot,
                    authenticating.reason ?: "Authentication could not be started"
                )
            }

            authenticator.authenticate(peerId)
            val trusted = peers.apply(peerId, PeerConnectionEvent.AuthenticationSucceeded)
            if (trusted.accepted) {
                CoreConnectionResult.Connected(trusted.snapshot)
            } else {
                transport.disconnect(peerId)
                CoreConnectionResult.Rejected(
                    trusted.snapshot,
                    trusted.reason ?: "Authenticated state transition was rejected"
                )
            }
        } catch (error: Exception) {
            val reason = error.message ?: error.javaClass.simpleName
            peers.apply(peerId, PeerConnectionEvent.Failed(reason))
            runCatching { transport.disconnect(peerId) }
            CoreConnectionResult.Rejected(
                peers.get(peerId) ?: starting.snapshot,
                reason
            )
        }
    }

    suspend fun disconnect(peerId: String): Boolean {
        val current = peers.get(peerId) ?: return false
        if (!current.isTransportConnected) return false

        val transition = peers.apply(peerId, PeerConnectionEvent.BeginDisconnect)
        if (!transition.accepted) return false

        return try {
            transport.disconnect(peerId)
            peers.apply(peerId, PeerConnectionEvent.ConnectionLost())
            true
        } catch (error: Exception) {
            peers.apply(
                peerId,
                PeerConnectionEvent.Failed(error.message ?: error.javaClass.simpleName)
            )
            false
        }
    }
}
