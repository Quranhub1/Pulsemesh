package com.wavelink.pulsemesh

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.collectAsState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.wavelink.discovery.BlePeerAdvertiser
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.media.LocalBrowserPortalServer
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.AuthenticatedPeerHandshake
import com.wavelink.security.TrustedPeerRegistry
import com.wavelink.ui.MeshDashboardScreen
import com.wavelink.ui.PeerUiItem
import com.wavelink.voice.IncomingCall
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyPair
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
 private val discovered = mutableStateListOf<DiscoveredPeer>()
 private val wifiPeers = mutableStateListOf<WifiP2pDevice>()
 private val trustedPeers = mutableStateListOf<Pair<String, String>>()
 private var wifiDirectController: WifiDirectController? = null
 private var wifiStatus by mutableStateOf("Wi-Fi Direct not started")
 private var wifiGroupOwnerAddress by mutableStateOf("")
 private var trustedFingerprintInput by mutableStateOf("")
 private var trustedPeerLabelInput by mutableStateOf("")
 private var trustedPeerFingerprint by mutableStateOf("")
 private var isWifiGroupOwner by mutableStateOf(false)
 private var status by mutableStateOf("Ready to discover nearby devices")
 private var identityFingerprint by mutableStateOf("Generating device identity…")
  private var identityKeyPair: KeyPair? = null
 private var scanner: BlePeerScanner? = null
 private var advertiser: BlePeerAdvertiser? = null
 private var discoveryRequested = false
 private var peerExpiryJob: Job? = null
 private val sharedDirectory by lazy { File(filesDir, "shared").apply { mkdirs() } }
 private val sharedFileCipher by lazy { AndroidKeystoreSharedFileCipher() }
 private val portal by lazy {
  LocalBrowserPortalServer(
   sharedDirectory,
   bindAddress = LocalNetworkIp.first(),
   fileCipher = sharedFileCipher,
   useTls = true
  )
 }
 private var portalRunning by mutableStateOf(false)
 private var portalAddress by mutableStateOf("")
 private val relayPeerStore by lazy { RelayPeerStore(this) }
 private val relayPeers = mutableStateListOf<RelayPeer>()
 private var relayPeerInput by mutableStateOf("")
 private var messageKeyInput by mutableStateOf("")
 private var messageInput by mutableStateOf("")
 private var pendingVoiceAction: (() -> Unit)? = null
private var pendingNotificationAction: (() -> Unit)? = null

 private val recordAudioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
  val action = pendingVoiceAction
  pendingVoiceAction = null
  if (granted) action?.invoke() else status = "Microphone permission is required for voice calls"
 }

 private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
  val action = pendingNotificationAction
  pendingNotificationAction = null
  if (granted) action?.invoke() else status = "Notifications are required for foreground call/transfer alerts"
 }

 private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
  if (grants.values.all { it }) startBleScan() else status = "Bluetooth permissions were not granted"
 }
 private val wifiPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
  if (grants.values.all { it }) startWifiDirect() else wifiStatus = "Nearby Wi-Fi permission was not granted"
 }
 private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
  if (uris.isNotEmpty()) copySelectedFiles(uris)
 }

 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  relayPeers.addAll(relayPeerStore.load())
  runCatching {
   val registry = TrustedPeerRegistry(this)
   trustedPeers.clear()
   trustedPeers.addAll(registry.trustedFingerprints().map { it to (registry.trustedLabel(it) ?: it.take(12)) })
  }
  runCatching { AndroidPeerIdentityStore().getOrCreate() }
   .onSuccess { pair ->
    identityKeyPair = pair
    identityFingerprint = AuthenticatedPeerHandshake.fingerprint(pair.public)
   }
   .onFailure {
    identityFingerprint = "Unavailable"
    status = "Secure identity unavailable: " + (it.message ?: "Android Keystore error")
   }
  if (CallSession.ensure(this) == null) status = "Voice manager unavailable: secure identity/keystore error"
  setContent {
   val callUiState by CallSession.state.collectAsState()
   val transferUi by TransferSession.state.collectAsState()
   val receiverActive by TransferSession.receiverActive.collectAsState()
   var selectedTab by androidx.compose.runtime.remember { mutableStateOf("Home") }
   val pulseScheme = androidx.compose.material3.lightColorScheme(
    primary = Color(0xFF2457E6), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE2E9FF), onPrimaryContainer = Color(0xFF10265F),
    secondary = Color(0xFF008F95), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFD5F5F1), onSecondaryContainer = Color(0xFF003D40),
    tertiary = Color(0xFF7652D6), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFEDE4FF), onTertiaryContainer = Color(0xFF2D165E),
    background = Color(0xFFF4F6FC), onBackground = Color(0xFF17213B),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF17213B),
    surfaceVariant = Color(0xFFE9EDF7), onSurfaceVariant = Color(0xFF59647C),
    outline = Color(0xFFD6DDED)
   )
   MaterialTheme(colorScheme = pulseScheme) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
     androidx.compose.material3.Scaffold(
      containerColor = MaterialTheme.colorScheme.background,
      bottomBar = {
       androidx.compose.material3.NavigationBar(
        containerColor = Color(0xFFFFFFFF), contentColor = Color(0xFF2457E6), tonalElevation = 10.dp
       ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
         listOf("Home", "Messages", "Calls", "Share", "Settings").forEach { tab ->
          TextButton(onClick = { selectedTab = tab }) {
           Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = if (selectedTab == tab) Color(0xFFE2E9FF) else Color.Transparent) {
             Text(when(tab) { "Home" -> "⌂"; "Messages" -> "✉"; "Calls" -> "☎"; "Share" -> "⇧"; else -> "⚙" },
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
              style = MaterialTheme.typography.titleMedium,
              color = if (selectedTab == tab) Color(0xFF2457E6) else Color(0xFF77819A))
            }
            Text(tab, style = MaterialTheme.typography.labelSmall,
             fontWeight = if (selectedTab == tab) FontWeight.Bold else FontWeight.Normal,
             color = if (selectedTab == tab) Color(0xFF2457E6) else Color(0xFF77819A))
           }
          }
         }
        }
       }
      }
     ) { inset ->
      Column(
       Modifier.fillMaxSize().padding(inset).padding(horizontal = 20.dp, vertical = 12.dp)
        .background(Brush.verticalGradient(listOf(Color(0xFFF7F9FF), Color(0xFFEEF3FC), Color(0xFFF7F8FC))))
        .verticalScroll(rememberScrollState()),
       verticalArrangement = Arrangement.spacedBy(14.dp)
      ) {
       androidx.compose.material3.Card(
        modifier = Modifier.fillMaxWidth().clickable {
         runCatching {
          startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://joestechnologies.linkpc.net/")))
         }.onFailure { status = "Could not open Joes Technologies website" }
        },
        shape = RoundedCornerShape(26.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF173B9A)),
        elevation = CardDefaults.cardElevation(defaultElevation = 5.dp)
       ) {
        Column(
         Modifier.fillMaxWidth()
          .background(Brush.linearGradient(listOf(Color(0xFF142B67), Color(0xFF2457E6), Color(0xFF008F95))))
          .padding(horizontal = 20.dp, vertical = 22.dp),
         verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
         Image(painter = painterResource(R.drawable.pulsemesh_brand), contentDescription = "Pulsemesh logo", modifier = Modifier.size(76.dp), contentScale = ContentScale.Fit)
         Text("BUILT WITH PURPOSE", color = Color(0xFFBFD0FF), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
         Text("PULSEMESH", color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.ExtraBold)
         Text("Developed by Joes Technologies Uganda", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
         Text("Independent connectivity. Built in Uganda.", color = Color(0xFFE1E9FF), style = MaterialTheme.typography.bodyMedium)
         Text("JOES TECHNOLOGIES  ↗  VISIT WEBSITE", color = Color(0xFFFFD58A), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
       }
       Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(painter = painterResource(R.drawable.pulsemesh_brand), contentDescription = "Pulsemesh", modifier = Modifier.size(44.dp), contentScale = ContentScale.Fit)
        Column(Modifier.weight(1f)) {
         Text("P U L S E M E S H", style = MaterialTheme.typography.labelLarge, color = Color(0xFF2457E6), fontWeight = FontWeight.Bold)
         Text(selectedTab, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Color(0xFF17213B))
        }
        androidx.compose.material3.AssistChip(
         onClick = { selectedTab = "Settings" },
         colors = androidx.compose.material3.AssistChipDefaults.assistChipColors(
          containerColor = if (trustedPeerFingerprint.isNotBlank()) Color(0xFFD5F5F1) else Color(0xFFFFEEDB),
          labelColor = if (trustedPeerFingerprint.isNotBlank()) Color(0xFF006B65) else Color(0xFF92510B)),
         label = { Text(if (trustedPeerFingerprint.isNotBlank()) "● Peer trusted" else "● Not paired", fontWeight = FontWeight.SemiBold) }
        )
       }
       when (selectedTab) {
        "Home" -> {
         androidx.compose.material3.Card(colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
          Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
           Text(if (discovered.isNotEmpty()) "Mesh discovery active" else "Your local mesh")
           Text(status, style = MaterialTheme.typography.bodyMedium)
           Text("${discovered.size} nearby device(s) • ${if (wifiGroupOwnerAddress.isNotBlank()) "Wi-Fi Direct connected" else "Wi-Fi Direct not connected"}", style = MaterialTheme.typography.bodySmall)
           Button(onClick = { requestScanPermissions() }) { Text(if (discoveryRequested) "Refresh discovery" else "Discover nearby devices") }
          }
         }
         Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          androidx.compose.material3.Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = Color(0xFFE8EDFF))) { Column(Modifier.padding(16.dp)) { Text("RELAY CACHE", style = MaterialTheme.typography.labelSmall, color = Color(0xFF2457E6), fontWeight = FontWeight.Bold); Text("%.1f MB".format(Locale.ROOT, RelayRuntime.cacheMb), style = MaterialTheme.typography.titleLarge, color = Color(0xFF17213B), fontWeight = FontWeight.Bold) } }
          androidx.compose.material3.Card(Modifier.weight(1f), colors = CardDefaults.cardColors(containerColor = Color(0xFFDDF6F2))) { Column(Modifier.padding(16.dp)) { Text("TRUSTED PEERS", style = MaterialTheme.typography.labelSmall, color = Color(0xFF008F95), fontWeight = FontWeight.Bold); Text("${trustedPeers.size}", style = MaterialTheme.typography.titleLarge, color = Color(0xFF17213B), fontWeight = FontWeight.Bold) } }
         }
         Text("Nearby devices", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color(0xFF17213B))
         if (discovered.isEmpty()) Text("No Pulsemesh peers detected. Start discovery on both devices and keep Bluetooth enabled.", color = MaterialTheme.colorScheme.onSurfaceVariant)
         discovered.forEach { peer ->
          androidx.compose.material3.Card(Modifier.fillMaxWidth()) {
           Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Pulsemesh ${peer.peerShortId.toUInt().toString(16).takeLast(6)}", style = MaterialTheme.typography.titleMedium)
            Text("Battery ${peer.batteryPercent}% • ${peer.recommendedRole().name.lowercase().replace('_',' ')} • ${peer.rssi} dBm", style = MaterialTheme.typography.bodySmall)
            Text("BLE address: ${peer.deviceAddress}", style = MaterialTheme.typography.bodySmall)
           }
          }
         }
         Button(onClick = { requestWifiDirectPermissions() }) { Text("Find Wi-Fi Direct devices") }
         wifiPeers.forEach { device -> TextButton(onClick = { wifiDirectController?.connect(device) }) { Text("Connect to ${device.deviceName.ifBlank { device.deviceAddress }}") } }
         Text(wifiStatus, style = MaterialTheme.typography.bodySmall)
        }
        "Messages" -> {
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFDDF6F2))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text("Offline relay", style = MaterialTheme.typography.titleLarge)
          Text(RelayRuntime.status, style = MaterialTheme.typography.bodyMedium)
          OutlinedTextField(value = messageKeyInput, onValueChange = { messageKeyInput = it }, label = { Text("Shared message key (Base64, 32 bytes)") }, singleLine = true)
          Button(onClick = { toggleRelayNode() }, modifier = Modifier.fillMaxWidth()) { Text(if (RelayRuntime.running) "Stop relay node" else "Start relay node") }
         } }
         OutlinedTextField(value = messageInput, onValueChange = { messageInput = it }, label = { Text("Message to broadcast") }, modifier = Modifier.fillMaxWidth())
         Button(onClick = { sendBroadcastMessage() }, enabled = RelayRuntime.running && RelayRuntime.messenger != null && messageInput.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Broadcast message") }
         Text("Recent relay messages", style = MaterialTheme.typography.titleMedium)
         if (RelayRuntime.receivedMessages.isEmpty()) Text("No messages received yet.")
         RelayRuntime.receivedMessages.takeLast(30).reversed().forEach { msg ->
          androidx.compose.material3.Card { Column(Modifier.padding(12.dp)) { Text(msg.senderShortId, style = MaterialTheme.typography.labelSmall); Text(msg.text.toString()) } }
         }
        }
        "Calls" -> {
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFEDE4FF))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text("Voice calling", style = MaterialTheme.typography.titleLarge)
          Text(callUiState.status)
          Text(if (wifiGroupOwnerAddress.isBlank()) "Connect to a Wi-Fi Direct peer before calling." else "Connected peer: $wifiGroupOwnerAddress")
          Button(onClick = { startVoiceCallToGroupOwner() }, enabled = !isWifiGroupOwner && wifiGroupOwnerAddress.isNotBlank() && trustedPeerFingerprint.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Call connected peer") }
          callUiState.incoming?.let { incoming ->
           Text("Incoming call from ${incoming.senderIp}")
           Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { acceptIncomingCall(incoming) }) { Text("Accept") }
            TextButton(onClick = { declineIncomingCall(incoming) }) { Text("Decline") }
           }
          }
         } }
         Text("Calls require a trusted peer identity and an active Wi-Fi Direct connection.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        "Share" -> {
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFE2E9FF))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text("Private file sharing", style = MaterialTheme.typography.titleLarge)
          Text(transferUi.status)
          if (transferUi.received > 0) Text("${transferUi.received} file(s) received")
          Button(onClick = { filePicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("Choose files") }
          if (isWifiGroupOwner) {
           Button(onClick = { startSecureReceive() }, enabled = !receiverActive, modifier = Modifier.fillMaxWidth()) { Text("Start secure receiver") }
           TextButton(onClick = { stopSecureReceive() }, enabled = receiverActive) { Text("Stop receiver") }
          } else {
           Button(onClick = { sendSharedFiles() }, enabled = wifiGroupOwnerAddress.isNotBlank() && trustedPeerFingerprint.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Send latest selected file") }
          }
         } }
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFDDF6F2))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text("Browser portal", style = MaterialTheme.typography.titleLarge)
          Text(if (portalRunning) "Portal is running with TLS" else "Share files with devices on your local network")
          Button(onClick = { togglePortal() }, modifier = Modifier.fillMaxWidth()) { Text(if (portalRunning) "Stop browser portal" else "Start browser portal") }
          if (portalAddress.isNotBlank()) Text(portalAddress, style = MaterialTheme.typography.bodySmall)
         } }
        }
        else -> {
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFEDE4FF))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text("Device identity", style = MaterialTheme.typography.titleLarge)
          Text("SHA-256 fingerprint", style = MaterialTheme.typography.labelSmall)
          Text(identityFingerprint, style = MaterialTheme.typography.bodySmall)
          OutlinedTextField(value = trustedPeerLabelInput, onValueChange = { trustedPeerLabelInput = it }, label = { Text("Trusted peer name") }, singleLine = true)
          OutlinedTextField(value = trustedFingerprintInput, onValueChange = { trustedFingerprintInput = it.trim() }, label = { Text("Peer SHA-256 fingerprint") }, singleLine = true)
          Button(onClick = { trustEnteredPeer() }, enabled = trustedFingerprintInput.matches(Regex("(?i)^[0-9a-f]{64}$")) && trustedPeerLabelInput.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Save verified peer") }
          trustedPeers.forEach { (fingerprint, label) ->
           Row(horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { trustedPeerFingerprint = fingerprint }) { Text((if (trustedPeerFingerprint == fingerprint) "✓ " else "") + label) }
            TextButton(onClick = { forgetTrustedPeer(fingerprint) }) { Text("Remove") }
           }
          }
          TextButton(onClick = { forgetSelectedPeer() }, enabled = trustedPeerFingerprint.isNotBlank()) { Text("Forget selected peer") }
         } }
         androidx.compose.material3.Card(colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEEDB))) { Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text("Relay network", style = MaterialTheme.typography.titleLarge)
          Text("Received ${RelayRuntime.metricsSnapshot?.received ?: 0} • Stored ${RelayRuntime.metricsSnapshot?.stored ?: 0} • Forwarded ${RelayRuntime.metricsSnapshot?.forwarded ?: 0}")
          OutlinedTextField(value = relayPeerInput, onValueChange = { relayPeerInput = it }, label = { Text("Relay host:port") }, singleLine = true)
          Button(onClick = { addRelayPeer() }) { Text("Add relay peer") }
          relayPeers.forEach { peer -> Row(horizontalArrangement = Arrangement.SpaceBetween) { Text("${peer.host}:${peer.port}"); TextButton(onClick = { removeRelayPeer(peer) }) { Text("Remove") } } }
         } }
        }
       }
       Text("PULSEMESH  •  PRIVATE. LOCAL. RESILIENT.", style = MaterialTheme.typography.labelSmall, color = Color(0xFF7B849B), fontWeight = FontWeight.SemiBold)
      }
     }
    }
   }
  }

 }

 private fun requestWifiDirectPermissions() {
  val required = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
  val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
  if (missing.isEmpty()) startWifiDirect() else wifiPermissionRequest.launch(missing.toTypedArray())
 }

 private fun startWifiDirect() {
  if (wifiDirectController == null) {
   wifiDirectController = WifiDirectController(
    this,
    onPeersChanged = { peers -> runOnUiThread { wifiPeers.clear(); wifiPeers.addAll(peers) } },
    onConnectionChanged = { info: WifiP2pInfo -> runOnUiThread {
     wifiGroupOwnerAddress = if (info.groupFormed) info.groupOwnerAddress?.hostAddress.orEmpty() else ""
     isWifiGroupOwner = info.groupFormed && info.isGroupOwner
     wifiStatus = if (info.groupFormed) "Wi-Fi Direct connected" else "Wi-Fi Direct not connected"
    } },
    onStatus = { message -> runOnUiThread { wifiStatus = message } }
   )
  }
  runCatching { wifiDirectController?.start(); wifiDirectController?.discoverPeers() }
   .onFailure { wifiStatus = it.message ?: "Could not start Wi-Fi Direct" }
 }

 private fun trustEnteredPeer() {
  runCatching {
   TrustedPeerRegistry(this).trustPeerAfterUserConfirmation(
    trustedFingerprintInput,
    trustedPeerLabelInput
   )
  }.onSuccess {
   trustedPeerFingerprint = trustedFingerprintInput.lowercase()
   val existingIndex = trustedPeers.indexOfFirst { it.first == trustedPeerFingerprint }
   val entry = trustedPeerFingerprint to trustedPeerLabelInput.trim()
   if (existingIndex >= 0) trustedPeers[existingIndex] = entry else trustedPeers.add(entry)
   wifiStatus = "Trusted peer saved. Secure transfer is enabled only for this verified fingerprint."
   trustedFingerprintInput = ""
   trustedPeerLabelInput = ""
  }.onFailure { wifiStatus = it.message ?: "Could not save trusted peer" }
 }

 private fun startSecureReceive() {
  if (!isWifiGroupOwner) {
   wifiStatus = "Start the secure receiver on the Wi-Fi Direct group owner device"
   return
  }
  requireNotificationPermission {
   TransferSession.startReceiver(
    this,
    outputDir = sharedDirectory,
    trustedFingerprintsProvider = { TrustedPeerRegistry(this).trustedFingerprints().toSet() },
    cipher = sharedFileCipher
   )
   wifiStatus = "Authenticated receiver started in foreground"
  }
 }

 private fun stopSecureReceive() {
  TransferSession.stopReceiver(this)
  wifiStatus = "Authenticated file receiver stopped"
 }

 private fun sendSharedFile(file: File) {
  val host = wifiGroupOwnerAddress
  val expectedFingerprint = trustedPeerFingerprint
  if (host.isBlank() || isWifiGroupOwner || expectedFingerprint.isBlank()) return
  requireNotificationPermission {
   TransferSession.sendFile(this, file, host, expectedFingerprint, sharedFileCipher)
   wifiStatus = "Secure transfer started: " + file.name
  }
 }

 private fun togglePortal() {
  if (portalRunning) {
   portal.stop()
   portalRunning = false
   portalAddress = ""
   refreshAdvertisement()
   status = "Local browser portal stopped"
   return
  }
  runCatching {
   portal.start()
   val addresses = portal.getLocalIpv4Addresses()
   portalAddress = addresses.joinToString("  •  ") {
     "https://$it:${portal.actualPort}/?token=${portal.accessToken}"
    }.ifBlank { "Portal running; no LAN IPv4 address found" }
   portalRunning = true
   refreshAdvertisement()
   status = "Portal active with TLS. Only share this address with trusted devices on your local network."
  }.onFailure {
   status = it.message ?: "Could not start the local browser portal"
   portalRunning = false
  }
 }

 private fun toggleRelayNode() {
  if (RelayRuntime.running) {
    runCatching {
      startService(Intent(this, RelayService::class.java).setAction(RelayService.ACTION_STOP))
    }.onFailure { status = it.message ?: "Could not stop relay service" }
    RelayRuntime.status = "Stopping relay service…"
    return
  }
  if (!hasNotificationPermission()) {
    pendingNotificationAction = { toggleRelayNode() }
    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    return
  }
  if (messageKeyInput.isNotBlank() && messageKeyBytes() == null) {
    status = "Message key must be 32 base64-encoded bytes"
    return
  }
  val key = messageKeyBytes()
  val intent = Intent(this, RelayService::class.java).setAction(RelayService.ACTION_START)
  if (key != null) intent.putExtra(RelayService.EXTRA_KEY, key)
  ContextCompat.startForegroundService(this, intent)
  RelayRuntime.status = "Starting relay service…"
}

private fun addRelayPeer() {
  val parsed = parseRelayPeer(relayPeerInput)
  if (parsed == null) {
    status = "Enter a relay peer as host:port"
    return
  }
  val peer = RelayPeer(parsed.first, parsed.second)
  if (relayPeers.any { it.host == peer.host && it.port == peer.port }) {
    status = "Relay peer already added"
    return
  }
  relayPeers.add(peer)
  relayPeerStore.save(relayPeers)
  relayPeerInput = ""
  status = "Relay peer added: ${peer.host}:${peer.port}"
}

private fun removeRelayPeer(peer: RelayPeer) {
  relayPeers.removeAll { it == peer }
  relayPeerStore.save(relayPeers)
  status = if (RelayRuntime.running) "Relay peer removed; restart the relay service to apply it" else "Relay peer removed"
}

private fun parseRelayPeer(value: String): Pair<String, Int>? {
  val separator = value.lastIndexOf(':')
  if (separator <= 0 || separator == value.length - 1) return null
  val host = value.substring(0, separator).trim()
  val port = value.substring(separator + 1).trim().toIntOrNull() ?: return null
  return if (host.isBlank() || port !in 1..65535) null else host to port
}

private fun messageKeyBytes(): ByteArray? {
  if (messageKeyInput.isBlank()) return null
  return runCatching {
    val decoded = Base64.decode(messageKeyInput.trim(), Base64.NO_WRAP)
    check(decoded.size == 32) { "Message key must be 32 bytes" }
    decoded
  }.getOrNull()
}

private fun sendBroadcastMessage() {
  val messenger = RelayRuntime.messenger
  if (!RelayRuntime.running || messenger == null) {
    status = "Start the relay service and configure a 32-byte message key first"
    return
  }
  val key = messageKeyBytes()
  if (key == null) {
    status = "Message key must be 32 base64-encoded bytes"
    return
  }
  if (RelayRuntime.key?.contentEquals(key) != true) {
    status = "Message key changed; restart the relay service"
    return
  }
  if (messageInput.isBlank()) {
    status = "Enter a message"
    return
  }
  val receipt = runCatching { messenger.sendText(messageInput, 0) }.getOrNull()
  if (receipt == null) {
    status = "Could not send relay message"
  } else {
    status = "Broadcast message sent ($receipt)"
    messageInput = ""
  }
}

private fun refreshAdvertisement() {
  val current = advertiser ?: return
  runCatching {
   current.stop()
   val battery = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
    .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: 0
   val capabilities = (if (portalRunning) MeshProtocol.CAP_WEB_PORTAL or MeshProtocol.CAP_MEDIA_SHARE else 0)
   current.start(localPeerShortId(), capabilities, battery)
  }.onFailure {
   status = "BLE advertising unavailable: " + (it.message ?: "permission or adapter error")
  }
 }

 private fun localPeerShortId(): Int = computeLocalPeerShortId(this)

 private fun copySelectedFiles(uris: List<Uri>) {
  lifecycleScope.launch {
   val result = withContext(Dispatchers.IO) {
    var copied = 0
    val errors = mutableListOf<String>()
    for (uri in uris) {
     try {
      val suppliedName = queryDisplayName(uri) ?: "shared-file"
      val safeName = suppliedName.substringAfterLast('/').substringAfterLast('\\')
       .replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "shared-file" }
      var destination = File(sharedDirectory, safeName)
      var suffix = 1
      while (destination.exists()) {
       val stem = safeName.substringBeforeLast('.', safeName)
       val extension = safeName.substringAfterLast('.', "").let { if (it == safeName) "" else ".$it" }
       destination = File(sharedDirectory, "$stem ($suffix)$extension")
       suffix++
      }
      val plainTemporary = File(filesDir, "share-import-${UUID.randomUUID()}.plain")
      val encryptedTemporary = File(sharedDirectory, "$destination.name.encrypting")
      val input = contentResolver.openInputStream(uri) ?: error("Cannot open selected file")
      try {
       input.use { source ->
        plainTemporary.outputStream().use { target -> source.copyTo(target) }
       }
       sharedFileCipher.encrypt(
        plaintext = plainTemporary.inputStream(),
        ciphertext = encryptedTemporary.outputStream(),
        aad = safeName.toByteArray(),
        plaintextSize = plainTemporary.length()
       )
       check(encryptedTemporary.renameTo(destination)) { "Could not finalize encrypted file" }
       copied++
      } finally {
       plainTemporary.delete()
       encryptedTemporary.delete()
      }
     } catch (error: Exception) {
      errors += error.message ?: "File copy failed"
     }
    }
    copied to errors
   }
   status = if (result.second.isEmpty()) {
    "Added ${result.first} file(s) to the local share folder"
   } else {
    "Added ${result.first} file(s); ${result.second.size} could not be copied"
   }
   refreshAdvertisement()
  }
 }

 private fun queryDisplayName(uri: Uri): String? {
  var cursor: Cursor? = null
  return try {
   cursor = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
   cursor?.let { if (it.moveToFirst()) it.getString(0) else null }
  } finally {
   cursor?.close()
  }
 }

 private fun requestScanPermissions() {
  val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(
   Manifest.permission.BLUETOOTH_SCAN,
   Manifest.permission.BLUETOOTH_CONNECT,
   Manifest.permission.BLUETOOTH_ADVERTISE
  ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
  val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
  if (missing.isEmpty()) startBleScan() else permissionRequest.launch(missing.toTypedArray())
 }

 private fun startBleScan() {
  discoveryRequested = true
  val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
  if (adapter == null || !adapter.isEnabled) { status = "Bluetooth is unavailable or switched off"; return }
  val bleScanner = adapter.bluetoothLeScanner
  if (bleScanner == null) { status = "BLE scanning is not supported on this device"; return }
  runCatching {
   scanner?.stop()
   advertiser?.close()
   advertiser = null
   scanner = BlePeerScanner(bleScanner, onPeerDetected = { peer ->
    runOnUiThread {
     val index = discovered.indexOfFirst { it.deviceAddress == peer.deviceAddress }
     if (index >= 0) discovered[index] = peer else discovered.add(peer)
     status = "Discovering • " + discovered.size + " device(s) found"
    }
   }, onScanError = { code -> runOnUiThread { status = "BLE scan failed (code " + code + ")" } }).also { it.start() }

   peerExpiryJob?.cancel()
   peerExpiryJob = lifecycleScope.launch {
    while (true) {
     delay(5_000)
     val cutoff = System.currentTimeMillis() - PEER_STALE_AFTER_MS
     discovered.removeAll { it.lastSeenEpochMs < cutoff }
    }
   }

   val bleAdvertiser = adapter.bluetoothLeAdvertiser
   if (bleAdvertiser == null) {
    status = "Scanning; this device does not support BLE advertising"
   } else {
    advertiser?.stop()
    advertiser = BlePeerAdvertiser(
     bleAdvertiser,
     onStarted = { runOnUiThread { status = "Discovering and advertising • " + discovered.size + " device(s) found" } },
     onStartError = { code -> runOnUiThread { status = "BLE advertising failed (code " + code + ")" } }
    ).also {
     val battery = (getSystemService(Context.BATTERY_SERVICE) as BatteryManager)
      .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { value -> value in 0..100 } ?: 0
     val capabilities = if (portalRunning) MeshProtocol.CAP_WEB_PORTAL or MeshProtocol.CAP_MEDIA_SHARE else 0
     it.start(localPeerShortId(), capabilities, battery)
    }
    status = "Scanning and advertising for nearby Pulsemesh devices…"
   }
  }.onFailure { status = it.message ?: "Could not start Bluetooth discovery" }
 }

 override fun onStart() {
  super.onStart()
  if (wifiDirectController != null && hasWifiPermission()) runCatching { wifiDirectController?.start() }
  if (discoveryRequested && hasBluetoothPermissions()) startBleScan()
 }

 private fun hasWifiPermission(): Boolean {
  val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
  return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
 }

 private fun hasBluetoothPermissions(): Boolean {
  val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
   arrayOf(
    Manifest.permission.BLUETOOTH_SCAN,
    Manifest.permission.BLUETOOTH_CONNECT,
    Manifest.permission.BLUETOOTH_ADVERTISE
   )
  } else {
   arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
  }
  return required.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
 }



private fun startVoiceCallToGroupOwner() {
  if (!hasRecordAudio()) {
    pendingVoiceAction = { startVoiceCallToGroupOwner() }
    recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
    return
  }
  startVoiceCall()
}
private fun startVoiceCall() {
  val host = wifiGroupOwnerAddress
  val fingerprint = trustedPeerFingerprint
  val localIp = LocalNetworkIp.first()
  if (host.isBlank() || isWifiGroupOwner || fingerprint.isBlank()) {
   status = "Connect as a client and select a trusted peer first"
   return
  }
  if (localIp == null) {
   status = "No local LAN IPv4 address is available for voice"
   return
  }
  requireNotificationPermission {
    CallSession.callPeer(host, fingerprint)
  }
}

private fun acceptIncomingCall(incoming: IncomingCall) {
  if (!hasRecordAudio()) {
   declineIncomingCall(incoming, "microphone permission denied")
   status = "Microphone permission is required to accept calls"
   return
  }
  requireNotificationPermission {
    CallSession.accept(incoming)
  }
}
private fun hasRecordAudio(): Boolean =
  checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun hasNotificationPermission(): Boolean =
  Build.VERSION.SDK_INT < 33 ||
   checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

private fun requireNotificationPermission(action: () -> Unit) {
  if (hasNotificationPermission()) {
    action()
  } else {
    pendingNotificationAction = action
    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
  }
}

private fun declineIncomingCall(incoming: IncomingCall, reason: String = "declined") {
  CallSession.decline(incoming, reason)
}

private fun forgetSelectedPeer() {
  val fingerprint = trustedPeerFingerprint
  if (fingerprint.isBlank()) return
  forgetTrustedPeer(fingerprint)
}

private fun forgetTrustedPeer(fingerprint: String) {
  runCatching { TrustedPeerRegistry(this).forgetPeer(fingerprint) }
    .onSuccess {
      if (trustedPeerFingerprint == fingerprint) trustedPeerFingerprint = ""
      trustedPeers.removeAll { it.first == fingerprint }
      status = "Trusted peer forgotten"
    }
    .onFailure { status = it.message ?: "Could not forget peer" }
}

private fun sendSharedFiles() {
  val host = wifiGroupOwnerAddress
  val fingerprint = trustedPeerFingerprint
  if (host.isBlank() || isWifiGroupOwner || fingerprint.isBlank()) {
    status = "Connect as a client and select a trusted peer first"
    return
  }
  val file = sharedDirectory.listFiles()?.maxByOrNull { it.lastModified() }
  if (file == null) {
    status = "No shared files to send"
    return
  }
  sendSharedFile(file)
}

override fun onStop() {
  wifiDirectController?.close()
  scanner?.stop()
  advertiser?.stop()
  peerExpiryJob?.cancel()
  peerExpiryJob = null
  super.onStop()
 }

 override fun onDestroy() {
  wifiDirectController?.close()
  wifiDirectController = null
  scanner?.stop()
  scanner = null
  advertiser?.close()
  advertiser = null
  peerExpiryJob?.cancel()
  CallSession.stopIfIdle(this)
  if (portalRunning) portal.close()
  super.onDestroy()
}

companion object {
   private const val PEER_STALE_AFTER_MS = 15_000L
 }
}