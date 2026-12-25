package com.wavelink.pulsemesh

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ActiveNetworkSnapshot(
    val available: Boolean = false,
    val wifi: Boolean = false,
    val cellular: Boolean = false,
    val validatedInternet: Boolean = false,
    val metered: Boolean = true,
    val transports: Set<String> = emptySet()
)

/**
 * Observes all non-restricted networks, including local-only links that have no internet
 * capability. This distinction matters for offline Wi-Fi Direct and LAN transfers.
 */
class ConnectivityNetworkMonitor(context: Context) : AutoCloseable {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(ActiveNetworkSnapshot())
    val state: StateFlow<ActiveNetworkSnapshot> = _state.asStateFlow()
    private val networks = LinkedHashMap<Network, NetworkCapabilities>()
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            manager.getNetworkCapabilities(network)?.let { update(network, it) }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            update(network, capabilities)
        }

        override fun onLost(network: Network) {
            synchronized(networks) {
                networks.remove(network)
                publishSnapshot()
            }
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            // Builder requests INTERNET by default. Remove it without clearCapabilities(),
            // which is only available from API 30, so API 26-29 can observe local-only links.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .build()
        runCatching {
            manager.registerNetworkCallback(request, callback)
            registered = true
        }
    }

    private fun update(network: Network, capabilities: NetworkCapabilities) {
        synchronized(networks) {
            networks[network] = capabilities
            publishSnapshot()
        }
    }

    private fun publishSnapshot() {
        val all = networks.values
        val transports = buildSet {
            if (all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }) add("wifi")
            if (all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }) add("cellular")
            if (all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }) add("ethernet")
            if (all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) }) add("bluetooth")
        }
        _state.value = ActiveNetworkSnapshot(
            available = all.isNotEmpty(),
            wifi = all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) },
            cellular = all.any { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) },
            validatedInternet = all.any { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) },
            metered = all.isEmpty() || all.all { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) },
            transports = transports
        )
    }

    override fun close() {
        if (registered) runCatching { manager.unregisterNetworkCallback(callback) }
        registered = false
        synchronized(networks) {
            networks.clear()
            publishSnapshot()
        }
    }
}
