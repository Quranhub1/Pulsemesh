package com.wavelink.pulsemesh

import android.content.Context

/** Persists relay peers as `host:port` entries. IPv4/hostnames are supported; IPv6 literals are not. */
class RelayPeerStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    fun load(): List<RelayPeer> =
        preferences.getString(KEY_PEERS, null)
            .orEmpty()
            .split(';')
            .mapNotNull { entry ->
                val separator = entry.lastIndexOf(':')
                if (separator <= 0 || separator == entry.length - 1) return@mapNotNull null
                val host = entry.substring(0, separator).trim()
                val port = entry.substring(separator + 1).trim().toIntOrNull() ?: return@mapNotNull null
                runCatching { RelayPeer(host, port) }.getOrNull()
            }
            .distinct()

    fun save(peers: List<RelayPeer>) {
        preferences.edit()
            .putString(KEY_PEERS, peers.joinToString(";") { "${it.host}:${it.port}" })
            .commit()
    }

    private companion object {
        const val PREFERENCES_NAME = "pulsemesh_relay_peers_v1"
        const val KEY_PEERS = "peers"
    }
}