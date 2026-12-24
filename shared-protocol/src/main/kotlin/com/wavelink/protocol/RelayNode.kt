package com.wavelink.protocol

import java.util.concurrent.CopyOnWriteArrayList

/**
 * A relay node that accepts signed envelopes over TCP, verifies/deduplicates/stores them in
 * [cache], and forwards copies to its configured peers.
 *
 * The node is transport-level plumbing only: it does not decrypt payloads (they are
 * end-to-end encrypted) and does not provide application routing. Use [send] to inject an
 * envelope into the mesh (for tests or a trusted client bridge).
 */
class RelayNode(
    private val cache: RelayCache,
    private val peers: List<RelayPeerEndpoint>,
    private val localEndpoint: RelayPeerEndpoint? = null,
    private val maxHops: Int = MeshProtocol.MAX_LIVE_VOICE_HOPS,
    private val bindPort: Int = MeshProtocol.DEFAULT_RELAY_TCP_PORT,
    private val bindAddress: String? = null
) : AutoCloseable {

    private val transport = TcpRelayTransport(peers, bindPort, bindAddress)
    val metrics = RelayMetrics()
    private val forwarder = RelayForwarder(cache, transport, localEndpoint, maxHops, metrics = metrics)
    private val envelopeListeners = CopyOnWriteArrayList<(RelayEnvelope, RelayPeerEndpoint) -> Unit>()

    init {
        transport.setEnvelopeHandler { envelope, source ->
            // Validate and persist before notifying application listeners. Besides preventing
            // unverified frames from reaching consumers, this guarantees that a delivered
            // message is already available in the relay cache.
            val receipt = forwarder.receive(envelope, source)
            if (receipt == RelayReceipt.StoredAndForwarded) {
                envelopeListeners.forEach { listener ->
                    runCatching { listener(envelope, source) }
                }
            }
        }
    }

    @Synchronized
    fun start() {
        transport.start()
    }

    /** The actual bound TCP port, useful when constructed with port 0. */
    val actualPort: Int get() = transport.actualPort

    /** Injects an envelope as if it arrived from [source]; returns the forwarding receipt. */
    fun send(
        envelope: RelayEnvelope,
        source: RelayPeerEndpoint? = null,
        nowMs: Long = System.currentTimeMillis()
    ): RelayReceipt = forwarder.receive(envelope, source, nowMs)

    /** Returns the stored, decoded envelope for [messageId], or null when absent/corrupt. */
    fun cachedEnvelope(messageId: String): RelayEnvelope? =
        cache.get(messageId)?.let { runCatching { RelayEnvelope.decode(it) }.getOrNull() }

    /** Number of cached envelopes addressed to [targetShortId] (including broadcasts). */
    fun cachedCountForTarget(targetShortId: Int): Int = cache.getForTarget(targetShortId).size

    /** Returns decoded cached envelopes addressed to [targetShortId] (including broadcasts). */
    fun cachedEnvelopesForTarget(targetShortId: Int): List<RelayEnvelope> =
        cache.getForTarget(targetShortId).mapNotNull { encoded ->
            runCatching { RelayEnvelope.decode(encoded) }.getOrNull()
        }

    /** Registers a listener for every envelope received by this node, before forwarding. */
    fun addEnvelopeListener(listener: (RelayEnvelope, RelayPeerEndpoint) -> Unit) {
        envelopeListeners.add(listener)
    }

    override fun close() {
        transport.close()
    }
}