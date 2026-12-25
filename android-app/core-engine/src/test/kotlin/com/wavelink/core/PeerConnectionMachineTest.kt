package com.wavelink.core

import org.junit.Assert.*
import org.junit.Test

class PeerConnectionMachineTest {
    @Test
    fun authenticationIsRequiredBeforePeerIsTrusted() {
        val machine = PeerConnectionMachine()
        machine.discover("peer-a", "Phone A")

        assertTrue(machine.apply("peer-a", PeerConnectionEvent.BeginConnection).accepted)
        assertTrue(machine.apply("peer-a", PeerConnectionEvent.TransportConnected).accepted)
        assertFalse(machine.get("peer-a")!!.isAuthenticated)

        assertTrue(machine.apply("peer-a", PeerConnectionEvent.BeginAuthentication).accepted)
        assertTrue(machine.apply("peer-a", PeerConnectionEvent.AuthenticationSucceeded).accepted)
        assertTrue(machine.get("peer-a")!!.isAuthenticated)
    }

    @Test
    fun invalidTransitionsAreRejectedWithoutChangingState() {
        val machine = PeerConnectionMachine()
        val discovered = machine.discover("peer-a", "Phone A")

        val result = machine.apply("peer-a", PeerConnectionEvent.AuthenticationSucceeded)

        assertFalse(result.accepted)
        assertEquals(discovered, result.snapshot)
        assertEquals(PeerConnectionState.DISCOVERED, machine.get("peer-a")!!.state)
    }

    @Test
    fun peersHaveIndependentConnectionLifecycles() {
        val machine = PeerConnectionMachine()
        machine.discover("a", "A")
        machine.discover("b", "B")
        machine.apply("a", PeerConnectionEvent.BeginConnection)

        assertEquals(PeerConnectionState.CONNECTING, machine.get("a")!!.state)
        assertEquals(PeerConnectionState.DISCOVERED, machine.get("b")!!.state)
    }

    @Test
    fun failedPeerCanBeDiscoveredAndRetried() {
        val machine = PeerConnectionMachine()
        machine.discover("a", "A")
        machine.apply("a", PeerConnectionEvent.BeginConnection)
        machine.apply("a", PeerConnectionEvent.Failed("radio unavailable"))
        machine.apply("a", PeerConnectionEvent.DiscoveredAgain)

        assertEquals(PeerConnectionState.DISCOVERED, machine.get("a")!!.state)
        assertTrue(machine.apply("a", PeerConnectionEvent.BeginConnection).accepted)
    }
}
