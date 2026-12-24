package com.wavelink.pulsemesh

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Best-effort local IPv4 selection for call signaling. Prefers a Wi-Fi Direct interface or
 * the common 192.168.49.0/24 P2P range, then falls back to the first non-loopback IPv4 address.
 * The actual interface/address can vary by vendor; callers should treat this as advisory and
 * fall back to the observed peer address when a call fails.
 */
object LocalNetworkIp {
    fun first(): String? {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return null
        val fallback = mutableListOf<String>()
        for (networkInterface in interfaces) {
            val interfaceName = runCatching { networkInterface.name }.getOrDefault("")
            val addresses = runCatching { networkInterface.interfaceAddresses }.getOrDefault(emptyList())
            for (address in addresses) {
                val inet = address.address
                if (inet !is Inet4Address || inet.isLoopbackAddress) continue
                val candidate = inet.hostAddress ?: continue
                if (interfaceName.startsWith("p2p") || candidate.startsWith("192.168.49.")) {
                    return candidate
                }
                fallback.add(candidate)
            }
        }
        return fallback.firstOrNull()
    }
}
