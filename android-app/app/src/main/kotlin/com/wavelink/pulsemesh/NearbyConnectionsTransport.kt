package com.wavelink.pulsemesh

import android.content.Context
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional high-level peer transport. Nearby Connections coordinates Bluetooth/BLE/Wi-Fi
 * transports internally; native BLE and Wi-Fi Direct remain available as independent fallbacks.
 *
 * Nearby endpoint IDs are temporary routing handles, not device identities. The stable
 * Pulsemesh identity is the SHA-256 fingerprint of the device's Keystore public key, verified
 * by the authenticated Pulsemesh handshake. Bind a connected endpoint to that fingerprint
 * after verification; never persist or compare endpointId as a device identity.
 *
 * Discovery is not authentication. Applications must verify the remote identity fingerprint
 * through the existing Pulsemesh handshake before trusting a peer or accepting sensitive data.
 */
class NearbyConnectionsTransport(
    context: Context,
    private val onEndpointFound: (endpointId: String, name: String) -> Unit,
    private val onEndpointLost: (endpointId: String) -> Unit,
    private val onConnectionRequest: (endpointId: String, name: String, authenticationToken: String) -> Unit,
    private val onConnectionState: (endpointId: String, connected: Boolean, statusCode: Int?) -> Unit,
    private val onPayload: (endpointId: String, payload: Payload) -> Unit,
    private val onTransferUpdate: (endpointId: String, update: PayloadTransferUpdate) -> Unit,
    private val onError: (String) -> Unit = {}
) : AutoCloseable {
    private val client = Nearby.getConnectionsClient(context.applicationContext)
    private val serviceId = context.applicationContext.packageName
    private val strategy = Strategy.P2P_CLUSTER
    private val connectionStartedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val connectionLatencyMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val transferStartedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val connectedEndpoints = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var closed = false

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (!closed) onPayload(endpointId, payload)
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            if (!closed) {
                when (update.status) {
                    PayloadTransferUpdate.Status.IN_PROGRESS -> transferStartedAt.putIfAbsent(endpointId, System.nanoTime())
                    PayloadTransferUpdate.Status.SUCCESS -> {
                        val started = transferStartedAt.remove(endpointId) ?: System.nanoTime()
                        val elapsedMs = ((System.nanoTime() - started).coerceAtLeast(1L) / 1_000_000L).coerceAtLeast(1L)
                        AdaptiveTransportRuntime.recordSuccess(MeshTransport.NEARBY, connectionLatencyMs[endpointId] ?: 500L, update.totalBytes.coerceAtLeast(1L), elapsedMs)
                    }
                    PayloadTransferUpdate.Status.FAILURE -> {
                        transferStartedAt.remove(endpointId)
                        AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                    }
                }
                onTransferUpdate(endpointId, update)
            }
        }
    }

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            if (!closed) {
                connectionStartedAt[endpointId] = System.nanoTime()
                onConnectionRequest(endpointId, info.endpointName, info.authenticationToken)
            }
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            if (!closed) {
                val status = resolution.status
                val started = connectionStartedAt.remove(endpointId)
                if (status.isSuccess) {
                    val setupLatencyMs = started?.let {
                        ((System.nanoTime() - it).coerceAtLeast(0L) / 1_000_000L)
                    }
                    if (setupLatencyMs != null) connectionLatencyMs[endpointId] = setupLatencyMs
                    connectedEndpoints.add(endpointId)
                    AdaptiveTransportRuntime.setAvailability(
                        MeshTransport.NEARBY,
                        available = true,
                        latencyMs = setupLatencyMs?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
                    )
                } else {
                    connectedEndpoints.remove(endpointId)
                    AdaptiveTransportRuntime.setAvailability(MeshTransport.NEARBY, connectedEndpoints.isNotEmpty())
                    AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                }
                onConnectionState(endpointId, status.isSuccess, status.statusCode)
            }
        }

        override fun onDisconnected(endpointId: String) {
            if (!closed) {
                connectionLatencyMs.remove(endpointId)
                transferStartedAt.remove(endpointId)
                connectedEndpoints.remove(endpointId)
                AdaptiveTransportRuntime.setAvailability(MeshTransport.NEARBY, connectedEndpoints.isNotEmpty())
                onConnectionState(endpointId, false, null)
            }
        }
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: com.google.android.gms.nearby.connection.DiscoveredEndpointInfo) {
            if (!closed) onEndpointFound(endpointId, info.endpointName)
        }

        override fun onEndpointLost(endpointId: String) {
            if (!closed) onEndpointLost(endpointId)
        }
    }

    fun startAdvertising(deviceName: String) {
        checkOpen()
        client.startAdvertising(
            deviceName.take(32),
            serviceId,
            lifecycleCallback,
            AdvertisingOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener { error ->
            if (!closed) {
                AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                onError("Nearby advertising failed: ${error.message}")
            }
        }
    }

    fun startDiscovery() {
        checkOpen()
        client.startDiscovery(
            serviceId,
            discoveryCallback,
            DiscoveryOptions.Builder().setStrategy(strategy).build()
        ).addOnFailureListener { error ->
            if (!closed) {
                AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                onError("Nearby discovery failed: ${error.message}")
            }
        }
    }

    fun requestConnection(deviceName: String, endpointId: String) {
        checkOpen()
        connectionStartedAt[endpointId] = System.nanoTime()
        client.requestConnection(deviceName.take(32), endpointId, lifecycleCallback)
            .addOnFailureListener { error ->
                if (!closed) {
                    connectionStartedAt.remove(endpointId)
                    AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                    onError("Nearby connection request failed: ${error.message}")
                }
            }
    }

    /** Call only after showing the user the authentication token and obtaining consent. */
    fun acceptConnection(endpointId: String) {
        checkOpen()
        client.acceptConnection(endpointId, payloadCallback)
            .addOnFailureListener { error ->
                if (!closed) {
                    AdaptiveTransportRuntime.recordFailure(MeshTransport.NEARBY)
                    onError("Nearby connection acceptance failed: ${error.message}")
                }
            }
    }

    fun rejectConnection(endpointId: String) {
        if (!closed) client.rejectConnection(endpointId)
    }

    fun sendBytes(endpointId: String, bytes: ByteArray) {
        checkOpen()
        require(bytes.isNotEmpty() && bytes.size <= MAX_BYTES_PAYLOAD) { "Byte payload must be between 1 byte and 1 MB; use sendFile for larger content" }
        client.sendPayload(endpointId, Payload.fromBytes(bytes))
            .addOnFailureListener { error -> if (!closed) onError("Nearby byte transfer failed: ${error.message}") }
    }

    fun sendFile(endpointId: String, file: File) {
        checkOpen()
        require(file.isFile && file.canRead()) { "File is missing or unreadable" }
        client.sendPayload(endpointId, Payload.fromFile(file))
            .addOnFailureListener { error -> if (!closed) onError("Nearby file transfer failed: ${error.message}") }
    }

    fun stopDiscovery() {
        if (!closed) client.stopDiscovery()
    }

    fun stopAdvertising() {
        if (!closed) client.stopAdvertising()
    }

    fun disconnect(endpointId: String) {
        if (!closed) client.disconnectFromEndpoint(endpointId)
    }

    fun disconnectAll() {
        if (!closed) {
            client.stopAllEndpoints()
            connectionStartedAt.clear()
            connectionLatencyMs.clear()
            transferStartedAt.clear()
            connectedEndpoints.clear()
            AdaptiveTransportRuntime.setAvailability(MeshTransport.NEARBY, false)
        }
    }

    private fun checkOpen() = check(!closed) { "Nearby transport is closed" }

    companion object { private const val MAX_BYTES_PAYLOAD = 1_047_552 }

    override fun close() {
        if (closed) return
        closed = true
        client.stopDiscovery()
        client.stopAdvertising()
        client.stopAllEndpoints()
        connectionStartedAt.clear()
        connectionLatencyMs.clear()
        transferStartedAt.clear()
        connectedEndpoints.clear()
        AdaptiveTransportRuntime.setAvailability(MeshTransport.NEARBY, false)
    }
}
