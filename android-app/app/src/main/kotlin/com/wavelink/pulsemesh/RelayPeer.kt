package com.wavelink.pulsemesh

data class RelayPeer(
    val host: String,
    val port: Int
) {
    init {
        require(host.isNotBlank()) { "Relay host must not be blank" }
        require(port in 1..65535) { "Relay port must be between 1 and 65535" }
    }
}