package com.wavelink.pulsemesh

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import com.wavelink.protocol.RelayMessenger
import com.wavelink.protocol.RelayMetricsSnapshot
import com.wavelink.protocol.RelayNode

data class ReceivedMessage(
    val text: String,
    val senderShortId: Int,
    val receivedAtMs: Long
)

/**
 * Process-wide state for the foreground relay service. The UI renders these values; the
 * service owns the node/messenger and updates them from its dispatcher.
 */
object RelayRuntime {
    val receivedMessages = mutableStateListOf<ReceivedMessage>()
    var running by mutableStateOf(false)
    var status by mutableStateOf("Relay service stopped")
    var cacheMb by mutableStateOf(0.0)
    var messenger by mutableStateOf<RelayMessenger?>(null)
    var node: RelayNode? = null
    var key: ByteArray? = null
    var metricsSnapshot by mutableStateOf(RelayMetricsSnapshot())
}