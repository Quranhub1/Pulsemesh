package com.wavelink.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshLinkSelectorTest {
    @Test
    fun fileTransfersNeverSelectBle() {
        val ble = link("phone-a", MeshLinkType.BLE, bandwidth = 100)
        val decision = MeshLinkSelector.select(listOf(ble), MeshTrafficClass.FILE_TRANSFER, payloadBytes = 20_000)
        assertNull(decision.selected)
    }

    @Test
    fun voiceRequiresAuthenticatedIpTransport() {
        val unauthenticatedWifi = link("wifi", MeshLinkType.WIFI_DIRECT, authenticated = false)
        val ble = link("ble", MeshLinkType.BLE)
        val decision = MeshLinkSelector.select(
            listOf(unauthenticatedWifi, ble),
            MeshTrafficClass.VOICE
        )
        assertNull(decision.selected)
    }

    @Test
    fun smallMessagesCanUseBleButLargeMessagesCannot() {
        val ble = link("ble", MeshLinkType.BLE)
        assertEquals(
            MeshLinkType.BLE,
            MeshLinkSelector.select(listOf(ble), MeshTrafficClass.MESSAGE, payloadBytes = 128).selected?.type
        )
        assertNull(
            MeshLinkSelector.select(listOf(ble), MeshTrafficClass.MESSAGE, payloadBytes = 2_048).selected
        )
    }

    @Test
    fun choosesBestEligibleLinkAndAvoidsSmallRouteChanges() {
        val current = link("current", MeshLinkType.LAN, bandwidth = 20_000, latency = 20)
        val slightlyBetter = link("better", MeshLinkType.WIFI_DIRECT, bandwidth = 20_000, latency = 18)
        val retained = MeshLinkSelector.select(
            listOf(current, slightlyBetter),
            MeshTrafficClass.MESSAGE,
            currentPeerId = "current"
        )
        assertEquals("current", retained.selected?.peerId)

        val fast = link("fast", MeshLinkType.WIFI_DIRECT, bandwidth = 100_000, latency = 5)
        val switched = MeshLinkSelector.select(
            listOf(current, fast),
            MeshTrafficClass.FILE_TRANSFER,
            currentPeerId = "current"
        )
        assertEquals("fast", switched.selected?.peerId)
    }

    @Test
    fun lowBatteryAndRepeatedFailuresReduceRoutePreference() {
        val healthy = link("healthy", MeshLinkType.LAN, battery = 90)
        val weak = link("weak", MeshLinkType.WIFI_DIRECT, battery = 10, failures = 4)
        val decision = MeshLinkSelector.select(
            listOf(healthy, weak),
            MeshTrafficClass.MESSAGE,
            minimumBatteryPercent = 5
        )
        assertEquals("healthy", decision.selected?.peerId)
        assertTrue(decision.rankedCandidates.size == 2)
    }

    private fun link(
        id: String,
        type: MeshLinkType,
        authenticated: Boolean = true,
        bandwidth: Int = 5_000,
        latency: Int = 30,
        battery: Int = 80,
        failures: Int = 0
    ) = MeshLinkCandidate(
        peerId = id,
        type = type,
        connected = true,
        authenticated = authenticated,
        rssiDbm = -55,
        estimatedBandwidthKbps = bandwidth,
        latencyMs = latency,
        batteryPercent = battery,
        consecutiveFailures = failures
    )
}
