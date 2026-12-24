package com.wavelink.relay

import com.wavelink.protocol.MeshProtocol
import com.wavelink.protocol.RelayCache
import java.io.File
import java.io.IOException
import java.util.LinkedHashMap
import java.util.Properties

data class RelayEntry(
    val id: String,
    val targetShortId: Int,
    val file: File,
    val createdAtMs: Long,
    var lastAccessedMs: Long,
    val sizeBytes: Long
)

/**
 * Disk-backed, TTL- and LRU-bounded cache for store-and-forward relay payloads.
 *
 * Each payload has a small Properties sidecar so entries can be recovered after process
 * restart. Payload and metadata writes use temporary files followed by rename.
 *
 * This class is synchronized for in-process callers. It is not a multi-process cache:
 * only one process should own a given cacheDir at a time.
 */
class RelayCacheStore(
    private val cacheDir: File,
    private val maxBytes: Long = MeshProtocol.DEFAULT_RELAY_CACHE_BYTES,
    private val ttlMillis: Long = MeshProtocol.RELAY_TTL_MILLIS
) : RelayCache {
    private val entries = LinkedHashMap<String, RelayEntry>()

    init {
        require(maxBytes >= 0L) { "maxBytes must not be negative" }
        require(ttlMillis >= 0L) { "ttlMillis must not be negative" }
        require(cacheDir.exists() || cacheDir.mkdirs()) {
            "Could not create relay cache directory: ${cacheDir.absolutePath}"
        }
        require(cacheDir.isDirectory && cacheDir.canWrite()) {
            "Relay cache path is not a writable directory: ${cacheDir.absolutePath}"
        }

        loadExistingEntries()
        evictExpiredAndOverQuota(System.currentTimeMillis())
    }

    override fun put(
        id: String,
        targetShortId: Int,
        payload: ByteArray,
        nowMs: Long
    ): Boolean = putInternal(id, targetShortId, payload, nowMs)

    /** Convenience overload using the current time. */
    fun put(id: String, targetShortId: Int, payload: ByteArray): Boolean =
        put(id, targetShortId, payload, System.currentTimeMillis())

    /** Returns a cached payload by ID, or null when absent/expired/unreadable. */
    @Synchronized
    override fun get(id: String): ByteArray? {
        val entry = entries[id] ?: return null
        if (System.currentTimeMillis() >= entry.createdAtMs + ttlMillis || !entry.file.isFile) {
            removeEntry(id)
            return null
        }
        return runCatching { entry.file.readBytes() }.getOrNull()?.also {
            // Refresh LRU access time for a get-by-id hit.
            val updated = entry.copy(lastAccessedMs = System.currentTimeMillis())
            entries[id] = updated
            persistMetadata(updated)
        }
    }

    private fun putInternal(
        id: String,
        targetShortId: Int,
        payload: ByteArray,
        nowMs: Long
    ): Boolean {
        if (!isValidId(id) || payload.size.toLong() > maxBytes) return false

        evictExpiredAndOverQuota(nowMs)

        val payloadFile = payloadFile(id)
        val metadataFile = metadataFile(id)
        val payloadTemp = File(cacheDir, "$id.bin.tmp")
        val metadataTemp = File(cacheDir, "$id.meta.tmp")

        return try {
            // Write new content before replacing the previous entry.
            payloadTemp.writeBytes(payload)
            if (!payloadTemp.renameTo(payloadFile)) {
                throw IOException("Could not finalize relay payload")
            }

            val entry = RelayEntry(
                id = id,
                targetShortId = targetShortId,
                file = payloadFile,
                createdAtMs = nowMs,
                lastAccessedMs = nowMs,
                sizeBytes = payloadFile.length()
            )
            writeMetadata(entry, metadataTemp, metadataFile)
            entries[id] = entry
            evictExpiredAndOverQuota(nowMs)
            entries.containsKey(id)
        } catch (_: Exception) {
            payloadTemp.delete()
            metadataTemp.delete()
            // Do not leave an unindexed payload if metadata persistence failed.
            if (!entries.containsKey(id)) payloadFile.delete()
            false
        }
    }

    /**
     * Returns payloads addressed to [targetShortId]. A target ID of zero is a broadcast
     * entry. Access time is updated for LRU eviction and persisted to the sidecar.
     */
    @Synchronized
    override fun getForTarget(
        targetShortId: Int,
        nowMs: Long
    ): List<ByteArray> {
        evictExpiredAndOverQuota(nowMs)

        val result = ArrayList<ByteArray>()
        val matching = entries.values
            .filter { it.targetShortId == 0 || it.targetShortId == targetShortId }
            .sortedBy { it.lastAccessedMs }

        for (entry in matching) {
            if (!entry.file.isFile) {
                removeEntry(entry.id)
                continue
            }

            try {
                val bytes = entry.file.readBytes()
                val updated = entry.copy(lastAccessedMs = nowMs)
                entries[entry.id] = updated
                persistMetadata(updated)
                result.add(bytes)
            } catch (_: Exception) {
                // A damaged/unreadable cache item should not prevent other relays.
                removeEntry(entry.id)
            }
        }
        return result
    }

    /** Convenience overload using the current time. */
    fun getForTarget(targetShortId: Int): List<ByteArray> =
        getForTarget(targetShortId, System.currentTimeMillis())

    @Synchronized
    fun evictExpiredAndOverQuota(nowMs: Long = System.currentTimeMillis()) {
        val expiredIds = entries.values
            .filter {
                nowMs >= it.createdAtMs &&
                    nowMs - it.createdAtMs > ttlMillis ||
                    !it.file.isFile
            }
            .map { it.id }

        expiredIds.forEach(::removeEntry)

        var currentTotal = totalSize()
        if (currentTotal <= maxBytes) return

        val lruOrder = entries.values.sortedBy { it.lastAccessedMs }.map { it.id }
        for (id in lruOrder) {
            if (currentTotal <= maxBytes) break
            val removed = entries[id] ?: continue
            removeEntry(id)
            currentTotal = (currentTotal - removed.sizeBytes).coerceAtLeast(0L)
        }
    }

    @Synchronized
    fun currentSizeBytes(): Long = totalSize()

    @Synchronized
    fun remove(id: String): Boolean = removeEntry(id)

    private fun loadExistingEntries() {
        cacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".meta") }
            ?.forEach { metaFile ->
                val properties = Properties()
                try {
                    metaFile.inputStream().use(properties::load)
                    val id = properties.getProperty(KEY_ID) ?: return@forEach
                    if (!isValidId(id) || metaFile.name != "$id.meta") {
                        metaFile.delete()
                        return@forEach
                    }

                    val target = properties.getProperty(KEY_TARGET)?.toIntOrNull()
                        ?: return@forEach
                    val created = properties.getProperty(KEY_CREATED)?.toLongOrNull()
                        ?: return@forEach
                    val accessed = properties.getProperty(KEY_ACCESSED)?.toLongOrNull()
                        ?: return@forEach
                    val file = payloadFile(id)
                    if (!file.isFile) {
                        metaFile.delete()
                        return@forEach
                    }

                    entries[id] = RelayEntry(
                        id = id,
                        targetShortId = target,
                        file = file,
                        createdAtMs = created,
                        lastAccessedMs = accessed,
                        sizeBytes = file.length()
                    )
                } catch (_: Exception) {
                    metaFile.delete()
                }
            }

        // Remove abandoned temporary files and payloads without valid metadata.
        cacheDir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".tmp")) {
                file.delete()
            } else if (file.name.endsWith(".bin")) {
                val id = file.name.removeSuffix(".bin")
                if (id !in entries) file.delete()
            }
        }
    }

    private fun persistMetadata(entry: RelayEntry) {
        val temp = File(cacheDir, "${entry.id}.meta.tmp")
        writeMetadata(entry, temp, metadataFile(entry.id))
    }

    private fun writeMetadata(entry: RelayEntry, temp: File, destination: File) {
        val properties = Properties().apply {
            setProperty(KEY_ID, entry.id)
            setProperty(KEY_TARGET, entry.targetShortId.toString())
            setProperty(KEY_CREATED, entry.createdAtMs.toString())
            setProperty(KEY_ACCESSED, entry.lastAccessedMs.toString())
        }
        temp.outputStream().use { properties.store(it, "Pulsemesh relay cache entry") }
        if (destination.exists() && !destination.delete()) {
            throw IOException("Could not replace relay metadata")
        }
        if (!temp.renameTo(destination)) {
            throw IOException("Could not finalize relay metadata")
        }
    }

    private fun removeEntry(id: String): Boolean {
        val entry = entries.remove(id)
        val payloadDeleted = payloadFile(id).let { !it.exists() || it.delete() }
        val metadataDeleted = metadataFile(id).let { !it.exists() || it.delete() }
        return entry != null || payloadDeleted && metadataDeleted
    }

    private fun totalSize(): Long = entries.values.fold(0L) { total, entry ->
        if (Long.MAX_VALUE - total < entry.sizeBytes) Long.MAX_VALUE
        else total + entry.sizeBytes
    }

    private fun payloadFile(id: String) = File(cacheDir, "$id.bin")
    private fun metadataFile(id: String) = File(cacheDir, "$id.meta")

    private fun isValidId(id: String): Boolean =
        id.length in 1..MAX_ID_LENGTH &&
            id != "." && id != ".." &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }

    companion object {
        private const val MAX_ID_LENGTH = 128
        private const val KEY_ID = "id"
        private const val KEY_TARGET = "targetShortId"
        private const val KEY_CREATED = "createdAtMs"
        private const val KEY_ACCESSED = "lastAccessedMs"
    }
}
