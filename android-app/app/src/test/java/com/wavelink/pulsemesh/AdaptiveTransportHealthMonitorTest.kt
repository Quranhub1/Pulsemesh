package com.wavelink.pulsemesh

import org.junit.Assert.*
import org.junit.Test

class AdaptiveTransportHealthMonitorTest {
    @Test fun recordsMeasuredGoodputAndSelectsOnlyObservedTransport() {
        var now = 1_000L
        val monitor = AdaptiveTransportHealthMonitor(nowMs = { now })
        assertTrue(monitor.observations().isEmpty())

        monitor.recordSuccess(MeshTransport.LOCAL_WIFI, setupLatencyMs = 80,
            transferredBytes = 1_000_000, durationMs = 1_000)

        val observation = monitor.observations().single()
        assertEquals(MeshTransport.LOCAL_WIFI, observation.transport)
        assertEquals(8_000, observation.throughputKbps)
        assertEquals(80, observation.latencyMs)
        assertEquals(MeshTransport.LOCAL_WIFI, monitor.choose(TransferIntent.FILE).selected)
    }

    @Test fun marksTransportUnavailableAfterThreeConsecutiveFailures() {
        val monitor = AdaptiveTransportHealthMonitor()
        monitor.recordSuccess(MeshTransport.LOCAL_WIFI, 50, 500_000, 1_000)
        repeat(3) { monitor.recordFailure(MeshTransport.LOCAL_WIFI) }
        val observation = monitor.observations().single()
        assertFalse(observation.available)
        assertTrue(observation.failureRate > 0f)
        assertNull(monitor.choose(TransferIntent.FILE).selected)
    }

    @Test fun expiresStaleMeasurementsInsteadOfTreatingOldRouteAsHealthy() {
        var now = 10_000L
        val monitor = AdaptiveTransportHealthMonitor(nowMs = { now }, staleAfterMs = 1_000L)
        monitor.recordSuccess(MeshTransport.LOCAL_WIFI, 40, 100_000, 1_000)
        assertEquals(1, monitor.observations().size)
        now += 1_001L
        assertTrue(monitor.observations().isEmpty())
        assertNull(monitor.choose(TransferIntent.FILE).selected)
    }

    @Test fun failureAloneNeverInventsRouteAvailability() {
        val monitor = AdaptiveTransportHealthMonitor()
        monitor.recordFailure(MeshTransport.NEARBY)
        val observation = monitor.observations().single()
        assertFalse(observation.available)
        assertNull(monitor.choose(TransferIntent.MESSAGE).selected)
    }

    @Test fun successfulTransferRecoversPreviouslyFailedRoute() {
        val monitor = AdaptiveTransportHealthMonitor()
        repeat(3) { monitor.recordFailure(MeshTransport.LOCAL_WIFI) }
        assertFalse(monitor.observations().single().available)
        monitor.recordSuccess(MeshTransport.LOCAL_WIFI, 65, 800_000, 1_000)
        assertTrue(monitor.observations().single().available)
        assertEquals(6_400, monitor.observations().single().throughputKbps)
    }
}

    @Test fun voiceRouteUsesMeasuredCallSetupAndStaysFreshWhileMediaMetricsArrive() {
        var now = 10_000L
        val monitor = AdaptiveTransportHealthMonitor(nowMs = { now }, staleAfterMs = 2_000L)
        monitor.setAvailability(MeshTransport.WIFI_DIRECT, true, latencyMs = 120)
        assertEquals(MeshTransport.WIFI_DIRECT, monitor.choose(TransferIntent.VOICE).selected)
        now += 1_500L
        monitor.setAvailability(MeshTransport.WIFI_DIRECT, true)
        assertEquals(1, monitor.observations().size)
        now += 2_001L
        assertTrue(monitor.observations().isEmpty())
        assertNull(monitor.choose(TransferIntent.VOICE).selected)
    }
