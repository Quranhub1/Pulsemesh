package com.wavelink.voice

import com.wavelink.security.AuthenticatedPeerHandshake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CallManagerTest {
    private fun keys(): Pair<KeyPair, KeyPair> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val first = generator.generateKeyPair()
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return first to generator.generateKeyPair()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun outgoingAndIncomingCallsConnectAndHangUp() {
        val (callerIdentity, calleeIdentity) = keys()
        val callerFingerprint = AuthenticatedPeerHandshake.fingerprint(callerIdentity.public)
        val calleeFingerprint = AuthenticatedPeerHandshake.fingerprint(calleeIdentity.public)
        val calleeSignalPort = freePort()
        val callerSignalPort = freePort()

        val callerRinging = CountDownLatch(1)
        val callerConnected = CountDownLatch(1)
        val calleeConnected = CountDownLatch(1)
        val callerStarted = CountDownLatch(1)
        val calleeStarted = CountDownLatch(1)
        val callerEnded = CountDownLatch(1)
        val calleeEnded = CountDownLatch(1)
        val callerStopped = CountDownLatch(1)
        val calleeStopped = CountDownLatch(1)
        val callerError = AtomicReference<Exception?>()
        val calleeError = AtomicReference<Exception?>()
        val callerEndedReason = AtomicReference<String?>()
        val calleeEndedReason = AtomicReference<String?>()

        lateinit var calleeManager: CallManager
        calleeManager = CallManager(
            localShortId = 200,
            signalPort = calleeSignalPort,
            identityPrivateKey = calleeIdentity.private,
            identityPublicKey = calleeIdentity.public,
            trustedFingerprintForClient = { callerFingerprint },
            createVoiceCall = { peerHost, peerShortId, _, remoteUdpPort, codecId, sampleRateHz, _ ->
                assertEquals("127.0.0.1", peerHost)
                assertEquals(100, peerShortId)
                assertEquals("Incoming media must target the caller's advertised UDP port", 55_571, remoteUdpPort)
                assertEquals(1, codecId)
                assertEquals(16_000, sampleRateHz)
                FakeVoiceHandle(calleeStarted, calleeStopped)
            },
            onState = { state ->
                when (state) {
                    is CallState.Connected -> calleeConnected.countDown()
                    is CallState.Ended -> {
                        calleeEndedReason.set(state.reason)
                        calleeEnded.countDown()
                    }
                    else -> Unit
                }
            },
            onIncoming = { incoming -> calleeManager.acceptIncoming(incoming, 48111) },
            onError = { calleeError.set(it) }
        )

        val callerManager = CallManager(
            localShortId = 100,
            signalPort = callerSignalPort,
            identityPrivateKey = callerIdentity.private,
            identityPublicKey = callerIdentity.public,
            trustedFingerprintForClient = { calleeFingerprint },
            createVoiceCall = { _, peerShortId, _, remoteUdpPort, codecId, sampleRateHz, _ ->
                assertEquals(200, peerShortId)
                assertEquals("Outgoing media must target the callee's advertised UDP port", 48_111, remoteUdpPort)
                assertEquals(1, codecId)
                assertEquals(16_000, sampleRateHz)
                FakeVoiceHandle(callerStarted, callerStopped)
            },
            onState = { state ->
                when (state) {
                    is CallState.Ringing -> callerRinging.countDown()
                    is CallState.Connected -> callerConnected.countDown()
                    is CallState.Ended -> {
                        callerEndedReason.set(state.reason)
                        callerEnded.countDown()
                    }
                    else -> Unit
                }
            },
            onIncoming = {},
            onError = { callerError.set(it) }
        )

        try {
            calleeManager.start()
            callerManager.start()
            assertTrue(
                "Could not start outgoing call",
                callerManager.callPeer(
                    peerHost = "127.0.0.1",
                    peerShortId = 200,
                    peerSignalPort = calleeSignalPort,
                    expectedFingerprint = calleeFingerprint,
                    callerIp = "",
                    udpPort = 55_571,
                    codecId = 1,
                    sampleRateHz = 16_000,
                    timeoutMs = 10_000L
                )
            )

            assertTrue("Caller did not enter outgoing ringing state", callerRinging.await(10, TimeUnit.SECONDS))
            assertTrue("Caller did not connect", callerConnected.await(10, TimeUnit.SECONDS))
            assertTrue("Callee did not connect", calleeConnected.await(10, TimeUnit.SECONDS))
            assertTrue("Caller voice did not start", callerStarted.await(10, TimeUnit.SECONDS))
            assertTrue("Callee voice did not start", calleeStarted.await(10, TimeUnit.SECONDS))

            callerManager.hangup()

            assertTrue("Caller call did not end", callerEnded.await(10, TimeUnit.SECONDS))
            assertTrue("Callee call did not end", calleeEnded.await(10, TimeUnit.SECONDS))
            assertTrue("Caller voice did not stop", callerStopped.await(10, TimeUnit.SECONDS))
            assertTrue("Callee voice did not stop", calleeStopped.await(10, TimeUnit.SECONDS))
            assertNull("Caller unexpected error", callerError.get())
            assertNull("Callee unexpected error", calleeError.get())
        } finally {
            callerManager.close()
            calleeManager.close()
        }
    }

    @Test
    fun outgoingCallTimeoutEndsRingingWithoutStartingMedia() {
        val (callerIdentity, calleeIdentity) = keys()
        val callerFingerprint = AuthenticatedPeerHandshake.fingerprint(callerIdentity.public)
        val calleeFingerprint = AuthenticatedPeerHandshake.fingerprint(calleeIdentity.public)
        val calleeSignalPort = freePort()
        val callerSignalPort = freePort()
        val incomingReceived = CountDownLatch(1)
        val callerRinging = CountDownLatch(1)
        val callerEnded = CountDownLatch(1)
        val endedReason = AtomicReference<String?>()
        val callerError = AtomicReference<Exception?>()

        val calleeManager = CallManager(
            localShortId = 200,
            signalPort = calleeSignalPort,
            identityPrivateKey = calleeIdentity.private,
            identityPublicKey = calleeIdentity.public,
            trustedFingerprintForClient = { callerFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                throw AssertionError("Media must not start when the callee does not accept")
            },
            onState = {},
            onIncoming = { incomingReceived.countDown() },
            onError = { throw AssertionError("Unexpected callee error", it) }
        )
        val callerManager = CallManager(
            localShortId = 100,
            signalPort = callerSignalPort,
            identityPrivateKey = callerIdentity.private,
            identityPublicKey = callerIdentity.public,
            trustedFingerprintForClient = { calleeFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                throw AssertionError("Media must not start before ACCEPT")
            },
            onState = { state ->
                when (state) {
                    is CallState.Ringing -> callerRinging.countDown()
                    is CallState.Ended -> {
                        endedReason.set(state.reason)
                        callerEnded.countDown()
                    }
                    else -> Unit
                }
            },
            onIncoming = {},
            onError = { callerError.set(it) }
        )

        try {
            calleeManager.start()
            callerManager.start()
            assertTrue(
                "Could not start outgoing call",
                callerManager.callPeer(
                    peerHost = "127.0.0.1",
                    peerShortId = 200,
                    peerSignalPort = calleeSignalPort,
                    expectedFingerprint = calleeFingerprint,
                    callerIp = "",
                    udpPort = 48111,
                    codecId = 1,
                    sampleRateHz = 16_000,
                    timeoutMs = 700L
                )
            )
            assertTrue("Caller did not enter ringing state", callerRinging.await(5, TimeUnit.SECONDS))
            assertTrue("Callee did not receive INVITE", incomingReceived.await(5, TimeUnit.SECONDS))
            assertTrue("Caller did not leave ringing after timeout", callerEnded.await(5, TimeUnit.SECONDS))
            assertEquals("timeout", endedReason.get())
            assertNull("Caller reported an unexpected error", callerError.get())
        } finally {
            callerManager.close()
            calleeManager.close()
        }
    }


    @Test
    fun unansweredIncomingInvitationExpiresAndClosesSignallingChannel() {
        val (callerIdentity, calleeIdentity) = keys()
        val callerFingerprint = AuthenticatedPeerHandshake.fingerprint(callerIdentity.public)
        val calleeFingerprint = AuthenticatedPeerHandshake.fingerprint(calleeIdentity.public)
        val calleeSignalPort = freePort()
        val callerSignalPort = freePort()
        val incomingReceived = CountDownLatch(1)
        val calleeEnded = CountDownLatch(1)
        val callerEnded = CountDownLatch(1)
        val calleeReason = AtomicReference<String?>()
        val callerReason = AtomicReference<String?>()

        val calleeManager = CallManager(
            localShortId = 200,
            signalPort = calleeSignalPort,
            identityPrivateKey = calleeIdentity.private,
            identityPublicKey = calleeIdentity.public,
            trustedFingerprintForClient = { callerFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                throw AssertionError("Media must not start for an unanswered invitation")
            },
            onState = { state ->
                if (state is CallState.Ended) {
                    calleeReason.set(state.reason)
                    calleeEnded.countDown()
                }
            },
            onIncoming = { incomingReceived.countDown() },
            onError = { throw AssertionError("Unexpected callee error", it) },
            incomingInviteTimeoutMs = 300L
        )
        val callerManager = CallManager(
            localShortId = 100,
            signalPort = callerSignalPort,
            identityPrivateKey = callerIdentity.private,
            identityPublicKey = callerIdentity.public,
            trustedFingerprintForClient = { calleeFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                throw AssertionError("Media must not start before ACCEPT")
            },
            onState = { state ->
                if (state is CallState.Ended) {
                    callerReason.set(state.reason)
                    callerEnded.countDown()
                }
            },
            onIncoming = {},
            onError = {}
        )

        try {
            calleeManager.start()
            callerManager.start()
            assertTrue(
                "Could not start outgoing call",
                callerManager.callPeer(
                    peerHost = "127.0.0.1",
                    peerShortId = 200,
                    peerSignalPort = calleeSignalPort,
                    expectedFingerprint = calleeFingerprint,
                    callerIp = "",
                    udpPort = 48111,
                    codecId = 1,
                    sampleRateHz = 16_000,
                    timeoutMs = 5_000L
                )
            )
            assertTrue("Callee did not receive INVITE", incomingReceived.await(5, TimeUnit.SECONDS))
            assertTrue("Callee did not expire pending invitation", calleeEnded.await(5, TimeUnit.SECONDS))
            assertEquals("invitation expired", calleeReason.get())
            assertTrue("Caller did not observe signalling closure", callerEnded.await(5, TimeUnit.SECONDS))
            assertTrue(
                "Caller did not report a terminal signalling state",
                callerReason.get() == "signalling channel closed" ||
                    callerReason.get() == "signalling channel lost"
            )
        } finally {
            callerManager.close()
            calleeManager.close()
        }
    }


    @Test
    fun incomingCallCanBeAcceptedAfterUserTakesTimeToAnswer() {
        val (callerIdentity, calleeIdentity) = keys()
        val callerFingerprint = AuthenticatedPeerHandshake.fingerprint(callerIdentity.public)
        val calleeFingerprint = AuthenticatedPeerHandshake.fingerprint(calleeIdentity.public)
        val calleeSignalPort = freePort()
        val callerSignalPort = freePort()
        val incomingRef = AtomicReference<IncomingCall?>()
        val incomingReceived = CountDownLatch(1)
        val callerConnected = CountDownLatch(1)
        val calleeConnected = CountDownLatch(1)
        val callerError = AtomicReference<Exception?>()
        val calleeError = AtomicReference<Exception?>()

        lateinit var calleeManager: CallManager
        calleeManager = CallManager(
            localShortId = 200,
            signalPort = calleeSignalPort,
            identityPrivateKey = calleeIdentity.private,
            identityPublicKey = calleeIdentity.public,
            trustedFingerprintForClient = { callerFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ -> object : VoiceCallHandle { override fun stop() {} } },
            onState = { if (it is CallState.Connected) calleeConnected.countDown() },
            onIncoming = { incoming -> incomingRef.set(incoming); incomingReceived.countDown() },
            onError = { calleeError.set(it) },
            incomingInviteTimeoutMs = 5_000L
        )
        val callerManager = CallManager(
            localShortId = 100,
            signalPort = callerSignalPort,
            identityPrivateKey = callerIdentity.private,
            identityPublicKey = callerIdentity.public,
            trustedFingerprintForClient = { calleeFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ -> object : VoiceCallHandle { override fun stop() {} } },
            onState = { if (it is CallState.Connected) callerConnected.countDown() },
            onIncoming = {},
            onError = { callerError.set(it) }
        )
        try {
            calleeManager.start()
            callerManager.start()
            assertTrue(callerManager.callPeer(
                peerHost = "127.0.0.1",
                peerShortId = 200,
                peerSignalPort = calleeSignalPort,
                expectedFingerprint = calleeFingerprint,
                callerIp = "",
                udpPort = 48111,
                codecId = 1,
                sampleRateHz = 16_000,
                timeoutMs = 5_000L
            ))
            assertTrue("Incoming invite was not received", incomingReceived.await(3, TimeUnit.SECONDS))
            Thread.sleep(1_500L) // Simulate the user taking time to answer.
            val incoming = incomingRef.get() ?: throw AssertionError("Missing pending invitation")
            assertTrue("Delayed acceptance failed", calleeManager.acceptIncoming(incoming, 48111))
            assertTrue("Caller did not receive delayed ACCEPT", callerConnected.await(3, TimeUnit.SECONDS))
            assertTrue("Callee did not connect", calleeConnected.await(3, TimeUnit.SECONDS))
            assertNull(callerError.get())
            assertNull(calleeError.get())
        } finally {
            callerManager.close()
            calleeManager.close()
        }
    }

    @Test
    fun incomingAcceptanceIsDeliveredBeforeMediaInitializationFailure() {
        val (callerIdentity, calleeIdentity) = keys()
        val callerFingerprint = AuthenticatedPeerHandshake.fingerprint(callerIdentity.public)
        val calleeFingerprint = AuthenticatedPeerHandshake.fingerprint(calleeIdentity.public)
        val calleeSignalPort = freePort()
        val callerSignalPort = freePort()
        val callerConnected = CountDownLatch(1)
        val callerEnded = CountDownLatch(1)
        val calleeEnded = CountDownLatch(1)
        val calleeError = AtomicReference<Exception?>()
        val callerEndedReason = AtomicReference<String?>()

        lateinit var calleeManager: CallManager
        calleeManager = CallManager(
            localShortId = 200,
            signalPort = calleeSignalPort,
            identityPrivateKey = calleeIdentity.private,
            identityPublicKey = calleeIdentity.public,
            trustedFingerprintForClient = { callerFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                throw IllegalStateException("simulated microphone initialization failure")
            },
            onState = { state -> if (state is CallState.Ended) calleeEnded.countDown() },
            onIncoming = { incoming -> calleeManager.acceptIncoming(incoming, 48111) },
            onError = { calleeError.set(it) }
        )
        val callerManager = CallManager(
            localShortId = 100,
            signalPort = callerSignalPort,
            identityPrivateKey = callerIdentity.private,
            identityPublicKey = callerIdentity.public,
            trustedFingerprintForClient = { calleeFingerprint },
            createVoiceCall = { _, _, _, _, _, _, _ ->
                object : VoiceCallHandle { override fun stop() {} }
            },
            onState = { state ->
                when (state) {
                    is CallState.Connected -> callerConnected.countDown()
                    is CallState.Ended -> {
                        callerEndedReason.set(state.reason)
                        callerEnded.countDown()
                    }
                    else -> Unit
                }
            },
            onIncoming = {},
            onError = {}
        )

        try {
            calleeManager.start()
            callerManager.start()
            assertTrue(callerManager.callPeer(
                peerHost = "127.0.0.1",
                peerShortId = 200,
                peerSignalPort = calleeSignalPort,
                expectedFingerprint = calleeFingerprint,
                callerIp = "",
                udpPort = 48111,
                codecId = 1,
                sampleRateHz = 16_000,
                timeoutMs = 5_000L
            ))
            assertTrue("Caller never received ACCEPT", callerConnected.await(5, TimeUnit.SECONDS))
            assertTrue("Callee did not end after media initialization failed", calleeEnded.await(5, TimeUnit.SECONDS))
            assertTrue("Caller did not receive BYE after media initialization failed", callerEnded.await(5, TimeUnit.SECONDS))
            assertTrue(
                "Caller did not receive a clean media-failure termination",
                callerEndedReason.get() == "call ended"
            )
            assertEquals("simulated microphone initialization failure", calleeError.get()?.message)
        } finally {
            callerManager.close()
            calleeManager.close()
        }
    }

    private class FakeVoiceHandle(
        private val started: CountDownLatch,
        private val stopped: CountDownLatch
    ) : VoiceCallHandle {
        init {
            started.countDown()
        }

        override fun stop() {
            stopped.countDown()
        }
    }
}
