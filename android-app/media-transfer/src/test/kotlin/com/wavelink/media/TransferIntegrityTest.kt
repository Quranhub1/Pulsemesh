package com.wavelink.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TransferIntegrityTest {
    @Test
    fun hashesAndVerifiesFilesIncrementally() {
        val file = File.createTempFile("pulsemesh", ".sha256")
        try {
            file.writeText("abc")
            val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertTrue(TransferIntegrity.verify(file, expected))
            assertFalse(TransferIntegrity.verify(file, "00".repeat(32)))
            assertFalse(TransferIntegrity.verify(file, "not-a-digest"))
        } finally {
            file.delete()
        }
    }
}
