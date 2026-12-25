package com.wavelink.pulsemesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingBootstrapPlannerTest {
    private val planner = PairingBootstrapPlanner()

    @Test fun shakeMustBeExplicitBeforeAnyBootstrapChannelIsSelected() {
        val result = planner.plan(true, listOf(
            TransportHealth(MeshTransport.LORA_MESHTASTIC, true, 200, 1, 0.0f, 0.1f)
        ))
        assertTrue(planner.plan(false, listOf(
            TransportHealth(MeshTransport.LORA_MESHTASTIC, true, 200, 1, 0.0f, 0.1f)
        )).isEmpty())
        assertEquals(MeshTransport.LORA_MESHTASTIC, result.single().transport)
    }

    @Test fun proximityAndOpticalChannelsAreNotTreatedAsBulkDataLinks() {
        val result = planner.plan(true, listOf(
            TransportHealth(MeshTransport.UWB_RANGING, true, 10, 0, 0.0f, 0.1f),
            TransportHealth(MeshTransport.OPTICAL_QR, true, 500, 30, 0.0f, 0.1f),
            TransportHealth(MeshTransport.ULTRASONIC_PAIRING, true, 300, 1, 0.0f, 0.1f)
        ))
        assertEquals(PairingBootstrapRole.OPTICAL_INVITATION, result.first { it.transport == MeshTransport.OPTICAL_QR }.role)
        assertEquals(PairingBootstrapRole.ACOUSTIC_INVITATION, result.first { it.transport == MeshTransport.ULTRASONIC_PAIRING }.role)
        assertEquals(PairingBootstrapRole.PROXIMITY_EVIDENCE, result.first { it.transport == MeshTransport.UWB_RANGING }.role)
    }

    @Test fun unavailableOrUnmeasuredLinksAreNeverOffered() {
        val result = planner.plan(true, listOf(
            TransportHealth(MeshTransport.WIFI_HALOW, false, 0, 0, 0.0f, 0.3f),
            TransportHealth(MeshTransport.APRS_PACKET_RADIO, true, 100, 0, 0.95f, 0.3f)
        ))
        assertTrue(result.isEmpty())
    }
}
