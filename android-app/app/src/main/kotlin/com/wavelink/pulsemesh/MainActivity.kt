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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.wavelink.discovery.BlePeerAdvertiser
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.media.LocalBrowserPortalServer
import com.wavelink.media.SecureChunkedFileTransfer
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.AuthenticatedPeerHandshake
import com.wavelink.security.TrustedPeerRegistry
import com.wavelink.ui.MeshDashboardScreen
import com.wavelink.ui.PeerUiItem
import com.wavelink.voice.CallManager
import com.wavelink.voice.CallState
import com.wavelink.voice.IncomingCall
import com.wavelink.voice.UdpVoiceCallHandle
import com.wavelink.voice.UdpVoiceEngine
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
 private var secureReceiver: SecureChunkedFileTransfer? = null
 private var status by mutableStateOf("Ready to discover nearby devices")
 private var identityFingerprint by mutableStateOf("Generating device identity…")
  private var identityKeyPair: KeyPair? = null
  private var callManager: CallManager? = null
  private var incomingCall: IncomingCall? = null
  private var callStatus by mutableStateOf("Voice idle")
 private var scanner: BlePeerScanner? = null
 private var advertiser: BlePeerAdvertiser? = null
 private var discoveryRequested = false
 private var peerExpiryJob: Job? = null
 private val sharedDirectory by lazy { File(filesDir, "shared").apply { mkdirs() } }
 private val portal by lazy { LocalBrowserPortalServer(sharedDirectory, bindAddress = LocalNetworkIp.first()) }
 private var portalRunning by mutableStateOf(false)
 private var portalAddress by mutableStateOf("")
 private val relayPeerStore by lazy { RelayPeerStore(this) }
 private val relayPeers = mutableStateListOf<RelayPeer>()
 private var relayPeerInput by mutableStateOf("")
 private var messageKeyInput by mutableStateOf("")
 private var messageInput by mutableStateOf("")
 private var pendingVoiceAction: (() -> Unit)? = null

 private val recordAudioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
  val action = pendingVoiceAction
  pendingVoiceAction = null
  if (granted) action?.invoke() else status = "Microphone permission is required for voice calls"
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
  startCallManager()
  setContent {
   MaterialTheme {
    Surface(Modifier.fillMaxSize()) {
     Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Text("PULSEMESH", style = MaterialTheme.typography.headlineMedium)
      Text(status, style = MaterialTheme.typography.bodyMedium)
      Text("Device identity fingerprint (verify with peers out of band): $identityFingerprint", style = MaterialTheme.typography.bodySmall)
      Button(onClick = { requestScanPermissions() }) { Text("Discover nearby devices") }
      Button(onClick = { requestWifiDirectPermissions() }) { Text("Discover Wi-Fi Direct peers") }
      Text(wifiStatus, style = MaterialTheme.typography.bodySmall)
      if (wifiGroupOwnerAddress.isNotBlank()) Text("Wi-Fi Direct group owner: $wifiGroupOwnerAddress", style = MaterialTheme.typography.bodySmall)
      Text(callStatus, style = MaterialTheme.typography.bodySmall)
      Button(
       onClick = { startVoiceCallToGroupOwner() },
       enabled = !isWifiGroupOwner && wifiGroupOwnerAddress.isNotBlank() && trustedPeerFingerprint.isNotBlank()
      ) { Text("Voice call group owner") }
      incomingCall?.let { incoming ->
       Text("Incoming call from ${incoming.senderIp}:${incoming.senderUdpPort}", style = MaterialTheme.typography.bodySmall)
       Button(onClick = { acceptIncomingCall(incoming) }) { Text("Accept call") }
       Button(onClick = { declineIncomingCall(incoming) }) { Text("Decline call") }
      }
      wifiPeers.forEach { device ->
       Button(onClick = { wifiDirectController?.connect(device) }) {
        Text("Connect: " + (device.deviceName.ifBlank { device.deviceAddress }))
       }
      }
      OutlinedTextField(value = trustedPeerLabelInput, onValueChange = { trustedPeerLabelInput = it }, label = { Text("Trusted peer label") }, singleLine = true)
      OutlinedTextField(value = trustedFingerprintInput, onValueChange = { trustedFingerprintInput = it.trim() }, label = { Text("Peer SHA-256 fingerprint") }, singleLine = true)
      Button(onClick = { trustEnteredPeer() }, enabled = trustedFingerprintInput.matches(Regex("(?i)^[0-9a-f]{64}$")) && trustedPeerLabelInput.isNotBlank()) {
       Text("Trust fingerprint (after out-of-band verification)")
      }
      trustedPeers.forEach { (fingerprint, label) ->
       Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { trustedPeerFingerprint = fingerprint }) {
         Text((if (trustedPeerFingerprint == fingerprint) "Selected: " else "Use trusted: ") + label)
        }
        TextButton(onClick = { forgetTrustedPeer(fingerprint) }) { Text("Forget") }
       }
      }
      Button(onClick = { forgetSelectedPeer() }, enabled = trustedPeerFingerprint.isNotBlank()) {
       Text("Forget selected peer")
      }
      Button(onClick = { filePicker.launch(arrayOf("*/*")) }) { Text("Choose files to share") }
      if (isWifiGroupOwner) {
       Button(onClick = { startSecureReceive() }, enabled = secureReceiver == null) { Text("Start secure receiver") }
       Button(onClick = { stopSecureReceive() }, enabled = secureReceiver != null) { Text("Stop secure receiver") }
      } else {
       Button(
        onClick = { sendSharedFiles() },
        enabled = wifiGroupOwnerAddress.isNotBlank() && trustedPeerFingerprint.isNotBlank()
       ) { Text("Secure-send shared file") }
      }
      Button(onClick = { togglePortal() }) {
       Text(if (portalRunning) "Stop browser portal" else "Start browser portal")
      }
      if (portalAddress.isNotBlank()) Text("Open on another device: $portalAddress", style = MaterialTheme.typography.bodySmall)
      Button(onClick = { toggleRelayNode() }) {
       Text(if (RelayRuntime.running) "Stop relay node" else "Start relay node")
      }
      Text(RelayRuntime.status, style = MaterialTheme.typography.bodySmall)
      Text("Relay cache: " + "%.1f MB".format(Locale.ROOT, RelayRuntime.cacheMb), style = MaterialTheme.typography.bodySmall)
      val relayMetrics = RelayRuntime.metricsSnapshot
      Text(
       "Relay metrics: received ${relayMetrics?.received ?: 0}, stored ${relayMetrics?.stored ?: 0}, forwarded ${relayMetrics?.forwarded ?: 0}, duplicates ${relayMetrics?.duplicates ?: 0}, rejected ${relayMetrics?.rejected ?: 0}",
       style = MaterialTheme.typography.bodySmall
      )
      Text("Relay peers (${relayPeers.size})", style = MaterialTheme.typography.bodySmall)
      OutlinedTextField(
       value = relayPeerInput,
       onValueChange = { relayPeerInput = it },
       label = { Text("Relay host:port") },
       singleLine = true
      )
      Button(onClick = { addRelayPeer() }) { Text("Add relay peer") }
      relayPeers.forEach { peer ->
       Row(horizontalArrangement = Arrangement.SpaceBetween) {
        Text("${peer.host}:${peer.port}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { removeRelayPeer(peer) }) { Text("Remove") }
       }
      }
      OutlinedTextField(
       value = messageKeyInput,
       onValueChange = { messageKeyInput = it },
       label = { Text("Shared message key (base64, 32 bytes)") },
       singleLine = true
      )
      OutlinedTextField(
       value = messageInput,
       onValueChange = { messageInput = it },
       label = { Text("Message to broadcast") },
       singleLine = true
      )
      Button(
       onClick = { sendBroadcastMessage() },
       enabled = RelayRuntime.running && RelayRuntime.messenger != null && messageInput.isNotBlank()
      ) { Text("Broadcast message") }
      if (RelayRuntime.receivedMessages.isEmpty()) Text("No relay messages yet", style = MaterialTheme.typography.bodySmall)
      else Text(RelayRuntime.receivedMessages.takeLast(20).joinToString("\n") { "${it.senderShortId}: ${it.text}" }, style = MaterialTheme.typography.bodySmall, maxLines = 10)
      MeshDashboardScreen(
       modifier = Modifier.weight(1f),
       peers = discovered.map { peer ->
        PeerUiItem(peer.deviceAddress, "Pulsemesh " + peer.peerShortId.toUInt().toString(16).takeLast(6), peer.peerShortId.toUInt().toString(16), peer.batteryPercent, peer.recommendedRole().name.lowercase().replace('_', ' '), peer.rssi)
       },
       relayCacheMb = RelayRuntime.cacheMb,
       onStartCall = { startVoiceCallToGroupOwner() },
       onSendMedia = { sendSharedFiles() }
      )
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
  if (secureReceiver != null) return
  runCatching {
   val identity = AndroidPeerIdentityStore().getOrCreate()
   val pinnedFingerprint = trustedPeerFingerprint
   val receiver = SecureChunkedFileTransfer()
   receiver.startAuthenticatedReceiver(
    port = SECURE_FILE_PORT,
    outputDir = sharedDirectory,
    identityPrivateKey = identity.private,
    identityPublicKey = identity.public,
    trustedFingerprintForClient = { pinnedFingerprint.takeIf { it.isNotBlank() } },
    onFileComplete = { file -> runOnUiThread { wifiStatus = "Received and verified: " + file.name } },
    onError = { error -> runOnUiThread { wifiStatus = "Secure receive rejected: " + (error.message ?: "transfer error") } }
   )
   secureReceiver = receiver
   wifiStatus = "Authenticated file receiver listening on port $SECURE_FILE_PORT"
  }.onFailure { wifiStatus = it.message ?: "Could not start secure receiver" }
 }

 private fun stopSecureReceive() {
  secureReceiver?.close()
  secureReceiver = null
  wifiStatus = "Authenticated file receiver stopped"
 }

 private fun sendSharedFile(file: File) {
  val host = wifiGroupOwnerAddress
  val expectedFingerprint = trustedPeerFingerprint
  if (host.isBlank() || isWifiGroupOwner || expectedFingerprint.isBlank()) return
  lifecycleScope.launch {
   wifiStatus = "Authenticating peer and sending " + file.name
   val result = withContext(Dispatchers.IO) {
    runCatching {
     val identity = AndroidPeerIdentityStore().getOrCreate()
     SecureChunkedFileTransfer().use { transfer ->
      transfer.sendFileAuthenticated(
       host = host,
       port = SECURE_FILE_PORT,
       file = file,
       identityPrivateKey = identity.private,
       identityPublicKey = identity.public,
       expectedFingerprint = expectedFingerprint
      )
     }
    }
   }
   wifiStatus = result.fold(
    { "Secure transfer sent and acknowledged: " + file.name },
    { "Secure transfer failed: " + (it.message ?: "network error") }
   )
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
   portalAddress = addresses.joinToString("  •  ") { "http://$it:8080/?token=${portal.accessToken}" }.ifBlank { "Portal running; no LAN IPv4 address found" }
   portalRunning = true
   refreshAdvertisement()
   status = "Portal active. Only share this address with trusted devices on your local network."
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
      val temporary = File(sharedDirectory, destination.name + ".uploading")
      val input = contentResolver.openInputStream(uri) ?: error("Cannot open selected file")
      try {
       input.use { source -> temporary.outputStream().use { target -> source.copyTo(target) } }
       check(temporary.renameTo(destination)) { "Could not finalize copied file" }
       copied++
      } finally {
       temporary.delete()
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

 private fun startCallManager() {
  val identity = identityKeyPair ?: return
  val manager = CallManager(
    localShortId = localPeerShortId(),
    signalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
    identityPrivateKey = identity.private,
    identityPublicKey = identity.public,
    trustedFingerprintForClient = { trustedPeerFingerprint.ifBlank { null } },
    createVoiceCall = { host, shortId, session, udpPort, onError ->
      val engine = UdpVoiceEngine(localPeerShortId())
      try {
        engine.startSecureCall(host, shortId, session, udpPort, onError = onError)
        UdpVoiceCallHandle(engine)
      } catch (error: Exception) {
        onError(error)
        null
      }
    },
    onState = { state -> runOnUiThread { applyCallState(state) } },
    onIncoming = { incoming -> runOnUiThread { incomingCall = incoming } },
    onError = { error ->
      runOnUiThread { status = "Call error: ${error.message ?: error.javaClass.simpleName}" }
    }
  )
  callManager = manager
  manager.start()
}

private fun applyCallState(state: CallState) {
  when (state) {
    CallState.Idle -> {
      callStatus = "Voice idle"
      incomingCall = null
    }
    is CallState.Ringing -> callStatus = "Calling ${state.peerHost}..."
    is CallState.Connected -> {
      callStatus = "In call with ${state.peerHost}"
      incomingCall = null
    }
    is CallState.Ended -> {
      callStatus = "Call ended: ${state.reason}"
      incomingCall = null
    }
  }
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
  val manager = callManager ?: run {
    status = "Voice manager unavailable"
    return
  }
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
  val started = manager.callPeer(
    peerHost = host,
    peerShortId = host.hashCode(),
    peerSignalPort = MeshProtocol.DEFAULT_CONTROL_TCP_PORT,
    expectedFingerprint = fingerprint,
    callerIp = localIp,
    udpPort = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
    codecId = 1,
    sampleRateHz = 16_000,
    timeoutMs = 15_000L
  )
  if (!started) status = "Could not start call"
}

private fun acceptIncomingCall(incoming: IncomingCall) {
  if (!hasRecordAudio()) {
    declineIncomingCall(incoming, "microphone permission denied")
    status = "Microphone permission is required to accept calls"
    return
  }
  val manager = callManager ?: return
  incomingCall = null
  if (!manager.acceptIncoming(incoming, MeshProtocol.DEFAULT_VOICE_UDP_PORT)) {
    status = "Could not accept call"
  }
}

private fun hasRecordAudio(): Boolean =
  checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private fun declineIncomingCall(incoming: IncomingCall, reason: String = "declined") {
  callManager?.declineIncoming(incoming, reason)
  incomingCall = null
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
  secureReceiver?.close()
  secureReceiver = null
  callManager?.close()
  callManager = null
  if (portalRunning) portal.close()
  super.onDestroy()
}

companion object {
   private const val PEER_STALE_AFTER_MS = 15_000L
   private const val SECURE_FILE_PORT = 8988
 }
}