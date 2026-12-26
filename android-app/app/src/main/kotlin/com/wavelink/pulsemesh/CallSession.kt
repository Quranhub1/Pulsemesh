package com.wavelink.pulsemesh

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.TrustedPeerRegistry
import com.wavelink.voice.CallManager
import com.wavelink.voice.CallState
import com.wavelink.voice.IncomingCall
import com.wavelink.voice.JitterBufferStats
import com.wavelink.voice.UdpVoiceCallHandle
import com.wavelink.voice.UdpVoiceEngine
import com.wavelink.voice.LogarithmicCodec
import com.wavelink.voice.PcmCodec
import com.wavelink.voice.OpusAudioCodec
import com.wavelink.voice.VoiceCallHandle
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Process-wide owner of the voice call manager and the UI state shown by [MainActivity].
 *
 * The manager is created once and survives activity recreation. The [CallService] only supplies
 * a foreground (microphone) notification while a call is ringing/connected or an invite is
 * waiting; it does not duplicate media or signaling.
 */
object CallSession {
    data class UiState(
        val status: String = "Voice idle",
        val incoming: IncomingCall? = null,
        val active: Boolean = false,
        val callQuality: String = "",
        val speakerphone: Boolean = false,
        val callVolumePercent: Int = 50
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var manager: CallManager? = null
    private var appContext: Context? = null
    private var incomingRingtone: OutgoingCallRingtone? = null
    private var callHistoryStore: CallHistoryStore? = null
    private val _callHistory = MutableStateFlow<List<CallHistoryEntry>>(emptyList())
    val callHistory: StateFlow<List<CallHistoryEntry>> = _callHistory
    @Volatile private var activeAudioSession: CallAudioSession? = null
    private var peerDiscovery: CallPeerDiscovery? = null
    private var peerExpiryExecutor: ScheduledExecutorService? = null
    private var peerExpiryTask: ScheduledFuture<*>? = null
    private val _discoveredPeers = MutableStateFlow<List<DiscoveredCallPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredCallPeer>> = _discoveredPeers

    @Synchronized
    fun ensure(context: Context): CallManager? {
        val existing = manager
        if (existing != null) return existing
        val app = context.applicationContext
        callHistoryStore = callHistoryStore ?: CallHistoryStore(app)
        _callHistory.value = callHistoryStore?.all().orEmpty()
        return runCatching {
            if (incomingRingtone == null) incomingRingtone = OutgoingCallRingtone(app)
            val identity = AndroidPeerIdentityStore().getOrCreate()
            val created = CallManager(
                localShortId = computeLocalPeerShortId(app),
                signalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
                identityPrivateKey = identity.private,
                identityPublicKey = identity.public,
                trustedFingerprintForClient = { null },
                createVoiceCall = { host, shortId, session, udpPort, codecId, sampleRateHz, onError ->
                    // Release ringback focus before the live communication session requests focus.
                    incomingRingtone?.stop()
                    val codec = when (codecId) {
                        0 -> PcmCodec()
                        1 -> LogarithmicCodec()
                        2 -> OpusAudioCodec(sampleRateHz)
                        else -> throw IllegalArgumentException("Unsupported negotiated voice codec: $codecId")
                    }
                    val engine = UdpVoiceEngine(computeLocalPeerShortId(app), sampleRateHz)
                    val audioSession = CallAudioSession(app, onError)
                    try {
                        audioSession.start()
                        activeAudioSession = audioSession
                        _state.update { it.copy(
                            speakerphone = audioSession.isSpeakerphoneEnabled(),
                            callVolumePercent = audioSession.callVolumePercent()
                        ) }
                        var lastObservedVoicePackets = 0L
                        engine.startSecureCall(
                            host,
                            shortId,
                            session,
                            udpPort,
                            onError = { error ->
                                audioSession.close()
                                if (activeAudioSession === audioSession) activeAudioSession = null
                                if (error is java.io.IOException) {
                                    AdaptiveTransportRuntime.recordFailure(MeshTransport.WIFI_DIRECT)
                                }
                                onError(error)
                            },
                            codec = codec,
                            onMetrics = { metrics ->
                                // Refresh route availability only when the receive counter advances;
                                // a quiet player thread alone must not keep a dead network path healthy.
                                if (metrics.receivedPackets > lastObservedVoicePackets) {
                                    lastObservedVoicePackets = metrics.receivedPackets
                                    AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, true)
                                }
                                _state.update { current ->
                                    if (current.active) current.copy(callQuality = formatCallQuality(metrics))
                                    else current
                                }
                            },
                            localUdpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT
                        )
                        audioSession.bind(engine)
                    } catch (error: Exception) {
                        runCatching { engine.stopCall() }
                        audioSession.close()
                        if (activeAudioSession === audioSession) activeAudioSession = null
                        onError(error)
                        null
                    }
                },
                onState = { newState ->
                    when (newState) {
                        CallState.Idle -> {
                            incomingRingtone?.stop()
                            activeAudioSession = null
                        }
                        is CallState.Ended -> {
                            incomingRingtone?.stop()
                            activeAudioSession = null
                            callHistoryStore?.finish(newState.callId?.toString(), newState.reason)
                            _callHistory.value = callHistoryStore?.all().orEmpty()
                        }
                        is CallState.Connected -> {
                            incomingRingtone?.stop()
                            callHistoryStore?.answered(newState.callId.toString())
                            _callHistory.value = callHistoryStore?.all().orEmpty()
                        }
                        is CallState.Ringing -> {
                            callHistoryStore?.begin(newState.callId.toString(), newState.peerHost, "Outgoing")
                            _callHistory.value = callHistoryStore?.all().orEmpty()
                        }
                    }
                    _state.update { current ->
                        when (newState) {
                            CallState.Idle -> UiState("Voice idle", null, false)
                            is CallState.Ringing -> UiState("Calling ${newState.peerHost}...", null, true)
                            is CallState.Connected -> UiState(
                                "In call with ${newState.peerHost}", null, true,
                                speakerphone = activeAudioSession?.isSpeakerphoneEnabled() ?: false,
                                callVolumePercent = activeAudioSession?.callVolumePercent() ?: 50
                            )
                            is CallState.Ended -> UiState(
                                if (current.status.startsWith("Call failed:") ||
                                    current.status.startsWith("Could not accept call:")) {
                                    current.status
                                } else {
                                    "Call ended: ${newState.reason}"
                                },
                                null,
                                false
                            )
                        }
                    }
                },
                onIncoming = { incoming ->
                    callHistoryStore?.begin(incoming.callId.toString(), incoming.senderIp, "Incoming")
                    _callHistory.value = callHistoryStore?.all().orEmpty()
                    runCatching { incomingRingtone?.start() }
                    _state.update {
                        it.copy(
                            status = "Incoming call from ${incoming.senderIp} • waiting for answer",
                            incoming = incoming,
                            active = true,
                            speakerphone = false,
                            callVolumePercent = 50
                        )
                    }
                    runCatching { ensureForeground(app) }.onFailure { error ->
                        _state.update {
                            it.copy(status = "Incoming call notification could not start: " +
                                (error.message ?: error.javaClass.simpleName))
                        }
                    }
                },
                trustedFingerprintsForClient = {
                    // Read the registry for every incoming handshake so peers trusted after
                    // app startup are immediately recognized without restarting the process.
                    runCatching { TrustedPeerRegistry(app).trustedFingerprints().toSet() }.getOrDefault(emptySet())
                },
                onError = { error ->
                    incomingRingtone?.stop()
                    _state.update {
                        it.copy(
                            status = "Call failed: " + (error.message ?: error.javaClass.simpleName),
                            active = false,
                            incoming = null
                        )
                    }
                }
            )
            created.start()
            val localFingerprint = com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(identity.public)
            peerDiscovery?.close()
            peerDiscovery = CallPeerDiscovery(signalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT, onPeer = { peer ->
                _discoveredPeers.update { old ->
                    val previous = old.firstOrNull { it.fingerprint == peer.fingerprint }
                    val merged = if (previous == null) peer else peer.copy(
                        supportedCodecIds = previous.supportedCodecIds + peer.supportedCodecIds
                    )
                    (old.filterNot { it.fingerprint == peer.fingerprint } + merged).sortedBy { it.label }
                }
            }).also { it.start(localFingerprint, DeviceNameStore(app).get()) }
            startPeerExpiry()
            manager = created
            created
        }.onFailure { error ->
            _state.update {
                it.copy(
                    status = "Voice manager could not start: " + (error.message ?: error.javaClass.simpleName),
                    active = false,
                    incoming = null
                )
            }
        }.getOrNull()?.also {
            appContext = app
        }
    }

    @Synchronized
    fun updateAdvertisedDeviceName(name: String) {
        val app = appContext ?: return
        val identity = runCatching { AndroidPeerIdentityStore().getOrCreate() }.getOrNull() ?: return
        val fingerprint = com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(identity.public)
        peerDiscovery?.close()
        peerDiscovery = CallPeerDiscovery(
            signalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
            onPeer = { peer ->
                _discoveredPeers.update { old ->
                    val previous = old.firstOrNull { it.fingerprint == peer.fingerprint }
                    val merged = if (previous == null) peer else peer.copy(
                        supportedCodecIds = previous.supportedCodecIds + peer.supportedCodecIds
                    )
                    (old.filterNot { it.fingerprint == peer.fingerprint } + merged).sortedBy { it.label }
                }
            }
        ).also { it.start(fingerprint, name) }
    }

    @Synchronized
    fun callPeer(host: String, fingerprint: String): Boolean {
        val context = appContext
        if (context == null) {
            _state.update { it.copy(status = "Voice call unavailable: Pulsemesh voice manager is not initialized", active = false) }
            return false
        }
        if (host.isBlank() || fingerprint.isBlank()) {
            _state.update { it.copy(status = "Voice call unavailable: select a connected, trusted peer", active = false) }
            return false
        }
        val current = ensure(context) ?: return false
        // The receiving peer derives our actual route address from the authenticated TCP
        // socket. Do not block calls when an OEM hides or renames its Wi-Fi Direct interface.
        val localIp = wifiDirectIpv4(host).orEmpty()
        _state.update { it.copy(status = "Calling " + host + " • establishing authenticated voice connection…", active = true, incoming = null) }
        try {
            ensureForeground(context)
        } catch (error: Exception) {
            _state.update {
                it.copy(status = "Could not start the voice foreground service: " + (error.message ?: error.javaClass.simpleName), active = false)
            }
            return false
        }
        val peerCapabilities = _discoveredPeers.value.firstOrNull { it.fingerprint == fingerprint }
        val selectedCodecId = if (peerCapabilities?.supportedCodecIds?.contains(2) == true) 2 else 1
        val callSetupStartedAt = SystemClock.elapsedRealtime()
        val started = current.callPeer(
            peerHost = host,
            peerShortId = host.hashCode(),
            peerSignalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
            expectedFingerprint = fingerprint,
            callerIp = localIp,
            udpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
            codecId = selectedCodecId,
            sampleRateHz = 16_000,
            timeoutMs = 120_000L
        )
        val setupLatencyMs = (SystemClock.elapsedRealtime() - callSetupStartedAt).coerceAtLeast(0L)
        if (started) {
            AdaptiveTransportRuntime.setAvailability(
                transport = MeshTransport.WIFI_DIRECT,
                available = true,
                latencyMs = setupLatencyMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            )
            AdaptiveTransportRuntime.choose(TransferIntent.VOICE)
        } else {
            incomingRingtone?.stop()
            AdaptiveTransportRuntime.recordFailure(MeshTransport.WIFI_DIRECT)
            AdaptiveTransportRuntime.choose(TransferIntent.VOICE)
            _state.update { it.copy(status = "Voice call could not start. Check the selected peer and active call state.", active = false) }
        }
        return started
    }

    /**
     * Voice signaling advertises the sender address to the remote group owner. Prefer the
     * Wi-Fi Direct interface; a normal Wi-Fi/mobile address is not routable across the P2P group.
     */
    private fun wifiDirectIpv4(peerHost: String): String? {
        // Ask Android's routing table which local interface reaches this exact peer.
        // Wi-Fi Direct interface names and subnets vary across OEMs; hard-coding
        // 192.168.49.x or requiring an interface name containing "p2p" fails on some phones.
        val routedAddress = runCatching {
            DatagramSocket().use { socket ->
                socket.connect(InetSocketAddress(peerHost, MeshProtocol.DEFAULT_CONTROL_TCP_PORT))
                (socket.localAddress as? Inet4Address)
                    ?.takeIf { !it.isLoopbackAddress && !it.isAnyLocalAddress }
                    ?.hostAddress
            }
        }.getOrNull()
        if (!routedAddress.isNullOrBlank() && isSameIpv4Subnet(peerHost, routedAddress)) {
            return routedAddress
        }

        // OEMs do not consistently name the Wi-Fi Direct interface "p2p*".
        // Match the remote peer's IPv4 subnet first, then prefer an interface whose
        // name indicates P2P. This avoids returning a mobile-data/Wi-Fi address that
        // cannot be routed back across the group.
        return runCatching {
            val peerAddress = java.net.InetAddress.getByName(peerHost) as? Inet4Address
                ?: return@runCatching null
            val peerBytes = peerAddress.address
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            val candidates = mutableListOf<Triple<Int, Int, String>>()
            while (interfaces.hasMoreElements()) {
                val network = interfaces.nextElement()
                if (!network.isUp || network.isLoopback || network.isVirtual) continue
                for (entry in network.interfaceAddresses) {
                    val address = entry.address as? Inet4Address ?: continue
                    if (address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress) continue
                    val localBytes = address.address
                    val prefix = entry.networkPrefixLength.toInt().coerceIn(0, 32)
                    val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
                    val localInt = java.nio.ByteBuffer.wrap(localBytes).int
                    val peerInt = java.nio.ByteBuffer.wrap(peerBytes).int
                    val sameSubnet = (localInt and mask) == (peerInt and mask)
                    if (sameSubnet) {
                        val p2pPreference = if (network.name.contains("p2p", ignoreCase = true)) 0 else 1
                        candidates += Triple(p2pPreference, -prefix, address.hostAddress ?: continue)
                    }
                }
            }
            candidates.sortedWith(compareBy<Triple<Int, Int, String>> { it.first }.thenBy { it.second })
                .firstOrNull()?.third
        }.getOrNull()
    }

    @Synchronized
    fun accept(context: Context, incoming: IncomingCall) {
        val app = context.applicationContext
        appContext = app
        _state.update { it.copy(incoming = incoming, active = true, status = "Preparing secure call…") }
        Thread({
            try {
                // Manager startup, foreground-service setup, signaling and audio initialization
                // must not run on the Activity's main thread.
                val callManager = ensure(app) ?: throw IllegalStateException(
                    _state.value.status.takeIf { it.startsWith("Call failed:") }
                        ?: "Voice signaling could not initialize"
                )
                ensureForeground(app)
                val accepted = callManager.acceptIncoming(incoming, MeshProtocol.DEFAULT_VOICE_UDP_PORT)
                if (!accepted) {
                    _state.update { current ->
                        if (current.status.startsWith("Call failed:") ||
                            current.status.startsWith("Could not start") ||
                            current.status.startsWith("Voice call")) {
                            current.copy(active = false, incoming = null)
                        } else {
                            current.copy(
                                status = "Call acceptance failed: signaling channel or peer is no longer available",
                                active = false,
                                incoming = null
                            )
                        }
                    }
                }
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        status = "Could not accept call: " + (error.message ?: error.javaClass.simpleName),
                        active = false,
                        incoming = null
                    )
                }
            }
        }, "pulsemesh-ui-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun refreshCallHistory() {
        _callHistory.value = callHistoryStore?.all().orEmpty()
    }

    fun setSpeakerphone(enabled: Boolean) {
        val session = activeAudioSession ?: return
        runCatching { session.setSpeakerphone(enabled) }.onSuccess {
            _state.update { it.copy(speakerphone = session.isSpeakerphoneEnabled()) }
        }.onFailure { error ->
            _state.update { it.copy(status = "Audio route change failed: ${error.message ?: "unknown error"}") }
        }
    }

    fun setCallVolume(percent: Int) {
        val session = activeAudioSession ?: return
        runCatching { session.setCallVolumePercent(percent) }.onSuccess {
            _state.update { it.copy(callVolumePercent = session.callVolumePercent()) }
        }.onFailure { error ->
            _state.update { it.copy(status = "Call volume change failed: ${error.message ?: "unknown error"}") }
        }
    }

    @Synchronized
    fun decline(incoming: IncomingCall, reason: String = "declined") {
        incomingRingtone?.stop()
        _state.update { it.copy(incoming = null, active = false, status = "Declining call…") }
        Thread({
            val current = ensure(appContext ?: return@Thread) ?: return@Thread
            current.declineIncoming(incoming, reason)
        }, "pulsemesh-ui-decline").apply {
            isDaemon = true
            start()
        }
    }

    fun onForegroundStartFailed(error: Exception) {
        _state.update {
            it.copy(
                status = "Voice call service could not start: " +
                    (error.message ?: error.javaClass.simpleName),
                active = false,
                incoming = null
            )
        }
    }

    fun ensureForeground(context: Context) {
        val app = context.applicationContext
        appContext = app
        ContextCompat.startForegroundService(
            app,
            Intent(app, CallService::class.java).setAction(CallService.ACTION_ENSURE)
        )
    }

    private fun startPeerExpiry() {
        stopPeerExpiry()
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "pulsemesh-call-peer-expiry").apply { isDaemon = true }
        }
        peerExpiryExecutor = executor
        peerExpiryTask = executor.scheduleAtFixedRate({
            val cutoff = System.currentTimeMillis() - PEER_STALE_AFTER_MS
            _discoveredPeers.update { peers -> peers.filter { it.lastSeenMs >= cutoff } }
        }, PEER_EXPIRY_INTERVAL_MS, PEER_EXPIRY_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    private fun stopPeerExpiry() {
        peerExpiryTask?.cancel(true)
        peerExpiryTask = null
        peerExpiryExecutor?.shutdownNow()
        peerExpiryExecutor = null
    }

    fun stopIfIdle(context: Context) {
        val app = context.applicationContext
        if (_state.value.active || _state.value.incoming != null) return
        incomingRingtone?.stop()
        manager?.let { runCatching { it.close() } }
        manager = null
        peerDiscovery?.close()
        peerDiscovery = null
        stopPeerExpiry()
        _discoveredPeers.value = emptyList()
        app.stopService(Intent(app, CallService::class.java))
        _state.value = UiState()
    }

    fun stop(context: Context) {
        incomingRingtone?.stop()
        val app = context.applicationContext
        manager?.let { runCatching { it.close() } }
        manager = null
        peerDiscovery?.close()
        peerDiscovery = null
        stopPeerExpiry()
        _discoveredPeers.value = emptyList()
        app.stopService(Intent(app, CallService::class.java))
        _state.value = UiState()
    }

    internal fun onManagerClosed() {
        incomingRingtone?.stop()
        manager = null
        peerDiscovery?.close()
        peerDiscovery = null
        stopPeerExpiry()
        _discoveredPeers.value = emptyList()
        _state.value = UiState()
    }

    private fun formatCallQuality(metrics: JitterBufferStats): String {
        val jitter = "%.1f".format(java.util.Locale.US, metrics.estimatedJitterMs)
        return "Jitter $jitter ms • playout " + metrics.targetPlayoutDelayMs +
            " ms • concealed " + metrics.concealedFrames +
            " • dropped " + (metrics.lateOrDuplicateDrops + metrics.overflowDrops)
    }

    private fun isSameIpv4Subnet(peerHost: String, localHost: String): Boolean = runCatching {
        val peer = java.net.InetAddress.getByName(peerHost) as? Inet4Address ?: return@runCatching false
        val local = java.net.InetAddress.getByName(localHost) as? Inet4Address ?: return@runCatching false
        val network = NetworkInterface.getByInetAddress(local) ?: return@runCatching false
        network.interfaceAddresses.any { entry ->
            val address = entry.address as? Inet4Address ?: return@any false
            if (!address.address.contentEquals(local.address)) return@any false
            val prefix = entry.networkPrefixLength.toInt().coerceIn(0, 32)
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            val localInt = java.nio.ByteBuffer.wrap(local.address).int
            val peerInt = java.nio.ByteBuffer.wrap(peer.address).int
            (localInt and mask) == (peerInt and mask)
        }
    }.getOrDefault(false)

    private const val PEER_STALE_AFTER_MS = 15_000L
    private const val PEER_EXPIRY_INTERVAL_MS = 5_000L
}