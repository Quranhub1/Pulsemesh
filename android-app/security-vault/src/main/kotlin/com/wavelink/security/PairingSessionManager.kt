package com.wavelink.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * In-memory, one-time pairing codes and short-lived bearer sessions.
 *
 * Pairing codes are six decimal digits and expire quickly. A successful exchange consumes
 * the code and returns a high-entropy session token. Only token digests are retained.
 * Persisting sessions is deliberately left to the application layer.
 */
class PairingSessionManager(
    private val pairingCodeTtlMs: Long = DEFAULT_PAIRING_CODE_TTL_MS,
    private val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    private val random: SecureRandom = SecureRandom()
) {
    private var pairingCodeDigest: ByteArray? = null
    private var pairingCodeExpiresAtMs: Long = 0L
    private val sessions = mutableMapOf<String, Long>()

    init {
        require(pairingCodeTtlMs > 0L) { "Pairing code TTL must be positive" }
        require(sessionTtlMs > 0L) { "Session TTL must be positive" }
    }

    /** Creates or replaces the pending one-time code. Display it only over a trusted UI. */
    @Synchronized
    fun issuePairingCode(nowMs: Long = System.currentTimeMillis()): String {
        purgeExpired(nowMs)
        val code = "%06d".format(java.util.Locale.ROOT, random.nextInt(CODE_SPACE))
        pairingCodeDigest = sha256(code.toByteArray(Charsets.US_ASCII))
        pairingCodeExpiresAtMs = safeAdd(nowMs, pairingCodeTtlMs)
        return code
    }

    /**
     * Exchanges a valid pairing code for a bearer session token.
     * Returns null for invalid, expired, or already-consumed codes.
     */
    @Synchronized
    fun exchangePairingCode(
        candidate: String,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        purgeExpired(nowMs)
        val expected = pairingCodeDigest ?: return null
        if (!CODE_REGEX.matches(candidate)) return null

        val supplied = sha256(candidate.toByteArray(Charsets.US_ASCII))
        if (!MessageDigest.isEqual(expected, supplied)) return null

        pairingCodeDigest = null
        pairingCodeExpiresAtMs = 0L

        val tokenBytes = ByteArray(SESSION_TOKEN_BYTES).also(random::nextBytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes)
        sessions[encodeDigest(sha256(token.toByteArray(Charsets.US_ASCII)))] =
            safeAdd(nowMs, sessionTtlMs)
        return token
    }

    @Synchronized
    fun isSessionValid(token: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        purgeExpired(nowMs)
        if (token.length !in MIN_TOKEN_LENGTH..MAX_TOKEN_LENGTH) return false
        val digest = runCatching { encodeDigest(sha256(token.toByteArray(Charsets.US_ASCII))) }
            .getOrNull() ?: return false
        return sessions.containsKey(digest)
    }

    @Synchronized
    fun revokeSession(token: String) {
        if (token.length !in MIN_TOKEN_LENGTH..MAX_TOKEN_LENGTH) return
        sessions.remove(encodeDigest(sha256(token.toByteArray(Charsets.US_ASCII))))
    }

    @Synchronized
    fun revokeAll() {
        pairingCodeDigest = null
        pairingCodeExpiresAtMs = 0L
        sessions.clear()
    }

    private fun purgeExpired(nowMs: Long) {
        if (pairingCodeDigest != null && nowMs >= pairingCodeExpiresAtMs) {
            pairingCodeDigest = null
            pairingCodeExpiresAtMs = 0L
        }
        sessions.entries.removeAll { nowMs >= it.value }
    }

    private fun safeAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun encodeDigest(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    companion object {
        const val DEFAULT_PAIRING_CODE_TTL_MS = 2 * 60 * 1000L
        const val DEFAULT_SESSION_TTL_MS = 8 * 60 * 60 * 1000L
        private const val CODE_SPACE = 1_000_000
        private const val SESSION_TOKEN_BYTES = 32
        private const val MIN_TOKEN_LENGTH = 40
        private const val MAX_TOKEN_LENGTH = 64
        private val CODE_REGEX = Regex("^[0-9]{6}$")
    }
}
