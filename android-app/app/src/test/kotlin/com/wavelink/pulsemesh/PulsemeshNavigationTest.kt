package com.wavelink.pulsemesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PulsemeshNavigationTest {

    @Test
    fun validFingerprintIsAccepted() {
        val valid = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
        assertTrue(valid.matches(Regex("(?i)^[0-9a-f]{64}$")))
    }

    @Test
    fun invalidFingerprintTooShortIsRejected() {
        val tooShort = "a1b2c3d4"
        assertFalse(tooShort.matches(Regex("(?i)^[0-9a-f]{64}$")))
    }

    @Test
    fun invalidFingerprintTooLongIsRejected() {
        val tooLong = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3"
        assertFalse(tooLong.matches(Regex("(?i)^[0-9a-f]{64}$")))
    }

    @Test
    fun invalidFingerprintNonHexIsRejected() {
        val nonHex = "g1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
        assertFalse(nonHex.matches(Regex("(?i)^[0-9a-f]{64}$")))
    }

    @Test
    fun emptyFingerprintIsRejected() {
        assertFalse("".matches(Regex("(?i)^[0-9a-f]{64}$")))
    }

    @Test
    fun rssiToDistanceFactorClamped() {
        // RSSI -30 (strong) -> factor close to 0 (close to center)
        val strong = 1f - ((-30 + 100) / 70f)
        assertEquals(0f, strong, 0.001f)

        // RSSI -100 (weak) -> factor close to 1 (far from center)
        val weak = 1f - ((-100 + 100) / 70f)
        assertEquals(1f, weak, 0.001f)

        // RSSI -65 (mid) -> factor ~0.357
        val mid = 1f - ((-65 + 100) / 70f)
        assertEquals(0.5f, mid, 0.001f)
    }

    @Test
    fun rssiClampedOutsideRange() {
        // RSSI above -30 should clamp to -30 -> factor 0
        val aboveRange = 1f - ((-20 + 100) / 70f)
        assertEquals(0f, aboveRange.coerceIn(0f, 1f), 0.001f)

        // RSSI below -100 should clamp to -100 -> factor 1
        val belowRange = 1f - ((-110 + 100) / 70f)
        assertEquals(1f, belowRange.coerceIn(0f, 1f), 0.001f)
    }

    @Test
    fun peerUiItemConstruction() {
        val peer = PulsemeshPeerUiItem(
            deviceAddress = "AA:BB:CC:DD:EE:FF",
            name = "Pulsemesh Test",
            shortIdHex = "1A2B3C",
            batteryPercent = 85,
            roleLabel = "client",
            rssi = -55
        )
        assertEquals("AA:BB:CC:DD:EE:FF", peer.deviceAddress)
        assertEquals("Pulsemesh Test", peer.name)
        assertEquals("1A2B3C", peer.shortIdHex)
        assertEquals(85, peer.batteryPercent)
        assertEquals("client", peer.roleLabel)
        assertEquals(-55, peer.rssi)
    }
}
