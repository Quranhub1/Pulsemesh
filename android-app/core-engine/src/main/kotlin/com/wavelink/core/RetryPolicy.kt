package com.wavelink.core

/**
 * Bounded exponential backoff shared by transports and delivery workers.
 * Attempts are one-based; attempt zero is treated as the first attempt.
 */
data class RetryPolicy(
    val initialDelayMillis: Long = 500L,
    val maxDelayMillis: Long = 30_000L,
    val multiplier: Int = 2,
    val maxAttempts: Int = 6
) {
    init {
        require(initialDelayMillis > 0) { "initialDelayMillis must be positive" }
        require(maxDelayMillis >= initialDelayMillis) {
            "maxDelayMillis must be >= initialDelayMillis"
        }
        require(multiplier >= 1) { "multiplier must be >= 1" }
        require(maxAttempts >= 0) { "maxAttempts must not be negative" }
    }

    fun shouldRetry(completedAttempts: Int): Boolean =
        completedAttempts < maxAttempts

    fun delayMillis(attempt: Int): Long {
        require(attempt >= 0) { "attempt must not be negative" }
        var delay = initialDelayMillis
        repeat(attempt.coerceAtMost(63)) {
            if (delay >= maxDelayMillis / multiplier.coerceAtLeast(1)) {
                return maxDelayMillis
            }
            delay *= multiplier
        }
        return delay.coerceAtMost(maxDelayMillis)
    }
}
