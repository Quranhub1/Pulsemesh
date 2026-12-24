package com.wavelink.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class PairingSessionManagerTest {
    @Test
    fun pairingCodeIsOneTimeAndSessionExpires() {
        val manager = PairingSessionManager(
            pairingCodeTtlMs = 100L,
            sessionTtlMs = 500L,
            random = SecureRandom()
        )

        val code = manager.issuePairingCode(nowMs = 1_000L)
        val token = manager.exchangePairingCode(code, nowMs = 1_050L)

        assertNotNull(token)
        assertTrue(manager.isSessionValid(token!!, nowMs = 1_100L))
        assertNull(manager.exchangePairingCode(code, nowMs = 1_100L))
        assertFalse(manager.isSessionValid(token, nowMs = 1_600L))
    }

    @Test
    fun pairingCodeExpiresAndCanBeReplaced() {
        val manager = PairingSessionManager(pairingCodeTtlMs = 50L, sessionTtlMs = 500L)
        val expiredCode = manager.issuePairingCode(nowMs = 100L)

        assertNull(manager.exchangePairingCode(expiredCode, nowMs = 150L))

        val replacement = manager.issuePairingCode(nowMs = 151L)
        assertNotNull(manager.exchangePairingCode(replacement, nowMs = 152L))
    }

    @Test
    fun revokedSessionIsRejected() {
        val manager = PairingSessionManager()
        val code = manager.issuePairingCode(nowMs = 10L)
        val token = manager.exchangePairingCode(code, nowMs = 11L)!!

        manager.revokeSession(token)

        assertFalse(manager.isSessionValid(token, nowMs = 12L))
    }
}
