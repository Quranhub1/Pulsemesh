package com.wavelink.pulsemesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class SeenMessageStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun marksPersistsAndReloadsIds() {
        val file = File(temporaryFolder.newFolder("relay"), "seen.txt")
        val store = SeenMessageStore(file)
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()

        assertFalse(store.contains(first))
        assertTrue(store.mark(first))
        assertTrue(store.contains(first))
        assertFalse(store.mark(first))
        assertTrue(store.mark(second))

        val reopened = SeenMessageStore(file)
        assertTrue(reopened.contains(first))
        assertTrue(reopened.contains(second))
        assertEquals(2, reopened.size())
    }

    @Test
    fun ignoresInvalidLines() {
        val file = File(temporaryFolder.newFolder("relay"), "seen.txt")
        file.writeText("not-a-uuid\n${UUID.randomUUID()}\n\n")
        val store = SeenMessageStore(file)
        assertEquals(1, store.size())
    }
}