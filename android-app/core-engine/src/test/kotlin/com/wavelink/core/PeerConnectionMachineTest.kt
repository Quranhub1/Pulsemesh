package com.wavelink.core
import org.junit.Assert.*
import org.junit.Test
class PeerConnectionMachineTest {
 @Test fun authenticationRequiredBeforeTrusted(){val m=PeerConnectionMachine();m.discover("a","A");m.apply("a",PeerConnectionEvent.BeginConnection);m.apply("a",PeerConnectionEvent.TransportConnected);assertFalse(m.get("a")!!.isAuthenticated);m.apply("a",PeerConnectionEvent.BeginAuthentication);m.apply("a",PeerConnectionEvent.AuthenticationSucceeded);assertTrue(m.get("a")!!.isAuthenticated)}
 @Test fun invalidTransitionRejected(){val m=PeerConnectionMachine();val before=m.discover("a","A");val result=m.apply("a",PeerConnectionEvent.AuthenticationSucceeded);assertFalse(result.accepted);assertEquals(before,result.snapshot)}
 @Test fun peersIndependent(){val m=PeerConnectionMachine();m.discover("a","A");m.discover("b","B");m.apply("a",PeerConnectionEvent.BeginConnection);assertEquals(PeerConnectionState.CONNECTING,m.get("a")!!.state);assertEquals(PeerConnectionState.DISCOVERED,m.get("b")!!.state)}
 @Test fun failedPeerCanRetry(){val m=PeerConnectionMachine();m.discover("a","A");m.apply("a",PeerConnectionEvent.BeginConnection);m.apply("a",PeerConnectionEvent.Failed("offline"));m.apply("a",PeerConnectionEvent.DiscoveredAgain);assertTrue(m.apply("a",PeerConnectionEvent.BeginConnection).accepted)}
}