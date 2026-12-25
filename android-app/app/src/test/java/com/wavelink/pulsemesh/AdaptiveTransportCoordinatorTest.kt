package com.wavelink.pulsemesh
import org.junit.Assert.*
import org.junit.Test

class AdaptiveTransportCoordinatorTest {
    private fun health(transport: MeshTransport, latency: Int = 20, throughput: Int = 12_000,
        failure: Float = 0.01f, available: Boolean = true) =
        TransportHealth(transport, available, latency, throughput, failure, 0.1f)

    @Test fun keepsHealthyRouteUntilChallengerWinsRepeatedly() {
        val coordinator = AdaptiveTransportCoordinator(challengerWinsRequired = 3)
        val initial = coordinator.choose(TransferIntent.FILE, listOf(
            health(MeshTransport.WIFI_DIRECT, throughput = 10_000),
            health(MeshTransport.LOCAL_WIFI, throughput = 8_000)))
        assertEquals(MeshTransport.WIFI_DIRECT, initial.selected)
        val challenger = listOf(health(MeshTransport.WIFI_DIRECT, throughput = 2_000),
            health(MeshTransport.LOCAL_WIFI, throughput = 20_000))
        assertEquals(MeshTransport.WIFI_DIRECT, coordinator.choose(TransferIntent.FILE, challenger).selected)
        assertEquals(MeshTransport.WIFI_DIRECT, coordinator.choose(TransferIntent.FILE, challenger).selected)
        val switched = coordinator.choose(TransferIntent.FILE, challenger)
        assertEquals(MeshTransport.LOCAL_WIFI, switched.selected)
        assertTrue(switched.changed)
    }

    @Test fun immediatelyRecommendsFailoverWhenActiveRouteDisappears() {
        val coordinator = AdaptiveTransportCoordinator()
        coordinator.choose(TransferIntent.MESSAGE, listOf(health(MeshTransport.NEARBY)))
        val decision = coordinator.choose(TransferIntent.MESSAGE, listOf(
            health(MeshTransport.NEARBY, available = false),
            health(MeshTransport.BLE, latency = 40, throughput = 100)))
        assertEquals(MeshTransport.BLE, decision.selected)
        assertTrue(decision.changed)
    }

    @Test fun returnsNoRouteWhenAllCandidatesAreUnhealthy() {
        val coordinator = AdaptiveTransportCoordinator()
        val decision = coordinator.choose(TransferIntent.FILE, listOf(
            health(MeshTransport.WIFI_DIRECT, failure = 0.99f),
            health(MeshTransport.LOCAL_WIFI, available = false)))
        assertNull(decision.selected)
    }

    @Test fun maintainsIndependentRoutesForDifferentIntents() {
        val coordinator = AdaptiveTransportCoordinator()
        val data = listOf(health(MeshTransport.NEARBY), health(MeshTransport.BLE, latency = 5, throughput = 50))
        coordinator.choose(TransferIntent.FILE, data)
        val message = coordinator.choose(TransferIntent.MESSAGE, data)
        assertNotNull(message.selected)
    }
}
