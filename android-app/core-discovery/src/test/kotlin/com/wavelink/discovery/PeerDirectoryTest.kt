package com.wavelink.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PeerDirectoryTest {
    @Test
    fun observationsFromDifferentTransportsMergeIntoOnePeer() {
        val directory = PeerDirectory()
        directory.observeBle(
            DiscoveredPeer(7, "AA:BB:CC:DD:EE:FF", -48, 3, 82, 1_000L)
        )
        directory.observeEndpoint(
            7,
            PeerEndpoint(PeerTransport.LAN, "192.168.1.20", 48110),
            nowMs = 1_100L,
            displayName = "Phone"
        )

        val peer = directory.get(7)
        assertNotNull(peer)
        assertEquals(2, peer!!.endpoints.size)
        assertEquals("Phone", peer.displayName)
        assertEquals(1, directory.peers.value.size)
    }

    @Test
    fun stalePeersArePrunedAndLivePeerCanLoseOneTransport() {
        val directory = PeerDirectory(staleAfterMs = 100L)
        directory.observeEndpoint(9, PeerEndpoint(PeerTransport.LAN, "10.0.0.2", 48110), nowMs = 100L)
        directory.observeEndpoint(9, PeerEndpoint(PeerTransport.WIFI_DIRECT, "192.168.49.1", 48110), nowMs = 110L)

        directory.removeEndpoint(9, PeerTransport.LAN)
        assertEquals(1, directory.get(9)!!.endpoints.size)
        assertEquals(1, directory.pruneStale(nowMs = 211L))
        assertNull(directory.get(9))
    }
}
