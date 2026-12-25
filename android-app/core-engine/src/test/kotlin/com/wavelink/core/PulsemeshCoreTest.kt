package com.wavelink.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PulsemeshCoreTest {
    @Test
    fun transportMustConnectAndAuthenticateBeforeTrusted() = runBlocking {
        val transport = FakeTransport()
        val auth = FakeAuthenticator()
        val core = PulsemeshCore(transport, auth)
        core.onPeerDiscovered("peer-1", "Phone")

        val result = core.connectAndAuthenticate("peer-1")

        assertTrue(result is CoreConnectionResult.Connected)
        assertEquals(PeerConnectionState.TRUSTED, core.peers.get("peer-1")!!.state)
        assertEquals(listOf("connect", "authenticate"), transport.operations + auth.operations)
    }

    @Test
    fun failedAuthenticationNeverLeavesPeerTrusted() = runBlocking {
        val transport = FakeTransport()
        val core = PulsemeshCore(transport, FakeAuthenticator(fail = true))
        core.onPeerDiscovered("peer-1", "Phone")

        val result = core.connectAndAuthenticate("peer-1")

        assertTrue(result is CoreConnectionResult.Rejected)
        assertEquals(PeerConnectionState.FAILED, core.peers.get("peer-1")!!.state)
        assertEquals(listOf("connect", "disconnect"), transport.operations)
    }

    private class FakeTransport : PeerTransport {
        val operations = mutableListOf<String>()
        override suspend fun connect(peerId: String) { operations += "connect" }
        override suspend fun disconnect(peerId: String) { operations += "disconnect" }
    }

    private class FakeAuthenticator(
        private val fail: Boolean = false
    ) : PeerAuthenticator {
        val operations = mutableListOf<String>()
        override suspend fun authenticate(peerId: String) {
            operations += "authenticate"
            if (fail) error("handshake rejected")
        }
    }
}
