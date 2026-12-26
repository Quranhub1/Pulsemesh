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
import java.io.File
import kotlin.math.absoluteValue
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/** Compact peer model used by the discovery destination. */
data class PulsemeshPeerUiItem(
    val deviceAddress: String,
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String,
    val rssi: Int
)

/** Green radar sweep with correctly positioned peer markers and a visible sweep line. */
@Composable
private fun RadarScreen(
    peers: List<PulsemeshPeerUiItem>,
    scanning: Boolean,
    modifier: Modifier = Modifier
) {
    var sweepAngle by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(scanning) {
        if (scanning) {
            while (true) {
                delay(32)
                sweepAngle = (sweepAngle + 3.5f) % 360f
            }
        }
    }

    val radarGreen = Color(0xFF39F58A)
    val radarMuted = Color(0xFF39F58A).copy(alpha = 0.24f)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = if (scanning) "SCANNING • ${peers.size} PEER(S)" else "RADAR • ${peers.size} PEER(S)",
            style = MaterialTheme.typography.labelLarge,
            color = radarGreen
        )
        androidx.compose.foundation.Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(224.dp)
        ) {
            val centerX = size.width / 2f
            val centerY = size.height / 2f
            val radius = (size.minDimension / 2f) - 12.dp.toPx()

            // Four concentric range rings and cardinal guides.
            for (ring in 1..4) {
                drawCircle(
                    color = if (ring == 4) radarGreen.copy(alpha = 0.75f) else radarMuted,
                    radius = radius * ring / 4f,
                    center = androidx.compose.ui.geometry.Offset(centerX, centerY),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(
                        width = if (ring == 4) 1.8.dp.toPx() else 1.dp.toPx()
                    )
                )
            }
            drawLine(radarMuted, androidx.compose.ui.geometry.Offset(centerX - radius, centerY),
                androidx.compose.ui.geometry.Offset(centerX + radius, centerY), 1.dp.toPx())
            drawLine(radarMuted, androidx.compose.ui.geometry.Offset(centerX, centerY - radius),
                androidx.compose.ui.geometry.Offset(centerX, centerY + radius), 1.dp.toPx())

            // Rotating sweep beam and a soft trailing sector.
            if (scanning) {
                drawArc(
                    color = radarGreen.copy(alpha = 0.12f),
                    startAngle = sweepAngle - 42f,
                    sweepAngle = 42f,
                    useCenter = true,
                    topLeft = androidx.compose.ui.geometry.Offset(centerX - radius, centerY - radius),
                    size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f)
                )
                val radians = Math.toRadians(sweepAngle.toDouble())
                val end = androidx.compose.ui.geometry.Offset(
                    centerX + radius * kotlin.math.cos(radians).toFloat(),
                    centerY + radius * kotlin.math.sin(radians).toFloat()
                )
                drawLine(radarGreen.copy(alpha = 0.95f),
                    androidx.compose.ui.geometry.Offset(centerX, centerY), end, 2.dp.toPx())
            }

            // RSSI is only a rough proximity indicator, not a physical distance.
            peers.forEach { peer ->
                val safeRssi = peer.rssi.coerceIn(-100, -30)
                val proximity = (safeRssi + 100) / 70f
                val peerRadius = radius * (0.88f - proximity * 0.68f)
                val angle = Math.toRadians(
                    Math.floorMod(peer.deviceAddress.hashCode(), 360).toDouble()
                )
                val point = androidx.compose.ui.geometry.Offset(
                    centerX + peerRadius * kotlin.math.cos(angle).toFloat(),
                    centerY + peerRadius * kotlin.math.sin(angle).toFloat()
                )
                val delta = kotlin.math.abs(((sweepAngle - Math.toDegrees(angle).toFloat() + 540f) % 360f) - 180f)
                val highlighted = scanning && delta < 13f
                if (highlighted) {
                    drawCircle(radarGreen.copy(alpha = 0.25f), 11.dp.toPx(), point)
                }
                drawCircle(
                    color = if (highlighted) Color(0xFFFFE66D) else radarGreen,
                    radius = if (highlighted) 5.5.dp.toPx() else 4.5.dp.toPx(),
                    center = point
                )
            }
            // Local device marker.
            drawCircle(Color.White, 5.dp.toPx(), androidx.compose.ui.geometry.Offset(centerX, centerY))
            drawCircle(radarGreen, 8.dp.toPx(), androidx.compose.ui.geometry.Offset(centerX, centerY),
                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx()))
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("WEAK", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("SIGNAL STRENGTH • ESTIMATED", style = MaterialTheme.typography.labelSmall, color = radarGreen)
            Text("STRONG", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    MESSAGES("Mesh messages", "Broadcast encrypted messages", "✉"),
    SETTINGS("Settings & identity", "Device identity and application status", "⚙")
}

@Composable
fun PulsemeshNavigation(
    status: String, identityFingerprint: String, deviceName: String,
    pendingPairingRequest: IncomingPairingRequest?, pairingStatus: String,
    onStartShakePairing: () -> Unit, shakePairingArmed: Boolean, shakePairingStatus: String,
    wifiStatus: String, wifiGroupOwnerAddress: String,
    isWifiGroupOwner: Boolean, callStatus: String, callActive: Boolean, speakerphone: Boolean, callVolumePercent: Int, onToggleSpeakerphone: () -> Unit, onCallVolumeChange: (Int) -> Unit, callQualityStatus: String, incomingCall: com.wavelink.voice.IncomingCall?, callHistory: List<CallHistoryEntry>, onEndCall: () -> Unit,
    transferStatus: String, transferItems: List<TransferSession.FileProgress>, onCancelTransfer: (String) -> Unit, onRetryTransfer: (String) -> Unit, receivedCount: Int, receiverActive: Boolean,
    wifiPeers: List<android.net.wifi.p2p.WifiP2pDevice>, selectedCallPeerAddress: String, selectedCallPeerName: String,
    callPeers: List<DiscoveredCallPeer>, selectedCallPeerFingerprint: String, onSelectDiscoveredCallPeer: (String) -> Unit,
    discoveredPeers: List<PulsemeshPeerUiItem>,
    trustedPeers: List<Pair<String, String>>, selectedFingerprint: String,
    trustedLabelInput: String, trustedFingerprintInput: String, relayRunning: Boolean,
    relayStatus: String, relayCacheMb: Double, relayMetrics: String, relayPeers: List<RelayPeer>,
    relayPeerInput: String, portalRunning: Boolean, portalAddress: String, wifiPairingQr: String, onHostWifiDirect: () -> Unit, onScanPortal: () -> Unit,
    messageKeyInput: String, messageInput: String, receivedMessages: List<ReceivedMessage>,
    onDiscover: () -> Unit, onDiscoverWifi: () -> Unit,
    onConnectWifi: (android.net.wifi.p2p.WifiP2pDevice) -> Unit,
    onDeviceNameChange: (String) -> Unit, onSaveDeviceName: () -> Unit,
    onPairDiscoveredPeer: (DiscoveredCallPeer) -> Unit, onRespondPairing: (Boolean) -> Unit,
    onTrustLabelChange: (String) -> Unit, onTrustFingerprintChange: (String) -> Unit,
    onTrust: () -> Unit, onSelectTrusted: (String) -> Unit, onForgetTrusted: (String) -> Unit,
    onForgetSelected: () -> Unit, onPickFiles: () -> Unit, onStartReceiver: () -> Unit,
    onStopReceiver: () -> Unit, onSendFiles: () -> Unit, onTogglePortal: () -> Unit,
    onToggleRelay: () -> Unit, onRelayPeerChange: (String) -> Unit, onAddRelayPeer: () -> Unit,
    onRemoveRelayPeer: (RelayPeer) -> Unit, onMessageKeyChange: (String) -> Unit,
    onCopyMessageKey: () -> Unit, onCopyIdentityFingerprint: () -> Unit,
    onMessageChange: (String) -> Unit, onBroadcast: () -> Unit, localSharedFiles: List<File>, onRefreshLocalFiles: () -> Unit, onOpenLocalFile: (File) -> Unit, onDeleteLocalFile: (File) -> Unit, themeMode: String, onThemeModeChange: (String) -> Unit, onSelectCallPeer: (android.net.wifi.p2p.WifiP2pDevice) -> Unit, onCall: () -> Unit,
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
                pendingPairingRequest?.let { request ->
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF174C50))) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Device trust request", fontWeight = FontWeight.Bold)
                            Text(request.deviceName + " wants to add this device to its trusted devices.")
                            Text("SHA-256: " + request.fingerprint, style = MaterialTheme.typography.labelSmall)
                            Text("From " + request.host + ". Approve only if you recognize this device.", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button({ onRespondPairing(true) }) { Text("Confirm") }
                                TextButton({ onRespondPairing(false) }) { Text("Reject") }
                            }
                        }
                    }
                }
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
                        val currentPage = PulsemeshPage.values().firstOrNull { it.name.equals(page, ignoreCase = true) }
                    Text(if (page == "home") "PULSEMESH" else currentPage?.title ?: "PULSEMESH",
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text(if (page == "home") "Connect. Share. Stay in sync." else currentPage?.subtitle ?: "Connect. Share. Stay in sync.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                pendingPairingRequest?.let { request ->
                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF174C50))) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Device trust request", fontWeight = FontWeight.Bold)
                            Text(request.deviceName + " wants to add this device to its trusted devices.")
                            Text("SHA-256: " + request.fingerprint, style = MaterialTheme.typography.labelSmall)
                            Text("From " + request.host + ". Approve only if you recognize this device.", style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button({ onRespondPairing(true) }) { Text("Confirm") }
                                TextButton({ onRespondPairing(false) }) { Text("Reject") }
                            }
                        }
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
                                    Card(Modifier.weight(1f).clickable {
                                        page = item.name.lowercase()
                                        if (item == PulsemeshPage.MESSAGES && !relayRunning) onToggleRelay()
                                    },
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
                                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Button({ scanning = true; onDiscover() }, Modifier.fillMaxWidth()) { Text("Scan Bluetooth devices") }
                                Button({ scanning = true; onDiscoverWifi() }, Modifier.fillMaxWidth()) { Text("Discover Wi-Fi Direct peers") }
                                Button(onHostWifiDirect, Modifier.fillMaxWidth()) { Text("Create Wi-Fi Direct group & show QR") }
                                Button(onScanPortal, Modifier.fillMaxWidth()) { Text("📷 Scan QR to connect this device") }
                                if (wifiPairingQr.isNotBlank()) {
                                    Text("Host pairing code — scan it from the second device:")
                                    PortalQrCode(wifiPairingQr)
                                    Text("The QR contains the temporary Wi-Fi Direct passphrase and portal access token. Share it only with the intended device.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (wifiGroupOwnerAddress.isNotBlank()) Text("Connected group owner: " + wifiGroupOwnerAddress)
                                Text("Nearby Pulsemesh devices (" + discoveredPeers.size + ")", style = MaterialTheme.typography.titleMedium)
                                Text("BLE discovery shows nearby advertisements; connect through Wi-Fi Direct below and verify the peer before calling or sending.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                RadarScreen(
                                    peers = discoveredPeers,
                                    scanning = scanning,
                                    modifier = Modifier.fillMaxWidth().height(300.dp)
                                )
                                discoveredPeers.forEach { peer ->
                                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(peer.name + " • #" + peer.shortIdHex, fontWeight = FontWeight.SemiBold)
                                            Text("Battery " + peer.batteryPercent + "% • " + peer.roleLabel + " • " + peer.rssi + " dBm",
                                                style = MaterialTheme.typography.bodySmall)
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button(onClick = { onCall(); page = "calls" }) { Text("Voice call") }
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
                                if (callActive && incomingCall == null &&
                                    (callStatus.startsWith("In call with") || callStatus.startsWith("Calling"))) {
                                    Card(
                                        Modifier.fillMaxWidth(),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF123B35))
                                    ) {
                                        Column(
                                            Modifier.fillMaxWidth().padding(20.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Text("●", color = Color(0xFF27D7C0), style = MaterialTheme.typography.displayMedium)
                                            Text(
                                                if (callStatus.startsWith("In call with")) "CALL CONNECTED" else "CONNECTING SECURE CALL",
                                                style = MaterialTheme.typography.titleLarge,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFF65E7D2)
                                            )
                                            Text(callStatus, style = MaterialTheme.typography.titleMedium)
                                            Text("Encrypted peer-to-peer audio", style = MaterialTheme.typography.bodySmall)
                                            if (callStatus.startsWith("In call with")) {
                                                Row(
                                                    Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Button(onToggleSpeakerphone, Modifier.weight(1f)) {
                                                        Text(if (speakerphone) "Speaker on" else "Speaker off")
                                                    }
                                                    Text(if (speakerphone) "Loudspeaker" else "Earpiece / Bluetooth",
                                                        style = MaterialTheme.typography.bodySmall)
                                                }
                                                Row(
                                                    Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween
                                                ) {
                                                    Text("Call volume", style = MaterialTheme.typography.bodyMedium)
                                                    Text("$callVolumePercent%", style = MaterialTheme.typography.labelLarge)
                                                }
                                                Slider(
                                                    value = callVolumePercent.toFloat(),
                                                    onValueChange = { onCallVolumeChange(it.roundToInt()) },
                                                    valueRange = 0f..100f,
                                                    modifier = Modifier.fillMaxWidth()
                                                )
                                            }
                                            if (callQualityStatus.isNotBlank()) {
                                                Text(callQualityStatus, style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            Button(onEndCall, Modifier.fillMaxWidth(),
                                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB3261E))) {
                                                Text("End call")
                                            }
                                        }
                                    }
                                }
                                Text(callStatus)
                                if (callQualityStatus.isNotBlank()) {
                                    Text(
                                        callQualityStatus,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Button(onDiscoverWifi, Modifier.fillMaxWidth()) { Text("Refresh nearby Wi-Fi Direct devices") }
                                Text("Available secure-call devices (" + callPeers.size + ")", style = MaterialTheme.typography.titleMedium)
                                Text("Select a discovered device. Only devices whose fingerprints you have verified and trusted can be called.",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (callPeers.isEmpty()) {
                                    Text("No call peers discovered yet. Keep Pulsemesh open on both devices on the same Wi-Fi Direct or local network.")
                                } else {
                                    callPeers.forEach { peer ->
                                        val trusted = trustedPeers.any { it.first.equals(peer.fingerprint, ignoreCase = true) }
                                        Card(colors = CardDefaults.cardColors(containerColor = if (selectedCallPeerFingerprint.equals(peer.fingerprint, true)) Color(0xFF174C50) else Color(0xFF122743))) {
                                            Row(Modifier.fillMaxWidth().clickable { onSelectDiscoveredCallPeer(peer.fingerprint) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(trustedPeers.firstOrNull { it.first.equals(peer.fingerprint, true) }?.second ?: peer.label, fontWeight = FontWeight.SemiBold)
                                                    Text(peer.host + ":" + peer.signalPort, style = MaterialTheme.typography.bodySmall)
                                                    Text(if (trusted) "Verified device" else "Not trusted — verify fingerprint first",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = if (trusted) Color(0xFF65E7D2) else MaterialTheme.colorScheme.error)
                                                    Text(peer.fingerprint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Text(if (selectedCallPeerFingerprint.equals(peer.fingerprint, true)) "Selected" else "Select")
                                            }
                                        }
                                    }
                                }
                                val selectedPeer = callPeers.firstOrNull { it.fingerprint.equals(selectedCallPeerFingerprint, true) }
                                val selectedTrusted = selectedPeer != null && trustedPeers.any { it.first.equals(selectedPeer.fingerprint, true) }
                                Button(onCall, Modifier.fillMaxWidth(), enabled = selectedPeer != null && selectedTrusted) {
                                    Text("Start secure voice call")
                                }
                                incomingCall?.let { incoming ->
                                    Card(
                                        Modifier.fillMaxWidth(),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF123B35))
                                    ) {
                                        Column(Modifier.fillMaxWidth().padding(16.dp),
                                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Text("INCOMING SECURE CALL", color = Color(0xFF65E7D2),
                                                fontWeight = FontWeight.Bold)
                                            Text("From " + incoming.senderIp + ":" + incoming.senderUdpPort)
                                            Text("Pulsemesh needs microphone access to establish two-way audio.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Button({ onAcceptCall(incoming) }) { Text("Accept call") }
                                                TextButton({ onDeclineCall(incoming) }) { Text("Decline") }
                                            }
                                        }
                                    }
                                } ?: run {
                                    if (!callActive) {
                                        Text("No incoming call", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text("CALL HISTORY", style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold)
                                if (callHistory.isEmpty()) {
                                    Text("No calls recorded yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    callHistory.forEach { entry ->
                                        Card(
                                            Modifier.fillMaxWidth(),
                                            colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))
                                        ) {
                                            Column(
                                                Modifier.fillMaxWidth().padding(14.dp),
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                    Text(entry.peer, fontWeight = FontWeight.SemiBold)
                                                    Text(entry.outcome, color = if (entry.outcome == "Missed" || entry.outcome == "Declined")
                                                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                                                }
                                                Text(entry.direction + " call • " +
                                                    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.startedAtMs)),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                Text("Call period: " + formatCallDuration(entry.callPeriodMs),
                                                    style = MaterialTheme.typography.bodySmall)
                                                Text("Conversation: " + formatCallDuration(entry.conversationMs),
                                                    style = MaterialTheme.typography.bodySmall)
                                                if (entry.endedAtMs == 0L) {
                                                    Text("In progress", style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            "trusted" -> {
                                Text("Nearby devices", style = MaterialTheme.typography.titleMedium)
                                Text("Select Add device to send a signed request. The other device must confirm before either side saves the identity.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF123B35))) {
                                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("Shake to pair", fontWeight = FontWeight.Bold, color = Color(0xFF65E7D2))
                                        Text("Both phones must tap Arm shake pairing within the same 20-second window, then shake. Each phone must still confirm the other device before trust is saved.",
                                            style = MaterialTheme.typography.bodySmall)
                                        Button(onStartShakePairing, Modifier.fillMaxWidth()) {
                                            Text(if (shakePairingArmed) "Re-arm shake pairing" else "Arm shake pairing")
                                        }
                                        Text(shakePairingStatus, style = MaterialTheme.typography.bodySmall,
                                            color = if (shakePairingArmed) Color(0xFF65E7D2) else MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(pairingStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                val pairablePeers = callPeers.filterNot { peer -> trustedPeers.any { it.first.equals(peer.fingerprint, true) } }
                                if (pairablePeers.isEmpty()) Text("No untrusted network-discovered devices. Scan nearby devices first.")
                                else pairablePeers.forEach { peer ->
                                    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(peer.label, fontWeight = FontWeight.SemiBold)
                                                Text(peer.host, style = MaterialTheme.typography.bodySmall)
                                                Text(peer.fingerprint, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            Button({ onPairDiscoveredPeer(peer) }) { Text("Add device") }
                                        }
                                    }
                                }
                                Text("Manual fingerprint entry", style = MaterialTheme.typography.titleSmall)
                                Text("Use this only when the peer is not currently discoverable.")
                                Text("Verify the peer SHA-256 fingerprint out of band before trusting it.")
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
                                Text("MY FILES", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text("Files are encrypted at rest in the Pulsemesh private share folder. Open decrypts a temporary copy for the selected Android app.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Button(onPickFiles, Modifier.fillMaxWidth()) { Text("Import files into Pulsemesh") }
                                OutlinedButton(onRefreshLocalFiles, Modifier.fillMaxWidth()) { Text("Refresh local files") }
                                if (localSharedFiles.isEmpty()) Text("No files stored in Pulsemesh yet.")
                                localSharedFiles.forEach { file ->
                                    Card(Modifier.fillMaxWidth()) {
                                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(file.name, fontWeight = FontWeight.SemiBold)
                                                Text(android.text.format.Formatter.formatShortFileSize(context, file.length()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            TextButton(onClick = { onOpenLocalFile(file) }) { Text("Open") }
                                            TextButton(onClick = { onDeleteLocalFile(file) }) { Text("Delete") }
                                        }
                                    }
                                }
                                Divider()
                                Text(transferStatus)
                                Text("Choose a trusted recipient", style = MaterialTheme.typography.titleMedium)
                                if (trustedPeers.isEmpty()) {
                                    Text("No trusted devices yet. Pair and approve a device before sending securely.")
                                } else {
                                    trustedPeers.forEach { entry ->
                                        val selected = selectedFingerprint.equals(entry.first, ignoreCase = true)
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (selected) Color(0xFF174C50) else Color(0xFF122743)
                                            )
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth().clickable { onSelectTrusted(entry.first) }.padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(entry.second, fontWeight = FontWeight.SemiBold)
                                                    Text("Trusted device • ${entry.first.take(16)}…",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Text(if (selected) "Selected" else "Select",
                                                    color = if (selected) Color(0xFF65E7D2) else MaterialTheme.colorScheme.onSurface)
                                            }
                                        }
                                    }
                                }
                                Text("Wi-Fi Direct connection", style = MaterialTheme.typography.titleMedium)
                                if (wifiPeers.isEmpty()) {
                                    Text("No Wi-Fi Direct peers discovered. Scan again or check that the other device is nearby.")
                                } else {
                                    wifiPeers.forEach { peer ->
                                        val peerName = peer.deviceName.ifBlank { peer.deviceAddress }
                                        val connected = peer.status == android.net.wifi.p2p.WifiP2pDevice.CONNECTED
                                        Card(
                                            colors = CardDefaults.cardColors(
                                                containerColor = if (selectedCallPeerAddress.equals(peer.deviceAddress, true)) Color(0xFF174C50) else Color(0xFF122743)
                                            )
                                        ) {
                                            Row(
                                                Modifier.fillMaxWidth().clickable { onSelectCallPeer(peer) }.padding(12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(peerName, fontWeight = FontWeight.SemiBold)
                                                    Text(if (connected) "Connected" else "Discovered • ${peer.status}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = if (connected) Color(0xFF65E7D2) else MaterialTheme.colorScheme.onSurfaceVariant)
                                                }
                                                Text(if (selectedCallPeerAddress.equals(peer.deviceAddress, true)) "Selected" else "Select")
                                            }
                                        }
                                    }
                                }
                                transferItems.forEach { item ->
                                    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Color(0xFF122743))) {
                                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                                Text(item.name, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                                Text("${item.percent}%")
                                            }
                                            LinearProgressIndicator(
                                                progress = item.percent / 100f,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            val rate = if (item.bytesPerSecond >= 1_000_000) "%.2f MB/s".format(Locale.US, item.bytesPerSecond / 1_000_000.0)
                                                else "%.0f KB/s".format(Locale.US, item.bytesPerSecond / 1_000.0)
                                            Text(
                                                text = "${item.status} • ${rate}" +
                                                    if (item.status == "Transferring" && item.bytesPerSecond > 0) " • ${item.remainingSeconds}s remaining" else "",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            if (item.error != null) Text(item.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                            if (item.status in setOf("Queued", "Connecting", "Transferring")) {
                                                TextButton(onClick = { onCancelTransfer(item.id) }) { Text("Cancel transfer") }
                                            } else if (item.status in setOf("Cancelled", "Failed")) {
                                                TextButton(onClick = { onRetryTransfer(item.id) }) { Text("Resume / retry") }
                                            }
                                        }
                                    }
                                }
                                Text(wifiStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("Select the other device", style = MaterialTheme.typography.titleMedium)
                                if (wifiPeers.isEmpty()) {
                                    Text("Discover Wi-Fi Direct peers from Device discovery first.")
                                } else {
                                    wifiPeers.forEach { peer ->
                                        val peerName = peer.deviceName.ifBlank { peer.deviceAddress }
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Column(Modifier.weight(1f)) {
                                                Text(peerName, fontWeight = FontWeight.SemiBold)
                                                Text(peer.deviceAddress, style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            }
                                            TextButton({ onSelectCallPeer(peer) }) {
                                                Text(if (selectedCallPeerAddress == peer.deviceAddress) "Selected" else "Select")
                                            }
                                        }
                                    }
                                }
                                Text("Choose the action for this phone:", style = MaterialTheme.typography.titleMedium)
                                Button(
                                    onClick = onSendFiles,
                                    modifier = Modifier.fillMaxWidth(),
                                    enabled = wifiGroupOwnerAddress.isNotBlank() && selectedFingerprint.isNotBlank()
                                ) {
                                    Text("Choose files & send securely")
                                }
                                if (selectedFingerprint.isBlank()) {
                                    Text("Select a trusted recipient above to enable sending.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else if (wifiGroupOwnerAddress.isBlank()) {
                                    Text("Waiting for Wi-Fi Direct to finish connecting. The send action will enable automatically.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Button(onStartReceiver, Modifier.fillMaxWidth(),
                                    enabled = !receiverActive) {
                                    Text(if (receiverActive) "Receive File — waiting" else "Receive File")
                                }
                                if (receiverActive) {
                                    Text("Receiver is active. Keep Pulsemesh open; it is waiting for a trusted device to send a file.",
                                        color = MaterialTheme.colorScheme.primary)
                                    Button(onStopReceiver, Modifier.fillMaxWidth()) { Text("Stop receiving") }
                                } else {
                                    Text("Tap Receive File on the phone that should receive. On the other phone, select this device and tap Send File. Both phones must be connected and trusted.",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text("Received files: " + receivedCount)
                                Text("Transfers use peer authentication and encrypted file transport.", style = MaterialTheme.typography.bodySmall)
                            }
                            "portal" -> {
                                Text(if (portalRunning) "Browser portal is running" else "Browser portal is stopped")
                                Button(onTogglePortal, Modifier.fillMaxWidth()) {
                                    Text(if (portalRunning) "Stop browser portal" else "Start secure browser portal")
                                }
                                if (portalAddress.isNotBlank()) {
                                    Text("Portal address:")
                                    Text(portalAddress, style = MaterialTheme.typography.bodySmall)
                                    Text("Portal address:\n" + portalAddress, style = MaterialTheme.typography.bodySmall)
                                }
                                Button(onScanPortal, Modifier.fillMaxWidth()) { Text("Scan portal QR code") }
                                Text("The QR code contains a private, time-limited portal access link. Share it only with trusted devices on the same local network.")
                            }
                            "messages" -> {
                                Text("Encrypted messages use background mesh routing. A matching 32-byte shared key is required on participating devices.")
                                OutlinedTextField(messageKeyInput, onMessageKeyChange, label = { Text("Shared message key (base64)") },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                                Text("A key is generated automatically and stored protected by Android Keystore. Copy the same key to every device that should read these messages.")
                                Button(onCopyMessageKey, Modifier.fillMaxWidth(), enabled = messageKeyInput.isNotBlank()) {
                                    Text("Copy shared message key")
                                }
                                OutlinedTextField(messageInput, onMessageChange, label = { Text("Message to broadcast") },
                                    modifier = Modifier.fillMaxWidth())
                                Button(onBroadcast, Modifier.fillMaxWidth(), enabled = relayRunning && messageInput.isNotBlank()) {
                                    Text("Broadcast encrypted message")
                                }
                                Divider()
                                Text("MESSAGE HISTORY • ${receivedMessages.size}", style = MaterialTheme.typography.titleMedium)
                                if (receivedMessages.isEmpty()) {
                                    Text("No received messages saved on this device yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                } else {
                                    receivedMessages.take(100).forEach { message ->
                                        Card(Modifier.fillMaxWidth()) {
                                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(message.text, style = MaterialTheme.typography.bodyLarge)
                                                Text(
                                                    "From peer %08X • %s".format(
                                                        Locale.US,
                                                        message.senderShortId,
                                                        java.text.DateFormat.getDateTimeInstance().format(java.util.Date(message.receivedAtMs))
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            "settings" -> {
                                Text("Appearance", style = MaterialTheme.typography.titleMedium)
                                Text("Choose how Pulsemesh follows your device theme.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (mode, label) ->
                                        if (themeMode == mode) Button(onClick = { onThemeModeChange(mode) }, modifier = Modifier.weight(1f)) { Text(label) }
                                        else OutlinedButton(onClick = { onThemeModeChange(mode) }, modifier = Modifier.weight(1f)) { Text(label) }
                                    }
                                }
                                Text("Device name", style = MaterialTheme.typography.titleMedium)
                                OutlinedTextField(value = deviceName, onValueChange = onDeviceNameChange, label = { Text("Name visible to nearby devices") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                                Button(onSaveDeviceName, Modifier.fillMaxWidth(), enabled = deviceName.isNotBlank()) { Text("Save device name") }
                                Text("This name is advertised to other Pulsemesh devices during discovery and pairing.")
                                Text("Device identity fingerprint", style = MaterialTheme.typography.titleMedium)
                                Text(identityFingerprint)
                                Text("Share this fingerprint through a trusted channel so another device can verify your identity before pairing.")
                                Button(onCopyIdentityFingerprint, Modifier.fillMaxWidth(),
                                    enabled = identityFingerprint.matches(Regex("(?i)[0-9a-f]{64}"))) {
                                    Text("Copy device fingerprint")
                                }
                                Text("Application status", style = MaterialTheme.typography.titleMedium)
                                Text(status)
                                Text("Network status: " + wifiStatus)
                                Text("Transfer status: " + transferStatus)
                                Text("Mesh routing: " + if (relayRunning) "Active" else "Standby")
                            }
                        }
                    }
                }
            }
        }
    }
}


private fun formatCallDuration(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0L) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%02d:%02d".format(minutes, seconds)
}
