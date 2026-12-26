package com.wavelink.voice

import com.wavelink.security.EphemeralSecureSession
import java.util.logging.Level
import java.util.logging.Logger
import java.io.Closeable
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.PrivateKey
import java.security.PublicKey
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Handles the media side of a call; the voice engine implements this. */
interface VoiceCallHandle {
    fun stop()
}

class UdpVoiceCallHandle(private val engine: UdpVoiceEngine) : VoiceCallHandle {
    override fun stop() = engine.stopCall()
}

sealed interface CallState {
    object Idle : CallState
    data class Ringing(val callId: UUID, val peerShortId: Int, val peerHost: String) : CallState
    data class Connected(val callId: UUID, val peerShortId: Int, val peerHost: String) : CallState
    data class Ended(val callId: UUID?, val reason: String) : CallState
}

data class IncomingCall(
    val callId: UUID,
    val senderShortId: Int,
    val senderIp: String,
    val senderUdpPort: Int,
    val codecId: Int,
    val sampleRateHz: Int,
    val channel: SecureSignalChannel
)

/**
 * Coordinates one signed, encrypted call: signaling over [SecureSignalChannel] and media via a
 * [VoiceCallHandle] (normally [UdpVoiceCallHandle]).
 *
 * Only one call is active at a time. Incoming invites are delivered to [onIncoming]; the caller
 * must invoke [acceptIncoming] or [declineIncoming]. Outgoing calls wait for ACCEPT/DECLINE and
 * then start media on the same authenticated session. The signaling channel stays open for BYE.
 */
class CallManager(
    private val localShortId: Int,
    private val signalPort: Int,
    private val identityPrivateKey: PrivateKey,
    private val identityPublicKey: PublicKey,
    private val trustedFingerprintForClient: (clientIp: String) -> String?,
    private val createVoiceCall: (
        peerHost: String,
        peerShortId: Int,
        session: EphemeralSecureSession,
        udpPort: Int,
        codecId: Int,
        sampleRateHz: Int,
        onError: (Exception) -> Unit
    ) -> VoiceCallHandle?,
    private val onState: (CallState) -> Unit,
    private val onIncoming: (IncomingCall) -> Unit,
    private val onError: (Exception) -> Unit,
    private val trustedFingerprintsForClient: ((clientIp: String) -> Set<String>)? = null,
    private val incomingInviteTimeoutMs: Long = 120_000L
) : Closeable {
    private data class ActiveCall(
        val callId: UUID,
        val channel: SecureSignalChannel,
        @Volatile var handle: VoiceCallHandle?,
        val peerShortId: Int,
        val peerHost: String,
        val outgoing: Boolean
    )

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    private val active = AtomicReference<ActiveCall?>()
    private val pendingIncoming = AtomicReference<IncomingCall?>()
    private val pendingIncomingExpiry = AtomicReference<ScheduledFuture<*>?>()
    private val expiryExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "pulsemesh-invite-expiry").apply { isDaemon = true }
    }
    private val running = AtomicBoolean(false)

    val isActive: Boolean get() = active.get() != null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val socket = ServerSocket(signalPort)
        serverSocket = socket
        acceptThread = Thread { acceptLoop(socket) }.apply {
            isDaemon = true
            start()
        }
        onState(CallState.Idle)
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        pendingIncoming.getAndSet(null)?.let { pending ->
            pendingIncomingExpiry.getAndSet(null)?.cancel(false)
            runCatching { pending.channel.close() }
        }
        active.get()?.let { endIt(it, "manager closed") }
        expiryExecutor.shutdownNow()
        acceptThread?.interrupt()
        acceptThread = null
    }

    fun callPeer(
        peerHost: String,
        peerShortId: Int,
        peerSignalPort: Int,
        expectedFingerprint: String,
        callerIp: String,
        udpPort: Int,
        codecId: Int,
        sampleRateHz: Int,
        timeoutMs: Long = 120_000L
    ): Boolean {
        if (active.get() != null) {
            onError(IllegalStateException("Already in a call"))
            return false
        }
        val callId = UUID.randomUUID()
        val thread = Thread({
            val channel = try {
                SecureSignalChannel.connect(
                    peerHost,
                    peerSignalPort,
                    identityPrivateKey,
                    identityPublicKey,
                    expectedFingerprint,
                    isInitiator = true,
                    timeoutMs = timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                )
            } catch (error: Exception) {
                onError(error)
                return@Thread
            }

            val invite = CallSignal(
                type = CallSignalType.INVITE,
                callId = callId,
                senderShortId = localShortId,
                recipientShortId = peerShortId,
                senderIp = callerIp,
                senderUdpPort = udpPort,
                codecId = codecId,
                sampleRateHz = sampleRateHz,
                createdAtMs = System.currentTimeMillis()
            )
            if (!sendSafely(channel, invite)) {
                runCatching { channel.close() }
                return@Thread
            }

            // Signal the caller UI that the peer has been invited. This is the precise
            // point to start local ringback audio; no ringtone is sent over the voice stream.
            onState(CallState.Ringing(callId, peerShortId, peerHost))

            val deadline = System.currentTimeMillis() + timeoutMs
            var accept: CallSignal? = null
            while (System.currentTimeMillis() < deadline) {
                val remainingMs = (deadline - System.currentTimeMillis())
                    .coerceAtLeast(1L)
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
                val reply = try {
                    channel.receive(remainingMs)
                } catch (_: SocketTimeoutException) {
                    break
                } catch (error: Exception) {
                    onError(error)
                    runCatching { channel.close() }
                    onState(CallState.Ended(callId, "signalling channel lost"))
                    return@Thread
                }
                if (reply == null) {
                    runCatching { channel.close() }
                    onState(CallState.Ended(callId, "signalling channel closed"))
                    return@Thread
                }
                if (reply.callId != callId) continue
                when (reply.type) {
                    CallSignalType.ACCEPT -> {
                        accept = reply
                        break
                    }
                    CallSignalType.DECLINE,
                    CallSignalType.BYE -> {
                        runCatching { channel.close() }
                        onState(CallState.Ended(callId, reply.type.name))
                        return@Thread
                    }
                    else -> Unit
                }
            }

            val acceptSignal = accept
            if (acceptSignal == null) {
                runCatching { channel.close() }
                onState(CallState.Ended(callId, "timeout"))
                return@Thread
            }

            if (acceptSignal.codecId != invite.codecId || acceptSignal.sampleRateHz != invite.sampleRateHz) {
                runCatching { channel.close() }
                onError(IllegalStateException("Peer accepted with an incompatible voice codec or sample rate"))
                onState(CallState.Ended(callId, "incompatible media format"))
                return@Thread
            }

            val handle = createVoiceCall(
                peerHost,
                acceptSignal.senderShortId,
                channel.session(),
                acceptSignal.senderUdpPort,
                invite.codecId,
                invite.sampleRateHz,
                ::onVoiceError
            ) ?: run {
                runCatching { channel.close() }
                onState(CallState.Ended(callId, "voice unavailable"))
                return@Thread
            }
            val activeCall = ActiveCall(
                callId = callId,
                channel = channel,
                handle = handle,
                peerShortId = peerShortId,
                peerHost = peerHost,
                outgoing = true
            )
            active.set(activeCall)
            onState(CallState.Connected(callId, peerShortId, peerHost))

            while (running.get() && active.get() === activeCall) {
                val signal = try {
                    channel.receive()
                } catch (_: Exception) {
                    break
                }
                if (signal == null || signal.type == CallSignalType.BYE || signal.callId != callId) break
            }
            endIt(activeCall, "call ended")
        }, "pulsemesh-call-outgoing").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun acceptIncoming(call: IncomingCall, udpPort: Int): Boolean {
        LOGGER.info("Accept requested for incoming call ${call.callId}; pending=${pendingIncoming.get()?.callId}, active=${active.get()?.callId}")
        if (!pendingIncoming.compareAndSet(call, null)) {
            LOGGER.warning("Accept rejected for ${call.callId}: invitation is no longer pending")
            runCatching { call.channel.close() }
            onError(IllegalStateException(
                "Incoming invitation expired or was replaced before it could be accepted"
            ))
            onState(CallState.Ended(call.callId, "invitation expired or no longer pending"))
            return false
        }
        pendingIncomingExpiry.getAndSet(null)?.cancel(false)
        if (active.get() != null) {
            declineIncoming(call, "already in a call")
            return false
        }

        // Commit acceptance before touching microphone/audio hardware. AudioRecord or an OEM
        // AudioManager failure must not make the remote caller interpret a valid answer as a
        // mysteriously closed signaling socket.
        val activeCall = ActiveCall(
            callId = call.callId,
            channel = call.channel,
            handle = null,
            peerShortId = call.senderShortId,
            peerHost = call.senderIp,
            outgoing = false
        )
        if (!active.compareAndSet(null, activeCall)) {
            declineIncoming(call, "already in a call")
            return false
        }

        // All socket writes and audio initialization run off the caller (normally UI) thread.
        Thread({
            val accept = CallSignal(
                type = CallSignalType.ACCEPT,
                callId = call.callId,
                senderShortId = localShortId,
                recipientShortId = call.senderShortId,
                senderIp = "",
                senderUdpPort = udpPort,
                codecId = call.codecId,
                sampleRateHz = call.sampleRateHz,
                createdAtMs = System.currentTimeMillis()
            )
            if (!sendSafely(call.channel, accept)) {
                LOGGER.severe("ACCEPT transmission failed for call ${call.callId}")
                endIt(activeCall, "accept signal could not be delivered")
                return@Thread
            }
            LOGGER.info("ACCEPT transmitted for call ${call.callId}; initializing voice media")
            onState(CallState.Connected(call.callId, call.senderShortId, call.senderIp))

            val handle = try {
                createVoiceCall(
                    call.senderIp,
                    call.senderShortId,
                    call.channel.session(),
                    call.senderUdpPort,
                    call.codecId,
                    call.sampleRateHz,
                    ::onVoiceError
                )
            } catch (error: Exception) {
                LOGGER.log(Level.SEVERE, "Voice media initialization threw for call ${call.callId}", error)
                onVoiceError(error)
                null
            }
            if (handle == null) {
                if (active.get() === activeCall) {
                    sendBye(activeCall)
                    endIt(activeCall, "voice media initialization failed")
                }
                return@Thread
            }
            if (active.get() !== activeCall) {
                runCatching { handle.stop() }
                return@Thread
            }
            activeCall.handle = handle

            while (running.get() && active.get() === activeCall) {
                val signal = try {
                    call.channel.receive()
                } catch (error: Exception) {
                    LOGGER.log(Level.WARNING, "Signaling receive failed for call ${call.callId}: ${error.message}", error)
                    break
                }
                if (signal == null || signal.type == CallSignalType.BYE || signal.callId != call.callId) break
            }
            endIt(activeCall, "call ended")
        }, "pulsemesh-call-accept").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun sendBye(call: ActiveCall) {
        runCatching {
            call.channel.send(
                CallSignal(
                    type = CallSignalType.BYE,
                    callId = call.callId,
                    senderShortId = localShortId,
                    recipientShortId = call.peerShortId,
                    senderIp = "",
                    senderUdpPort = 0,
                    codecId = 0,
                    sampleRateHz = 0,
                    createdAtMs = System.currentTimeMillis()
                )
            )
        }.onFailure { error ->
            LOGGER.log(Level.WARNING, "Could not send BYE for call ${call.callId}: ${error.message}", error)
        }
    }

    fun declineIncoming(call: IncomingCall, reason: String = "declined") {
        val wasPending = pendingIncoming.compareAndSet(call, null)
        if (wasPending) pendingIncomingExpiry.getAndSet(null)?.cancel(false)
        // Decline can be triggered directly by a UI action; never write to TCP on that thread.
        Thread({
            try {
                call.channel.send(
                    CallSignal(
                        type = CallSignalType.DECLINE,
                        callId = call.callId,
                        senderShortId = localShortId,
                        recipientShortId = call.senderShortId,
                        senderIp = "",
                        senderUdpPort = 0,
                        codecId = 0,
                        sampleRateHz = 0,
                        createdAtMs = System.currentTimeMillis()
                    )
                )
            } catch (error: Exception) {
                LOGGER.log(Level.FINE, "Decline signal could not be delivered for ${call.callId}", error)
            } finally {
                runCatching { call.channel.close() }
            }
        }, "pulsemesh-call-decline").apply {
            isDaemon = true
            start()
        }
        if (wasPending) onState(CallState.Ended(call.callId, reason))
    }

    fun hangup() {
        active.get()?.let { endIt(it, "hung up") }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get() && !socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (error: Exception) {
                if (running.get()) onError(error)
                break
            }
            val clientIp = runCatching { client.inetAddress?.hostAddress.orEmpty() }.getOrDefault("")
            LOGGER.info("Incoming signaling TCP connection from $clientIp")
            val fingerprints = runCatching {
                trustedFingerprintsForClient?.invoke(clientIp)
                    ?: setOfNotNull(trustedFingerprintForClient(clientIp))
            }.onFailure { error ->
                LOGGER.log(Level.SEVERE, "Trusted-peer lookup failed for $clientIp", error)
            }.getOrDefault(emptySet())
            if (fingerprints.isEmpty()) {
                LOGGER.warning("Rejected signaling connection from $clientIp: no trusted fingerprints")
                runCatching { client.close() }
                continue
            }
            val channel = try {
                SecureSignalChannel.accept(
                    client,
                    identityPrivateKey,
                    identityPublicKey,
                    fingerprints,
                    timeoutMs = 5_000
                )
            } catch (error: Exception) {
                LOGGER.log(Level.WARNING, "Secure signaling handshake failed for $clientIp", error)
                null
            }
            if (channel == null) {
                LOGGER.warning("Secure signaling handshake rejected or timed out for $clientIp")
                continue
            }
            LOGGER.info("Authenticated signaling channel established for $clientIp")

            val signal = try {
                channel.receive(INCOMING_INVITE_TIMEOUT_MS)
            } catch (_: SocketTimeoutException) {
                runCatching { channel.close() }
                continue
            } catch (error: Exception) {
                onError(error)
                runCatching { channel.close() }
                continue
            }
            if (signal == null) {
                LOGGER.warning("Authenticated peer $clientIp closed before sending an INVITE")
                runCatching { channel.close() }
                continue
            }
            LOGGER.info("Received ${signal.type} signal ${signal.callId} from $clientIp (peer=${signal.senderShortId}, codec=${signal.codecId}, rate=${signal.sampleRateHz})")
            if (signal.type != CallSignalType.INVITE) {
                LOGGER.warning("Closing $clientIp signaling channel: first signal was ${signal.type}, not INVITE")
                runCatching { channel.close() }
                continue
            }
            if (active.get() != null) {
                declineIncoming(
                    IncomingCall(
                        signal.callId,
                        signal.senderShortId,
                        clientIp,
                        signal.senderUdpPort,
                        signal.codecId,
                        signal.sampleRateHz,
                        channel
                    ),
                    "already in a call"
                )
            } else {
                val incoming = IncomingCall(
                    signal.callId,
                    signal.senderShortId,
                    clientIp,
                    signal.senderUdpPort,
                    signal.codecId,
                    signal.sampleRateHz,
                    channel
                )
                val previous = pendingIncoming.getAndSet(incoming)
                if (previous != null) {
                    runCatching { previous.channel.close() }
                    pendingIncomingExpiry.getAndSet(null)?.cancel(false)
                    onState(CallState.Ended(previous.callId, "superseded by another invitation"))
                }
                val expiry = expiryExecutor.schedule({
                    if (pendingIncoming.compareAndSet(incoming, null)) {
                        runCatching { incoming.channel.close() }
                        pendingIncomingExpiry.set(null)
                        onState(CallState.Ended(incoming.callId, "invitation expired"))
                    }
                }, incomingInviteTimeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                pendingIncomingExpiry.set(expiry)
                if (pendingIncoming.get() === incoming) {
                    LOGGER.info("Incoming INVITE ${incoming.callId} is pending; notifying UI callback")
                    // UI/service callbacks must never be able to terminate the signaling
                    // accept loop. Keep the authenticated channel pending for the user.
                    runCatching { onIncoming(incoming) }.onSuccess {
                        LOGGER.info("Incoming INVITE ${incoming.callId} delivered to UI callback")
                    }.onFailure { error ->
                        LOGGER.log(Level.SEVERE, "Incoming-call UI callback failed for ${incoming.callId}", error)
                        onError(if (error is Exception) error else RuntimeException(error))
                    }
                } else {
                    expiry.cancel(false)
                }
            }
        }
    }

    private fun onVoiceError(error: Exception) {
        LOGGER.log(Level.SEVERE, "Voice engine failed: ${error.message ?: error.javaClass.simpleName}", error)
        active.get()?.let {
            sendBye(it)
            endIt(it, "voice error: ${error.message ?: error.javaClass.simpleName}")
        }
        onError(error)
    }

    private fun sendSafely(channel: SecureSignalChannel, signal: CallSignal): Boolean = try {
        channel.send(signal)
        true
    } catch (error: Exception) {
        LOGGER.log(Level.SEVERE, "Failed to send ${signal.type} signaling message for call ${signal.callId}: ${error.message}", error)
        onError(error)
        false
    }

    private fun endIt(call: ActiveCall, reason: String) {
        if (active.compareAndSet(call, null)) {
            LOGGER.info("Ending call ${call.callId} (${if (call.outgoing) "outgoing" else "incoming"}): $reason")
            runCatching { call.handle?.stop() }
            runCatching { call.channel.close() }
            onState(CallState.Ended(call.callId, reason))
        }
    }

    companion object {
        private val LOGGER: Logger = Logger.getLogger("PulsemeshCallManager")
        private const val INCOMING_INVITE_TIMEOUT_MS = 5_000
    }
}
