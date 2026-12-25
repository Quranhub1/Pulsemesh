package com.wavelink.pulsemesh

import org.junit.Assert.*
import org.junit.Test

class SmartTransportCoordinatorTest {
    private val wifi = TransportHealth(MeshTransport.WIFI_DIRECT, true, 20, 12_000, 0.01f, 0.25f)
    private val lan = TransportHealth(MeshTransport.LOCAL_WIFI, true, 24, 9_000, 0.01f, 0.20f)
    private val ble = TransportHealth(MeshTransport.BLE, true, 40, 100, 0.0f, 0.05f)

    @Test fun planReturnsRankedFallbacks() {
        val plan = SmartTransportCoordinator().evaluate(TransferIntent.FILE, listOf(ble, lan, wifi))
        assertEquals(MeshTransport.WIFI_DIRECT, plan.selected?.transport)
        assertEquals(listOf(MeshTransport.LOCAL_WIFI), plan.fallbacks.map { it.transport })
    }

    @Test fun bleIsNotSelectedForVoiceOrFile() {
        val coordinator = SmartTransportCoordinator()
        assertNull(coordinator.evaluate(TransferIntent.FILE, listOf(ble)).selected)
        assertNull(coordinator.evaluate(TransferIntent.VOICE, listOf(ble)).selected)
    }

    @Test fun healthyActiveLinkIsKeptUntilAlternativeIsMateriallyBetter() {
        val coordinator = SmartTransportCoordinator(minimumSwitchAdvantage = 10_000.0)
        coordinator.markActive(MeshTransport.LOCAL_WIFI)
        val plan = coordinator.evaluate(TransferIntent.FILE, listOf(wifi, lan))
        assertEquals(MeshTransport.LOCAL_WIFI, plan.selected?.transport)
        assertTrue(plan.reason.contains("Kept healthy"))
    }

    @Test fun failedLinkIsExcludedUntilExplicitRecovery() {
        val coordinator = SmartTransportCoordinator()
        coordinator.markActive(MeshTransport.WIFI_DIRECT)
        coordinator.markFailed(MeshTransport.WIFI_DIRECT)
        val failedPlan = coordinator.evaluate(TransferIntent.FILE, listOf(wifi, lan))
        assertEquals(MeshTransport.LOCAL_WIFI, failedPlan.selected?.transport)
        assertFalse(failedPlan.fallbacks.any { it.transport == MeshTransport.WIFI_DIRECT })
        coordinator.markRecovered(MeshTransport.WIFI_DIRECT)
        val recoveredPlan = coordinator.evaluate(TransferIntent.FILE, listOf(wifi, lan))
        assertTrue(recoveredPlan.selected != null)
        assertTrue(recoveredPlan.fallbacks.any { it.transport == MeshTransport.WIFI_DIRECT } ||
            recoveredPlan.selected?.transport == MeshTransport.WIFI_DIRECT)
    }

    @Test fun noEligibleLinkProducesNoSelection() {
        val plan = SmartTransportCoordinator().evaluate(
            TransferIntent.VOICE,
            listOf(TransportHealth(MeshTransport.WIFI_DIRECT, false, 10, 1000, 0f, 0f))
        )
        assertNull(plan.selected)
        assertTrue(plan.fallbacks.isEmpty())
    }
}
