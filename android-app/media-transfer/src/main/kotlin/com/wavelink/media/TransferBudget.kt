package com.wavelink.media

data class TransferBudgetSnapshot(
    val activeTransfers: Int,
    val totalBytes: Long
)

/**
 * Process-wide concurrency and byte budget for file transfers.
 *
 * Tokens must be unique per transfer. Release is idempotent; acquiring an already-held token
 * replaces its size and is the caller's responsibility to avoid.
 */
class TransferBudget(
    private val maxConcurrentTransfers: Int,
    private val maxTotalBytes: Long
) {
    init {
        require(maxConcurrentTransfers > 0) { "maxConcurrentTransfers must be positive" }
        require(maxTotalBytes > 0L) { "maxTotalBytes must be positive" }
    }

    private val lock = Any()
    private val active = mutableMapOf<Any, Long>()

    fun acquire(token: Any, sizeBytes: Long): Boolean = synchronized(lock) {
        require(sizeBytes >= 0L) { "sizeBytes must not be negative" }
        if (active.size >= maxConcurrentTransfers && !active.containsKey(token)) return false
        val current = active.values.sum()
        if (current + sizeBytes > maxTotalBytes) return false
        active[token] = sizeBytes
        true
    }

    fun release(token: Any) {
        synchronized(lock) {
            active.remove(token)
        }
    }

    fun snapshot(): TransferBudgetSnapshot = synchronized(lock) {
        TransferBudgetSnapshot(active.size, active.values.sum())
    }
}