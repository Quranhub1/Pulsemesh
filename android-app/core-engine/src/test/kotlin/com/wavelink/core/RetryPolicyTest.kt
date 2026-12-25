package com.wavelink.core
import org.junit.Assert.*
import org.junit.Test
class RetryPolicyTest {
 @Test fun exponentialDelayCapped(){val p=RetryPolicy(250,2000);assertEquals(250L,p.delayMillis(0));assertEquals(500L,p.delayMillis(1));assertEquals(1000L,p.delayMillis(2));assertEquals(2000L,p.delayMillis(3));assertEquals(2000L,p.delayMillis(20))}
 @Test fun retryCountBounded(){val p=RetryPolicy(maxAttempts=3);assertTrue(p.shouldRetry(0));assertTrue(p.shouldRetry(2));assertFalse(p.shouldRetry(3))}
 @Test(expected=IllegalArgumentException::class) fun negativeAttemptRejected(){RetryPolicy().delayMillis(-1)}
}