package com.wavelink.pulsemesh

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.delay
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.absoluteValue
import kotlin.math.cos
import kotlin.math.sin

/** Compact peer model used by the discovery destination. */
data class PulsemeshPeerUiItem(
    val deviceAddress: String,
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String,
    val rssi: Int
)

/** Green radar sweep showing discovered peer positions by signal strength. */
@Composable
private fun RadarScreen(
    peers: List<PulsemeshPeerUiItem>,
    scanning: Boolean,
    modifier: Modifier = Modifier
) {
    var sweepAngle by remember { mutableFloatStateOf(0f) }
    if (scanning) {
        LaunchedEffect(Unit) {
            while (true) {
                delay(50)
                sweepAngle = (sweepAngle + 5f) % 360f
            }
        }
    }

    val centerDp = 120f
    val maxRadiusDp = 100f

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = if (scanning) "Scanning for nearby devices…" else "Nearby devices",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        Box(
            modifier = Modifier.size((maxRadiusDp * 2f + 20).dp),
            contentAlignment = Alignment.Center
        ) {
            // Outer radar ring
            Surface(
                color = Color(0xFF00FF00).copy(alpha = 0.15f),
                shape = CircleShape,
                modifier = Modifier.size((maxRadiusDp * 2f).dp)
            ) {
                // Inner range rings
                Surface(
                    color = Color(0xFF00FF00).copy(alpha = 0.08f),
                    shape = CircleShape,
                    modifier = Modifier.size((maxRadiusDp * 1.5f).dp)
                ) {
                    Surface(
                        color = Color(0xFF00FF00).copy(alpha = 0.05f),
                        shape = CircleShape,
                        modifier = Modifier.size((maxRadiusDp * 1.0f).dp)
                    ) {
                        Surface(
                            color = Color(0xFF00FF00).copy(alpha = 0.03f),
                            shape = CircleShape,
                            modifier = Modifier.size((maxRadiusDp * 0.5f).dp)
                        ) {
                            // Center point — this device
                            Surface(
                                color = Color(0xFFFFFFFF),
                                shape = CircleShape,
                                modifier = Modifier.size(10.dp)
                            ) {
                            }
                        }
                    }
                }
            }

            // Peer dots positioned by RSSI-based distance and stable angle
            peers.forEach { peer ->
                val rssiClamped = peer.rssi.coerceIn(-100, -30)
                val distanceFactor = 1f - ((rssiClamped + 100) / 70f)
                val radius = maxRadiusDp * distanceFactor * 0.85f

                val angleDeg = (peer.deviceAddress.hashCode().toFloat().absoluteValue % 360f)
                val angleRad = Math.toRadians(angleDeg.toDouble())

                val dotX = centerDp + radius * cos(angleRad).toFloat()
                val dotY = centerDp - radius * sin(angleRad).toFloat()

                // Estimate sweep proximity for glow effect
                val sweepDiff = Math.abs(sweepAngle - angleDeg).toFloat()
                val sweepProximity = if (sweepDiff > 180f) 360f - sweepDiff else sweepDiff
                val isHighlighted = sweepProximity < 15f

                Surface(
                    color = if (isHighlighted) Color(0xFFFFFF00) else Color(0xFF00FF00),
                    shape = CircleShape,
                    modifier = Modifier.size(10.dp)
                ) {
                }
            }
        }

        // Range legend
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "RSSI:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            (1..4).forEach { bar ->
                Surface(
                    color = Color(0xFF00FF00),
                    modifier = Modifier.size(6.dp, 6.dp)
                ) {
                }
            }
        }
    }
}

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
    var scanning by remember { mutableStateOf(false) }
    LaunchedEffect(scanning) {
        if (scanning) {
            delay(30000)
            scanning = false
        }
    }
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
                                Button({ scanning = true; onDiscover() }, Modifier.fillMaxWidth()) { Text("Scan Bluetooth devices") }
                                Button({ scanning = true; onDiscoverWifi() }, Modifier.fillMaxWidth()) { Text("Discover Wi-Fi Direct peers") }
                                if (wifiGroupOwnerAddress.isNotBlank()) Text("Connected group owner: " + wifiGroupOwnerAddress)
                                Text("Nearby Pulsemesh devices (" + discoveredPeers.size + ")", style = MaterialTheme.typography.titleMedium)
                                RadarScreen(
                                    peers = discoveredPeers,
                                    scanning = scanning,
                                    modifier = Modifier.fillMaxWidth().height(300.dp)
                                )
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
