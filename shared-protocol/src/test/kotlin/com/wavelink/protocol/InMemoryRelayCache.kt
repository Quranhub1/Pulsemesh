package com.wavelink.protocol

class InMemoryRelayCache : RelayCache {
    private data class Entry(val targetShortId: Int, val payload: ByteArray)
    private val entries = LinkedHashMap<String, Entry>()

    override fun put(id: String, targetShortId: Int, payload: ByteArray, nowMs: Long): Boolean {
        entries[id] = Entry(targetShortId, payload)
        return true
    }

    override fun get(id: String): ByteArray? = entries[id]?.payload

    override fun getForTarget(
        targetShortId: Int,
        nowMs: Long
    ): List<ByteArray> = entries.values
        .filter { it.targetShortId == 0 || it.targetShortId == targetShortId }
        .map { it.payload }
}