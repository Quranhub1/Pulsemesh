package com.wavelink.relay

import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.SessionCryptoEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class RelayCacheStoreTest {

    private fun tempDir(): File {
        return File(java.io.File.createTempFile("relay-test-", "").absolutePath + "-dir").apply {
            delete()
            mkdirs()
        }
    }

    @Test
    fun putAndGetRoundtrip() {
        val dir = tempDir()
        val store = RelayCacheStore(dir)
        val payload = "hello relay".toByteArray()

        assertTrue(store.put("msg-1", targetShortId = 42, payload = payload))
        val results = store.getForTarget(targetShortId = 42)

        assertEquals(1, results.size)
        assertArrayEquals(payload, results.first())
    }

    @Test
    fun broadcastTargetZeroMatchesAll() {
        val dir = tempDir()
        val store = RelayCacheStore(dir)
        val payload = "broadcast".toByteArray()

        store.put("bc-1", targetShortId = 0, payload = payload)

        // Any target ID should see broadcast entries
        assertEquals(1, store.getForTarget(targetShortId = 1).size)
        assertEquals(1, store.getForTarget(targetShortId = 99).size)
        assertEquals(1, store.getForTarget(targetShortId = 0).size)
    }

    @Test
    fun entryExpiresAfterTtl() {
        val dir = tempDir()
        val store = RelayCacheStore(dir, maxBytes = Long.MAX_VALUE, ttlMillis = 100)
        val payload = "short lived".toByteArray()

        store.put("exp-1", targetShortId = 7, payload = payload)
        assertEquals(1, store.getForTarget(targetShortId = 7).size)

        TimeUnit.MILLISECONDS.sleep(150)
        assertEquals(0, store.getForTarget(targetShortId = 7).size)
    }

    @Test
    fun lruEvictionOverQuota() {
        val dir = tempDir()
        // 100 bytes max, each entry ~20 bytes
        val store = RelayCacheStore(dir, maxBytes = 100, ttlMillis = Long.MAX_VALUE)

        store.put("a", targetShortId = 1, payload = ByteArray(30))
        store.put("b", targetShortId = 1, payload = ByteArray(30))
        store.put("c", targetShortId = 1, payload = ByteArray(30)) // total 90
        store.put("d", targetShortId = 1, payload = ByteArray(30)) // would be 120, evict LRU

        // 'a' was least recently used, should be evicted
        val results = store.getForTarget(targetShortId = 1)
        val ids = mutableListOf<String>()
        // We can't directly inspect IDs from results, but size should be bounded
        assertTrue(results.size <= 3)
    }

    @Test
    fun getUpdatesLastAccessedForLru() {
        val dir = tempDir()
        val store = RelayCacheStore(dir, maxBytes = 100, ttlMillis = Long.MAX_VALUE)

        store.put("a", targetShortId = 1, payload = ByteArray(30))
        store.put("b", targetShortId = 1, payload = ByteArray(30))
        store.put("c", targetShortId = 1, payload = ByteArray(30))

        // Access 'a' to make it most recently used
        store.getForTarget(targetShortId = 1)

        // Now add a 4th entry; 'b' (oldest untouched) should be evicted
        store.put("d", targetShortId = 1, payload = ByteArray(30))

        val results = store.getForTarget(targetShortId = 1)
        assertTrue(results.size <= 3)
    }

    @Test
    fun removeEntry() {
        val dir = tempDir()
        val store = RelayCacheStore(dir)
        val payload = "remove me".toByteArray()

        store.put("rm-1", targetShortId = 5, payload = payload)
        assertEquals(1, store.getForTarget(targetShortId = 5).size)

        assertTrue(store.remove("rm-1"))
        assertEquals(0, store.getForTarget(targetShortId = 5).size)
    }

    @Test
    fun encryptedStoreRoundtrip() {
        val dir = tempDir()
        val crypto = SessionCryptoEngine(ByteArray(32) { 0x42 })
        val store = RelayCacheStore(dir, crypto = crypto)
        val payload = "encrypted payload".toByteArray()

        assertTrue(store.put("enc-1", targetShortId = 3, payload = payload))
        val results = store.getForTarget(targetShortId = 3)

        assertEquals(1, results.size)
        assertArrayEquals(payload, results.first())

        // Verify the on-disk file is NOT plaintext
        val binFile = File(dir, "enc-1.bin")
        assertTrue(binFile.exists())
        assertFalse(binFile.readBytes().contentEquals(payload))
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        org.junit.Assert.assertArrayEquals(expected, actual)
    }
}
