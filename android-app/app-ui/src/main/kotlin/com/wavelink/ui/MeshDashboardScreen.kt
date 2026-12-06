package com.wavelink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale

data class PeerUiItem(
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String
)

@Composable
fun MeshDashboardScreen(
    peers: List<PeerUiItem>,
    relayCacheMb: Double,
    onStartCall: (PeerUiItem) -> Unit,
    onSendMedia: (PeerUiItem) -> Unit
) {
    val safeCacheMb = relayCacheMb.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Offline Wi-Fi Mesh",
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            text = "Relay Cache: ${String.format(Locale.ROOT, "%.1f", safeCacheMb)} / 250.0 MB • Live Voice Cap: 3 Hops",
            style = MaterialTheme.typography.bodyMedium
        )

        if (peers.isEmpty()) {
            Text(
                text = "No nearby peers discovered yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(peers, key = { it.shortIdHex }) { peer ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "${peer.name} (#${peer.shortIdHex})",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = "Battery: ${peer.batteryPercent.coerceIn(0, 100)}% • Role: ${peer.roleLabel}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onStartCall(peer) }) {
                                    Text("Wi-Fi Call")
                                }
                                Button(onClick = { onSendMedia(peer) }) {
                                    Text("Send Media")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
