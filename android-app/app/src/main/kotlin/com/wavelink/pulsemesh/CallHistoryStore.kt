package com.wavelink.pulsemesh

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class CallHistoryEntry(
    val callId: String,
    val peer: String,
    val direction: String,
    val startedAtMs: Long,
    val answeredAtMs: Long,
    val endedAtMs: Long,
    val callPeriodMs: Long,
    val conversationMs: Long,
    val outcome: String
)

class CallHistoryStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pulsemesh_call_history", Context.MODE_PRIVATE)

    @Synchronized
    fun all(): List<CallHistoryEntry> = decode()

    @Synchronized
    fun begin(callId: String, peer: String, direction: String, startedAtMs: Long = System.currentTimeMillis()) {
        val entries = decode().filterNot { it.callId == callId }.toMutableList()
        entries.add(0, CallHistoryEntry(callId, peer, direction, startedAtMs, 0L, 0L, 0L, 0L, "Ringing"))
        save(entries.take(MAX_ENTRIES))
    }

    @Synchronized
    fun answered(callId: String, answeredAtMs: Long = System.currentTimeMillis()) {
        update(callId) { entry ->
            if (entry.answeredAtMs > 0L) entry else entry.copy(answeredAtMs = answeredAtMs, outcome = "Answered")
        }
    }

    @Synchronized
    fun finish(callId: String?, reason: String, endedAtMs: Long = System.currentTimeMillis()) {
        if (callId.isNullOrBlank()) return
        update(callId) { entry ->
            val callPeriod = (endedAtMs - entry.startedAtMs).coerceAtLeast(0L)
            val conversation = if (entry.answeredAtMs > 0L) {
                (endedAtMs - entry.answeredAtMs).coerceAtLeast(0L)
            } else 0L
            val normalized = when {
                entry.answeredAtMs > 0L -> "Completed"
                reason.contains("declin", true) -> "Declined"
                reason.contains("timeout", true) || reason.contains("expir", true) -> "Missed"
                reason.contains("hung up", true) || reason.contains("cancel", true) -> "Cancelled"
                else -> reason.replace('_', ' ').replaceFirstChar { it.uppercase() }.take(48)
            }
            entry.copy(endedAtMs = endedAtMs, callPeriodMs = callPeriod, conversationMs = conversation, outcome = normalized)
        }
    }

    private fun update(callId: String, transform: (CallHistoryEntry) -> CallHistoryEntry) {
        save(decode().map { if (it.callId == callId) transform(it) else it })
    }

    private fun decode(): List<CallHistoryEntry> = runCatching {
        val array = JSONArray(preferences.getString(KEY_ENTRIES, "[]"))
        (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            CallHistoryEntry(
                callId = item.optString("id"),
                peer = item.optString("peer"),
                direction = item.optString("direction", "Incoming"),
                startedAtMs = item.optLong("started"),
                answeredAtMs = item.optLong("answered"),
                endedAtMs = item.optLong("ended"),
                callPeriodMs = item.optLong("period"),
                conversationMs = item.optLong("conversation"),
                outcome = item.optString("outcome", "Unknown")
            )
        }.filter { it.callId.isNotBlank() }
    }.getOrDefault(emptyList())

    private fun save(entries: List<CallHistoryEntry>) {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(JSONObject().apply {
                put("id", entry.callId)
                put("peer", entry.peer)
                put("direction", entry.direction)
                put("started", entry.startedAtMs)
                put("answered", entry.answeredAtMs)
                put("ended", entry.endedAtMs)
                put("period", entry.callPeriodMs)
                put("conversation", entry.conversationMs)
                put("outcome", entry.outcome)
            })
        }
        preferences.edit().putString(KEY_ENTRIES, array.toString()).apply()
    }

    companion object {
        private const val KEY_ENTRIES = "entries"
        private const val MAX_ENTRIES = 200
    }
}
