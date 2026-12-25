package com.wavelink.pulsemesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AdaptiveTransportPolicyTest {
    @Test fun fileTransfersPreferHighThroughputAndExcludeBle() {
        val selected = AdaptiveTransportPolicy.select(
            TransferIntent.FILE,
            listOf(
                TransportHealth(MeshTransport.BLE, true, 30, 200, 0.0f, 0.1f),
                TransportHealth(MeshTransport.WIFI_DIRECT, true, 15, 18_000, 0.02f, 0.3f),
                TransportHealth(MeshTransport.LOCAL_WIFI, true, 25, 8_000, 0.01f, 0.2f)
            )
        )
        assertNotNull(selected)
        assertEquals(MeshTransport.WIFI_DIRECT, selected?.transport)
    }

    @Test fun unreliableTransportIsRejected() {
        val selected = AdaptiveTransportPolicy.select(
            TransferIntent.MESSAGE,
            listOf(TransportHealth(MeshTransport.NEARBY, true, 5, 500, 0.95f, 0.1f))
        )
        assertNull(selected)
    }

    @Test fun bleRemainsAvailableForControlTraffic() {
        val selected = AdaptiveTransportPolicy.select(
            TransferIntent.CONTROL,
            listOf(TransportHealth(MeshTransport.BLE, true, 45, 120, 0.01f, 0.1f))
        )
        assertEquals(MeshTransport.BLE, selected?.transport)
    }
}
