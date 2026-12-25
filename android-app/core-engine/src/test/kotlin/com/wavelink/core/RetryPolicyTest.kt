package com.wavelink.core

import org.junit.Assert.*
import org.junit.Test

class RetryPolicyTest {
    @Test
    fun delayGrowsExponentiallyAndIsCapped() {
        val policy = RetryPolicy(initialDelayMillis = 250, maxDelayMillis = 2_000)
        assertEquals(250L, policy.delayMillis(0))
        assertEquals(500L, policy.delayMillis(1))
        assertEquals(1_000L, policy.delayMillis(2))
        assertEquals(2_000L, policy.delayMillis(3))
        assertEquals(2_000L, policy.delayMillis(20))
    }

    @Test
    fun retryCountIsBounded() {
        val policy = RetryPolicy(maxAttempts = 3)
        assertTrue(policy.shouldRetry(0))
        assertTrue(policy.shouldRetry(2))
        assertFalse(policy.shouldRetry(3))
    }

    @Test(expected = IllegalArgumentException::class)
    fun negativeAttemptIsRejected() {
        RetryPolicy().delayMillis(-1)
    }
}
