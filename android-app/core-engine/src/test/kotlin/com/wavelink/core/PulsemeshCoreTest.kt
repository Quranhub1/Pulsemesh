package com.wavelink.core
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
class PulsemeshCoreTest {
 @Test fun connectsAndAuthenticatesInOrder()=runBlocking {
  val t=FakeTransport();val a=FakeAuth();val c=PulsemeshCore(t,a);c.onPeerDiscovered("p","Phone")
  assertTrue(c.connectAndAuthenticate("p") is CoreConnectionResult.Connected);assertEquals(PeerConnectionState.TRUSTED,c.peers.get("p")!!.state);assertEquals(listOf("connect","authenticate"),t.operations+a.operations)
 }
 @Test fun authFailureNeverTrusted()=runBlocking {
  val t=FakeTransport();val c=PulsemeshCore(t,FakeAuth(true));c.onPeerDiscovered("p","Phone")
  assertTrue(c.connectAndAuthenticate("p") is CoreConnectionResult.Rejected);assertEquals(PeerConnectionState.FAILED,c.peers.get("p")!!.state);assertEquals(listOf("connect","disconnect"),t.operations)
 }
 private class FakeTransport:PeerTransport {val operations=mutableListOf<String>();override suspend fun connect(peerId:String){operations+="connect"};override suspend fun disconnect(peerId:String){operations+="disconnect"}}
 private class FakeAuth(private val fail:Boolean=false):PeerAuthenticator {val operations=mutableListOf<String>();override suspend fun authenticate(peerId:String){operations+="authenticate";if(fail)error("handshake rejected")}}
}