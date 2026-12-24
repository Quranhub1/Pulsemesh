package com.wavelink.pulsemesh

import java.io.File
import java.util.UUID

/** Persists delivered relay message IDs so restarts do not replay duplicates. */
class SeenMessageStore(private val file: File) {
    private val lock = Any()
    private val ids = mutableSetOf<UUID>()

    init {
        if (file.isFile) {
            runCatching {
                file.readLines().forEach { line ->
                    val id = runCatching { UUID.fromString(line.trim()) }.getOrNull()
                    if (id != null) ids.add(id)
                }
            }
        }
    }

    /** Returns true when this call recorded a new ID. */
    fun mark(id: UUID): Boolean = synchronized(lock) {
        if (!ids.add(id)) return false
        runCatching { file.writeText(ids.joinToString("\n")) }
        true
    }

    fun contains(id: UUID): Boolean = synchronized(lock) { id in ids }

    fun size(): Int = synchronized(lock) { ids.size }
}