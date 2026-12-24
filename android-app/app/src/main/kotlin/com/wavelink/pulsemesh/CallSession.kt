package com.wavelink.pulsemesh

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.TrustedPeerRegistry
import com.wavelink.voice.CallManager
import com.wavelink.voice.CallState
import com.wavelink.voice.IncomingCall
import com.wavelink.voice.UdpVoiceCallHandle
import com.wavelink.voice.UdpVoiceEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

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
        val active: Boolean = false
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private var manager: CallManager? = null
    private var appContext: Context? = null

    @Synchronized
    fun ensure(context: Context): CallManager? {
        val existing = manager
        if (existing != null) return existing
        val app = context.applicationContext
        return runCatching {
            val identity = AndroidPeerIdentityStore().getOrCreate()
            val trusted = TrustedPeerRegistry(app).trustedFingerprints().toSet()
            val created = CallManager(
                localShortId = computeLocalPeerShortId(app),
                signalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
                identityPrivateKey = identity.private,
                identityPublicKey = identity.public,
                trustedFingerprintForClient = { null },
                createVoiceCall = { host, shortId, session, udpPort, onError ->
                    val engine = UdpVoiceEngine(computeLocalPeerShortId(app))
                    try {
                        engine.startSecureCall(host, shortId, session, udpPort, onError = onError)
                        UdpVoiceCallHandle(engine)
                    } catch (error: Exception) {
                        onError(error)
                        null
                    }
                },
                onState = { newState ->
                    _state.update { old ->
                        when (newState) {
                            CallState.Idle -> UiState("Voice idle", null, false)
                            is CallState.Ringing -> UiState("Calling ${newState.peerHost}...", null, true)
                            is CallState.Connected -> UiState("In call with ${newState.peerHost}", null, true)
                            is CallState.Ended -> UiState("Call ended: ${newState.reason}", null, false)
                        }
                    }
                },
                onIncoming = { incoming ->
                    _state.update { it.copy(incoming = incoming, active = true) }
                    ensureForeground(app)
                },
                trustedFingerprintsForClient = { trusted },
                onError = { error ->
                    _state.update { it.copy(status = "Call error: ${error.message ?: error.javaClass.simpleName}") }
                }
            )
            manager = created
            created.start()
            created
        }.getOrNull()?.also {
            appContext = app
        }
    }

    @Synchronized
    fun callPeer(host: String, fingerprint: String) {
        val context = appContext ?: return
        val current = ensure(context) ?: return
        val localIp = LocalNetworkIp.first()
        if (localIp == null) {
            _state.update { it.copy(status = "No local LAN IPv4 address is available for voice") }
            return
        }
        _state.update { it.copy(active = true) }
        ensureForeground(context)
        current.callPeer(
            peerHost = host,
            peerShortId = host.hashCode(),
            peerSignalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
            expectedFingerprint = fingerprint,
            callerIp = localIp,
            udpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
            codecId = 1,
            sampleRateHz = 16_000,
            timeoutMs = 15_000L
        )
    }

    @Synchronized
    fun accept(incoming: IncomingCall) {
        val context = appContext ?: return
        _state.update { it.copy(incoming = incoming, active = true) }
        ensureForeground(context)
        ensure(context)?.acceptIncoming(incoming, MeshProtocol.DEFAULT_VOICE_UDP_PORT)
    }

    @Synchronized
    fun decline(incoming: IncomingCall, reason: String = "declined") {
        val current = ensure(appContext ?: return) ?: return
        _state.update { it.copy(incoming = null, active = false) }
        current.declineIncoming(incoming, reason)
    }

    fun ensureForeground(context: Context) {
        val app = context.applicationContext
        appContext = app
        ContextCompat.startForegroundService(
            app,
            Intent(app, CallService::class.java).setAction(CallService.ACTION_ENSURE)
        )
    }

    fun stopIfIdle(context: Context) {
        val app = context.applicationContext
        if (_state.value.active || _state.value.incoming != null) return
        manager?.let { runCatching { it.close() } }
        manager = null
        app.stopService(Intent(app, CallService::class.java))
        _state.value = UiState()
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        manager?.let { runCatching { it.close() } }
        manager = null
        app.stopService(Intent(app, CallService::class.java))
        _state.value = UiState()
    }

    internal fun onManagerClosed() {
        manager = null
        _state.value = UiState()
    }
}