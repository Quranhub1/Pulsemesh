package com.wavelink.pulsemesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportCapabilityCatalogTest {
    @Test fun everyTransportHasExactlyOneCapabilityDescriptor() {
        val entries = TransportCapabilityCatalog.all()
        assertEquals(MeshTransport.values().toSet(), entries.map { it.transport }.toSet())
        assertEquals(entries.size, entries.map { it.transport }.distinct().size)
    }

    @Test fun longRangeLowBandwidthRadiosAreMessageOnly() {
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.LORA_MESHTASTIC, TransferIntent.MESSAGE))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.APRS_PACKET_RADIO, TransferIntent.CONTROL))
        assertFalse(TransportCapabilityCatalog.supports(MeshTransport.LORA_MESHTASTIC, TransferIntent.FILE))
        assertFalse(TransportCapabilityCatalog.supports(MeshTransport.APRS_PACKET_RADIO, TransferIntent.VOICE))
    }

    @Test fun halowAndNanCanCarryBulkTrafficWhenMeasured() {
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.WIFI_HALOW, TransferIntent.FILE))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.WIFI_AWARE, TransferIntent.VOICE))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.WIFI_60_GHZ, TransferIntent.FILE))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.USB4_DIRECT, TransferIntent.FILE))
    }

    @Test fun proximityAndPairingChannelsAreNotMistakenForBulkTransports() {
        assertFalse(TransportCapabilityCatalog.supports(MeshTransport.UWB_RANGING, TransferIntent.FILE))
        assertFalse(TransportCapabilityCatalog.supports(MeshTransport.ULTRASONIC_PAIRING, TransferIntent.MESSAGE))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.ULTRASONIC_PAIRING, TransferIntent.CONTROL))
        assertTrue(TransportCapabilityCatalog.supports(MeshTransport.OPTICAL_QR, TransferIntent.FILE))
    }

    @Test fun capabilityCatalogDoesNotMakeUnobservedTransportSelectable() {
        val selected = AdaptiveTransportPolicy.select(
            TransferIntent.MESSAGE,
            listOf(TransportHealth(MeshTransport.LORA_MESHTASTIC, false, 0, 0, 0f, 0.2f))
        )
        assertEquals(null, selected)
    }
}
