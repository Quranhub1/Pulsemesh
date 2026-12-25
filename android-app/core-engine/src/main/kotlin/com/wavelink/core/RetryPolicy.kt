package com.wavelink.core
data class RetryPolicy(val initialDelayMillis:Long=500L,val maxDelayMillis:Long=30_000L,val multiplier:Int=2,val maxAttempts:Int=6) {
 init { require(initialDelayMillis>0);require(maxDelayMillis>=initialDelayMillis);require(multiplier>=1);require(maxAttempts>=0) }
 fun shouldRetry(completedAttempts:Int)=completedAttempts<maxAttempts
 fun delayMillis(attempt:Int):Long {
  require(attempt>=0);var delay=initialDelayMillis
  repeat(attempt.coerceAtMost(63)){if(delay>=maxDelayMillis/multiplier.coerceAtLeast(1))return maxDelayMillis;delay*=multiplier}
  return delay.coerceAtMost(maxDelayMillis)
 }
}