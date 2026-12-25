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
 * Lifecycle-safe network observer. It reports transport changes without assuming that internet
 * validation is required for local Wi-Fi Direct/LAN traffic.
 */
class ConnectivityNetworkMonitor(context: Context) : AutoCloseable {
    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val _state = MutableStateFlow(ActiveNetworkSnapshot())
    val state: StateFlow<ActiveNetworkSnapshot> = _state.asStateFlow()
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
    }

    @Synchronized
    fun start() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            manager.registerNetworkCallback(request, callback)
            registered = true
            refresh()
        }
    }

    private fun refresh() {
        val network = manager.activeNetwork
        val caps = network?.let(manager::getNetworkCapabilities)
        if (caps == null) {
            _state.value = ActiveNetworkSnapshot()
            return
        }
        val transports = buildSet {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("wifi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("cellular")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("ethernet")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) add("bluetooth")
        }
        _state.value = ActiveNetworkSnapshot(
            available = true,
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            validatedInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            transports = transports
        )
    }

    override fun close() {
        if (registered) runCatching { manager.unregisterNetworkCallback(callback) }
        registered = false
    }
}
