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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import java.util.Locale

private val MeshNavy = Color(0xFF101D35)
private val MeshTeal = Color(0xFF27D7C0)
private val MeshBlue = Color(0xFF5B9CFF)

data class PeerUiItem(
    val deviceAddress: String,
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String,
    val rssi: Int
)

@Composable
fun MeshDashboardScreen(
    peers: List<PeerUiItem>,
    relayCacheMb: Double,
    onStartCall: (PeerUiItem) -> Unit,
    onSendMedia: (PeerUiItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val safeCacheMb = relayCacheMb.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("YOUR MESH", style = MaterialTheme.typography.labelLarge, color = MeshTeal)
        Text("Offline Wi-Fi Mesh", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MeshNavy)
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("RELAY STORAGE", style = MaterialTheme.typography.labelSmall, color = MeshTeal)
                Text(
                    "${String.format(Locale.ROOT, "%.1f", safeCacheMb)} MB  /  250 MB",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Color.White
                )
                Text("Live voice routing • up to 3 hops", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB8C8DD))
            }
        }
        Text("NEARBY DEVICES  •  ${peers.size}", style = MaterialTheme.typography.labelLarge, color = MeshBlue)
        if (peers.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF182943))
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("No nearby peers yet", style = MaterialTheme.typography.titleMedium, color = Color.White)
                    Text(
                        "Start device discovery to find Pulsemesh devices in range.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFB8C8DD)
                    )
                }
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                items(peers, key = { it.deviceAddress }) { peer ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF182943))
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp)
                        ) {
                            Text(
                                "${peer.name}  •  #${peer.shortIdHex}",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White
                            )
                            Text(
                                "Battery ${peer.batteryPercent.coerceIn(0, 100)}%   •   ${peer.roleLabel}   •   ${peer.rssi} dBm",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB8C8DD)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onStartCall(peer) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MeshTeal, contentColor = Color(0xFF06201E))
                                ) { Text("Voice call") }
                                Button(
                                    onClick = { onSendMedia(peer) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MeshBlue, contentColor = Color.White)
                                ) { Text("Send file") }
                            }
                        }
                    }
                }
            }
        }
    }
}
