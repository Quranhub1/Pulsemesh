package com.wavelink.pulsemesh

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Compact peer model used by the discovery destination. */
data class PulsemeshPeerUiItem(
    val deviceAddress: String,
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String,
    val rssi: Int
)

/** Top-level welcome flow and independent destinations for each Pulsemesh feature. */
private enum class PulsemeshPage(val title: String, val subtitle: String, val symbol: String) {
    DEVICES("Device discovery", "Find and connect to nearby devices", "⌁"),
    CALLS("Voice calls", "Secure peer-to-peer conversations", "☎"),
    TRUSTED("Trusted devices", "Manage verified peer identities", "✓"),
    SHARING("File sharing", "Select, receive and securely send files", "⇧"),
    PORTAL("Browser portal", "Share files on your local network", "⌘"),
    RELAY("Relay network", "Store, forward and inspect mesh traffic", "◈"),
    MESSAGES("Mesh messages", "Broadcast encrypted messages", "✉"),
    SETTINGS("Settings & identity", "Device identity and application status", "⚙")
}

@Composable
fun PulsemeshNavigation(
    status: String, identityFingerprint: String, wifiStatus: String, wifiGroupOwnerAddress: String,
    isWifiGroupOwner: Boolean, callStatus: String, incomingCall: com.wavelink.voice.IncomingCall?,
    transferStatus: String, receivedCount: Int, receiverActive: Boolean,
    wifiPeers: List<android.net.wifi.p2p.WifiP2pDevice>, discoveredPeers: List<PulsemeshPeerUiItem>,
    trustedPeers: List<Pair<String, String>>, selectedFingerprint: String,
    trustedLabelInput: String, trustedFingerprintInput: String, relayRunning: Boolean,
    relayStatus: String, relayCacheMb: Double, relayMetrics: String, relayPeers: List<RelayPeer>,
    relayPeerInput: String, portalRunning: Boolean, portalAddress: String,
    messageKeyInput: String, messageInput: String,
    onDiscover: () -> Unit, onDiscoverWifi: () -> Unit,
    onConnectWifi: (android.net.wifi.p2p.WifiP2pDevice) -> Unit,
    onTrustLabelChange: (String) -> Unit, onTrustFingerprintChange: (String) -> Unit,
    onTrust: () -> Unit, onSelectTrusted: (String) -> Unit, onForgetTrusted: (String) -> Unit,
    onForgetSelected: () -> Unit, onPickFiles: () -> Unit, onStartReceiver: () -> Unit,
    onStopReceiver: () -> Unit, onSendFiles: () -> Unit, onTogglePortal: () -> Unit,
    onToggleRelay: () -> Unit, onRelayPeerChange: (String) -> Unit, onAddRelayPeer: () -> Unit,
    onRemoveRelayPeer: (RelayPeer) -> Unit, onMessageKeyChange: (String) -> Unit,
    onMessageChange: (String) -> Unit, onBroadcast: () -> Unit, onCall: () -> Unit,
    onAcceptCall: (com.wavelink.voice.IncomingCall) -> Unit,
    onDeclineCall: (com.wavelink.voice.IncomingCall) -> Unit
) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf("welcome") }
    BackHandler(enabled = page != "welcome") { page = if (page == "home") "welcome" else "home" }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (page == "welcome") {
                Spacer(Modifier.weight(1f))
                Image(painterResource(R.drawable.pulsemesh_logo), "Pulsemesh logo",
                    Modifier.size(156.dp).align(Alignment.CenterHorizontally))
                Text("PULSEMESH", style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold, color = Color.White,
                    modifier = Modifier.align(Alignment.CenterHorizontally))
                Text("Connect. Share. Stay in sync.", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(Modifier.height(18.dp))
                Card(Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF102A43))) {
                    Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Developed by", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("JOES TECHNOLOGIES UGANDA ↗", color = Color(0xFF65E7D2),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://joestechnologies.linkpc.net/"))) })
                        Text("Tap to enter Pulsemesh", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Button({ page = "home" }, Modifier.fillMaxWidth()) { Text("Enter Pulsemesh") }
                Spacer(Modifier.weight(1f))
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ page = if (page == "home") "welcome" else "home" }) {
                        Text(if (page == "home") "‹ Welcome" else "‹ Home")
                    }
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (page == "home") "PULSEMESH" else PulsemeshPage.valueOf(page.uppercase()).title,
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(if (page == "home") "Connect. Share. Stay in sync." else PulsemeshPage.valueOf(page.uppercase()).subtitle,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (page == "home") {
                    Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Explore Pulsemesh", style = MaterialTheme.typography.titleMedium)
                        val entries = PulsemeshPage.values().toList()
                        entries.chunked(2).forEach { pair ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                pair.forEach { item ->
                                    Card(Modifier.weight(1f).clickable { page = item.name.lowercase() },
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(item.symbol, color = Color(0xFF65E7D2), style = MaterialTheme.typography.headlineMedium)
                                            Text(item.title, fontWeight = FontWeight.SemiBold)
                                            Text(item.subtitle, style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant, minLines = 2)
                                        }
                                    }
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TextButton({ page = "devices" }) { Text("Devices") }
                        TextButton({ page = "sharing" }) { Text("Share") }
                        TextButton({ page = "calls" }) { Text("Calls") }
                        TextButton({ page = "settings" }) { Text("Settings") }
                    }
                } else {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        when (page) {
                            "devices" -> {
                                Text(wifiStatus)
                                Button(onDiscover, Modifier.fillMaxWidth()) { Text("Scan Bluetooth devices") }
                                Button(onDiscoverWifi, Modifier.fillMaxWidth()) { Text("Discover Wi-Fi Direct peers") }
                                if (wifiGroupOwnerAddress.isNotBlank()) Text("Connected group owner: " + wifiGroupOwnerAddress)
                                Text("Nearby Pulsemesh devices (" + discoveredPeers.size + ")", style = MaterialTheme.typography.titleMedium)
                                PeerRadar(peers = discoveredPeers + wifiPeers.filterNot { wifi ->
                                    discoveredPeers.any { it.deviceAddress.equals(wifi.deviceAddress, ignoreCase = true) }
                                }.map { wifi ->
                                    PulsemeshPeerUiItem(wifi.deviceAddress, wifi.deviceName.ifBlank { "Wi-Fi Direct peer" },
                                        "wifi", -1, "Wi-Fi Direct", -65)
                                })
                                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                        Text("Relay storage", color = Color(0xFF65E7D2))
                                        Text("%.1f MB / 250 MB".format(Locale.ROOT, relayCacheMb),
                                            style = MaterialTheme.typography.titleLarge)
                                    }
                                }
                                discoveredPeers.forEach { peer ->
                                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(peer.name + " • #" + peer.shortIdHex, fontWeight = FontWeight.SemiBold)
                                            Text("Battery " + peer.batteryPercent + "% • " + peer.roleLabel + " • " + peer.rssi + " dBm",
                                                style = MaterialTheme.typography.bodySmall)
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(onClick = onCall) { Text("Voice call") }
                                                Button(onClick = onSendFiles) { Text("Send file") }
                                            }
                                        }
                                    }
                                }
                                if (discoveredPeers.isEmpty()) Text("No nearby peers yet. Start Bluetooth discovery to find devices.")
                                wifiPeers.forEach { peer ->
                                    Button({ onConnectWifi(peer) }, Modifier.fillMaxWidth()) {
                                        Text("Connect to " + peer.deviceName.ifBlank { peer.deviceAddress })
                                    }
                                }
                            }
                            "calls" -> {
                                Text(callStatus)
                                Text("Wi-Fi Direct: " + if (wifiGroupOwnerAddress.isBlank()) "not connected" else wifiGroupOwnerAddress)
                                Button(onCall, Modifier.fillMaxWidth(),
                                    enabled = !isWifiGroupOwner && wifiGroupOwnerAddress.isNotBlank() && selectedFingerprint.isNotBlank()) {
                                    Text("Start secure voice call")
                                }
                                incomingCall?.let { incoming ->
                                    Text("Incoming call from " + incoming.senderIp + ":" + incoming.senderUdpPort)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button({ onAcceptCall(incoming) }) { Text("Accept") }
                                        TextButton({ onDeclineCall(incoming) }) { Text("Decline") }
                                    }
                                } ?: Text("No incoming call", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            "trusted" -> {
                                Text("Verify a peer's SHA-256 fingerprint out of band before trusting it.")
                                OutlinedTextField(trustedLabelInput, onTrustLabelChange, label = { Text("Device label") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                                OutlinedTextField(trustedFingerprintInput, onTrustFingerprintChange, label = { Text("SHA-256 fingerprint") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                                Button(onTrust, Modifier.fillMaxWidth(),
                                    enabled = trustedFingerprintInput.matches(Regex("(?i)^[0-9a-f]{64}$")) && trustedLabelInput.isNotBlank()) {
                                    Text("Trust verified fingerprint")
                                }
                                Text("Trusted devices (" + trustedPeers.size + ")", style = MaterialTheme.typography.titleMedium)
                                trustedPeers.forEach { entry ->
                                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(entry.second, fontWeight = FontWeight.SemiBold)
                                                Text(entry.first, style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            TextButton({ onSelectTrusted(entry.first) }) {
                                                Text(if (selectedFingerprint == entry.first) "Selected" else "Select")
                                            }
                                            TextButton({ onForgetTrusted(entry.first) }) { Text("Forget") }
                                        }
                                    }
                                }
                                Button(onForgetSelected, enabled = selectedFingerprint.isNotBlank()) { Text("Forget selected device") }
                            }
                            "sharing" -> {
                                Text(transferStatus)
                                Button(onPickFiles, Modifier.fillMaxWidth()) { Text("Choose files to share") }
                                Text("Received files: " + receivedCount)
                                if (isWifiGroupOwner) {
                                    Button(onStartReceiver, Modifier.fillMaxWidth(), enabled = !receiverActive) { Text("Start secure receiver") }
                                    Button(onStopReceiver, Modifier.fillMaxWidth(), enabled = receiverActive) { Text("Stop secure receiver") }
                                } else {
                                    Button(onSendFiles, Modifier.fillMaxWidth(),
                                        enabled = wifiGroupOwnerAddress.isNotBlank() && selectedFingerprint.isNotBlank()) {
                                        Text("Secure-send latest shared file")
                                    }
                                }
                                Text("Files are encrypted in local storage before transfer.")
                            }
                            "portal" -> {
                                Text(if (portalRunning) "Browser portal is running" else "Browser portal is stopped")
                                Button(onTogglePortal, Modifier.fillMaxWidth()) {
                                    Text(if (portalRunning) "Stop browser portal" else "Start secure browser portal")
                                }
                                if (portalAddress.isNotBlank()) Text("Open on another device:\n" + portalAddress)
                                Text("The portal uses TLS and a private access token. Share its address only with trusted devices.")
                            }
                            "relay" -> {
                                Text(relayStatus)
                                Button(onToggleRelay, Modifier.fillMaxWidth()) { Text(if (relayRunning) "Stop relay node" else "Start relay node") }
                                Text("Relay cache: " + "%.1f MB".format(Locale.ROOT, relayCacheMb))
                                Text(relayMetrics)
                                OutlinedTextField(relayPeerInput, onRelayPeerChange, label = { Text("Relay host:port") },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                                Button(onAddRelayPeer) { Text("Add relay peer") }
                                relayPeers.forEach { peer ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(peer.host + ":" + peer.port, modifier = Modifier.weight(1f))
                                        TextButton({ onRemoveRelayPeer(peer) }) { Text("Remove") }
                                    }
                                }
                            }
                            "messages" -> {
                                Text("Messages require an active relay and a matching 32-byte shared key.")
                                OutlinedTextField(messageKeyInput, onMessageKeyChange, label = { Text("Shared message key (base64)") },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                                OutlinedTextField(messageInput, onMessageChange, label = { Text("Message to broadcast") },
                                    modifier = Modifier.fillMaxWidth())
                                Button(onBroadcast, Modifier.fillMaxWidth(), enabled = relayRunning && messageInput.isNotBlank()) {
                                    Text("Broadcast encrypted message")
                                }
                            }
                            "settings" -> {
                                Text("Device identity fingerprint", style = MaterialTheme.typography.titleMedium)
                                Text(identityFingerprint)
                                Text("Keep this fingerprint private until you intentionally verify it with a peer.")
                                Text("Application status", style = MaterialTheme.typography.titleMedium)
                                Text(status)
                                Text("Network status: " + wifiStatus)
                                Text("Transfer status: " + transferStatus)
                                Text("Relay status: " + relayStatus)
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun PeerRadar(peers: List<PulsemeshPeerUiItem>) {
    val transition = rememberInfiniteTransition(label = "peer-radar")
    val sweep by transition.animateFloat(0f, 360f, infiniteRepeatable(tween(3200), RepeatMode.Restart), label = "radar-sweep")
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF071B2C))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("LIVE PEER RADAR", color = Color(0xFF65E7D2), style = MaterialTheme.typography.labelLarge)
                Text(peers.size.toString() + " detected", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Canvas(Modifier.fillMaxWidth().height(218.dp)) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = minOf(size.width * 0.39f, size.height * 0.43f)
                val ring = Color(0xFF1D6470)
                listOf(0.25f, 0.5f, 0.75f, 1f).forEach { drawCircle(ring, radius * it, center, style = Stroke(1.dp.toPx())) }
                drawLine(ring, Offset(center.x - radius, center.y), Offset(center.x + radius, center.y), 1.dp.toPx())
                drawLine(ring, Offset(center.x, center.y - radius), Offset(center.x, center.y + radius), 1.dp.toPx())
                val radians = Math.toRadians((sweep - 90f).toDouble())
                val end = Offset(center.x + kotlin.math.cos(radians).toFloat() * radius, center.y + kotlin.math.sin(radians).toFloat() * radius)
                drawLine(Color(0xFF42E6C2), center, end, 2.dp.toPx(), cap = StrokeCap.Round)
                peers.forEachIndexed { index, peer ->
                    val angle = Math.toRadians((index * 137.5 - 90.0).toDouble())
                    val strength = ((peer.rssi + 100f) / 65f).coerceIn(0f, 1f)
                    val distance = radius * (0.88f - strength * 0.55f)
                    val point = Offset(center.x + kotlin.math.cos(angle).toFloat() * distance, center.y + kotlin.math.sin(angle).toFloat() * distance)
                    drawLine(Color(0xFF65E7D2).copy(alpha = 0.4f), center, point, 1.dp.toPx())
                    drawCircle(Color(0xFF65E7D2).copy(alpha = 0.18f), 10.dp.toPx(), point)
                    drawCircle(Color(0xFF65E7D2), 4.dp.toPx(), point)
                }
                drawCircle(Color(0xFFFFC66D), 4.dp.toPx(), center)
            }
            Text(if (peers.isEmpty()) "Scanning area • no Pulsemesh BLE peers detected yet" else "Approximate proximity: stronger signal appears nearer the centre.", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
