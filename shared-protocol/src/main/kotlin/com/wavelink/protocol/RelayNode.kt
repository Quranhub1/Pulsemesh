package com.wavelink.protocol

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
    private val forwarder = RelayForwarder(cache, transport, localEndpoint, maxHops)

    init {
        transport.setEnvelopeHandler { envelope, source ->
            forwarder.receive(envelope, source)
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

    override fun close() {
        transport.close()
    }
}