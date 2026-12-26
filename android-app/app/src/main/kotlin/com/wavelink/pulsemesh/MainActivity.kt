package com.wavelink.pulsemesh

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.ContentValues
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.hardware.Sensor
import android.hardware.SensorManager
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pGroup
import org.json.JSONObject
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.wavelink.discovery.BlePeerAdvertiser
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.media.LocalBrowserPortalServer
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.AuthenticatedPeerHandshake
import com.wavelink.security.TrustedPeerRegistry
import com.wavelink.voice.IncomingCall
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyPair
import java.util.Locale
import java.util.UUID
import kotlin.math.absoluteValue
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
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
  private var wifiGroupOwnerMac by mutableStateOf("")
  private var wifiConnectionPending by mutableStateOf(false)
  private var wifiPairingQr by mutableStateOf("")
  private var pendingPortalUrl = ""
  private var pendingWifiPermissionAction: (() -> Unit)? = null
  private var trustedFingerprintInput by mutableStateOf("")
  private var trustedPeerLabelInput by mutableStateOf("")
  private var trustedPeerFingerprint by mutableStateOf("")
  private var selectedCallPeerFingerprint by mutableStateOf("")
  private var isWifiGroupOwner by mutableStateOf(false)
  private var selectedCallPeerAddress by mutableStateOf("")
  private var selectedCallPeerName by mutableStateOf("")
  private var status by mutableStateOf("Ready to discover nearby devices")
  private var identityFingerprint by mutableStateOf("Generating device identity…")
  private var identityKeyPair: KeyPair? = null
  private var deviceName by mutableStateOf("Pulsemesh device")
  private var pairingStatus by mutableStateOf("Pairing is ready")
  private var pendingPairingRequest by mutableStateOf<IncomingPairingRequest?>(null)
  private var pendingPairingDecision: ((Boolean) -> Unit)? = null
  private var pairingServer: PairingRequestServer? = null
  private var shakeDetector: ShakeGestureDetector? = null
  private var shakePairingArmedUntilMs = 0L
  private var shakePairingTimeoutJob: Job? = null
  private var shakePairingArmed by mutableStateOf(false)
  private var shakePairingStatus by mutableStateOf("Shake pairing is idle")
  private var scanner: BlePeerScanner? = null
  private var advertiser: BlePeerAdvertiser? = null
  private var discoveryRequested = false
  private var peerExpiryJob: Job? = null
  // All received and locally shared files live in one dedicated app-internal folder.
  // This is private to Pulsemesh (not the public Downloads directory).
  private val sharedDirectory by lazy { File(filesDir, "Pulsemesh").apply { mkdirs() } }
  private var localSharedFiles by mutableStateOf<List<File>>(emptyList())
  private val sharedFileCipher by lazy { AndroidKeystoreSharedFileCipher() }
  // Bind to all interfaces: the first IPv4 address can change when Wi-Fi/Wi-Fi Direct
  // comes up after this Activity is created. The portal is local-network-only and bearer-token
  // protected; plain HTTP avoids mobile browsers rejecting an untrusted self-signed certificate.
  private val portal by lazy {
    LocalBrowserPortalServer(
      sharedDirectory,
      fileCipher = sharedFileCipher,
      useTls = false
    )
  }
  private var portalRunning by mutableStateOf(false)
  private var portalAddress by mutableStateOf("")
  private val relayPeerStore by lazy { RelayPeerStore(this) }
  private val relayPeers = mutableStateListOf<RelayPeer>()
  private var relayPeerInput by mutableStateOf("")
  private var messageKeyInput by mutableStateOf("")
  private var messageInput by mutableStateOf("")
  private var themeMode by mutableStateOf("system")
  private var pendingVoiceAction: (() -> Unit)? = null
  private var pendingNotificationAction: (() -> Unit)? = null

  private val recordAudioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    val action = pendingVoiceAction
    pendingVoiceAction = null
    if (granted) action?.invoke() else status = "Microphone permission is required for voice calls"
  }

  private val legacyStoragePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (granted) startSecureReceive()
    else wifiStatus = "Storage permission is required on Android 9 and earlier to save files in Internal storage/Pulsemesh"
  }

  private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    val action = pendingNotificationAction
    pendingNotificationAction = null
    if (granted) action?.invoke() else status = "Notifications are required for foreground call/transfer alerts"
  }

  private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
    if (grants.values.all { it }) startBleScan() else status = "Bluetooth permissions were not granted"
  }

  private val qrScannerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    if (result.resultCode == RESULT_OK) {
      handleScannedQr(result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_VALUE).orEmpty())
    } else {
      wifiStatus = result.data?.getStringExtra(QrScannerActivity.EXTRA_ERROR)
        ?: "QR scanning cancelled"
    }
  }

  private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (granted) qrScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
    else wifiStatus = "Camera permission is required to scan QR codes"
  }
  private val wifiPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
    val action = pendingWifiPermissionAction
    pendingWifiPermissionAction = null
    if (grants.values.all { it }) action?.invoke()
    else {
      pendingPortalUrl = ""
      wifiStatus = "Nearby Wi-Fi permission was not granted"
    }
  }
  private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    if (uris.isNotEmpty()) copySelectedFiles(uris)
  }
  private val sendFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    if (uris.isNotEmpty()) copySelectedFiles(uris, sendAfterImport = true)
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    themeMode = getSharedPreferences("pulsemesh_settings", MODE_PRIVATE).getString("theme_mode", "system") ?: "system"
    refreshLocalSharedFiles()
    messageKeyInput = runCatching { MeshMessageKeyStore(this).getOrCreateBase64() }
      .getOrElse { status = "Message key could not be loaded: ${it.message ?: it.javaClass.simpleName}"; "" }
    relayPeers.addAll(relayPeerStore.load())
    deviceName = DeviceNameStore(this).get()
    runCatching {
      val registry = TrustedPeerRegistry(this)
      trustedPeers.clear()
      trustedPeers.addAll(registry.trustedFingerprints().map { it to (registry.trustedLabel(it) ?: it.take(12)) })
    }
    runCatching { AndroidPeerIdentityStore().getOrCreate() }
      .onSuccess { pair ->
        identityKeyPair = pair
        identityFingerprint = AuthenticatedPeerHandshake.fingerprint(pair.public)
        pairingServer?.close()
        pairingServer = PairingRequestServer(
          this, pair, { DeviceNameStore(this).get() }
        ) { request, respond ->
          runOnUiThread {
            if (request.pairingMode == "shake" && !isShakePairingArmed()) {
              respond(false)
              runOnUiThread { pairingStatus = "Rejected shake-pairing request: this device was not armed by a local shake" }
            } else if (pendingPairingDecision != null) respond(false)
            else {
              pendingPairingRequest = request
              pendingPairingDecision = respond
              pairingStatus = if (request.pairingMode == "shake") {
                "Shake-pairing request received from ${request.deviceName}"
              } else {
                "Pairing request received from ${request.deviceName}"
              }
            }
          }
        }.also { it.start() }
      }
      .onFailure {
        identityFingerprint = "Unavailable"
        status = "Secure identity unavailable: " + (it.message ?: "Android Keystore error")
      }
    if (CallSession.ensure(this) == null) status = "Voice manager unavailable: secure identity/keystore error"
    setContent {
      val callUiState by CallSession.state.collectAsState()
      val callPeers by CallSession.discoveredPeers.collectAsState()
      val callHistory by CallSession.callHistory.collectAsState()
      val transferUi by TransferSession.state.collectAsState()
      val receiverActive by TransferSession.receiverActive.collectAsState()
      val useDarkTheme = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
      }
      MaterialTheme(
        colorScheme = if (useDarkTheme) darkColorScheme(
          primary = Color(0xFF27D7C0),
          onPrimary = Color(0xFF06201E),
          secondary = Color(0xFF5B9CFF),
          onSecondary = Color.White,
          tertiary = Color(0xFFFFB86B),
          background = Color(0xFF081426),
          surface = Color(0xFF101D35),
          onSurface = Color(0xFFF2F6FF),
          onSurfaceVariant = Color(0xFFB8C8DD)
        ) else lightColorScheme(
          primary = Color(0xFF087F73),
          onPrimary = Color.White,
          secondary = Color(0xFF245FA8),
          onSecondary = Color.White,
          tertiary = Color(0xFF9A5700),
          background = Color(0xFFF4F7FB),
          surface = Color.White,
          onSurface = Color(0xFF142033),
          onSurfaceVariant = Color(0xFF526176)
        )
      ) {
        PulsemeshNavigation(
          status = status,
          identityFingerprint = identityFingerprint,
          deviceName = deviceName,
          pendingPairingRequest = pendingPairingRequest,
          pairingStatus = pairingStatus,
          wifiStatus = wifiStatus,
          wifiGroupOwnerAddress = wifiGroupOwnerAddress,
          isWifiGroupOwner = isWifiGroupOwner,
          callStatus = callUiState.status,
          callActive = callUiState.active,
          speakerphone = callUiState.speakerphone,
          callVolumePercent = callUiState.callVolumePercent,
          onToggleSpeakerphone = { CallSession.setSpeakerphone(!callUiState.speakerphone) },
          onCallVolumeChange = { CallSession.setCallVolume(it) },
          onEndCall = { CallSession.stop(this@MainActivity) },
          callQualityStatus = callUiState.callQuality,
          incomingCall = callUiState.incoming,
          callHistory = callHistory,
          transferStatus = buildString {
            append(transferUi.status)
            if (transferUi.received > 0) append(" • received ").append(transferUi.received)
            transferUi.files.forEach { item ->
              val rate = if (item.bytesPerSecond >= 1_000_000) "%.2f MB/s".format(Locale.US, item.bytesPerSecond / 1_000_000.0)
                else "%.0f KB/s".format(Locale.US, item.bytesPerSecond / 1_000.0)
              append("\n").append(item.name).append(" • ").append(item.percent).append("% • ")
                .append(if (item.bytesPerSecond > 0) rate else item.status)
                .append(" • ").append(item.status)
              if (item.status == "Transferring" && item.bytesPerSecond > 0) append(" • ").append(item.remainingSeconds).append("s left")
              if (item.error != null) append(" • ").append(item.error)
            }
          },
          transferItems = transferUi.files,
          onCancelTransfer = { TransferSession.cancelTransfer(it) },
          receivedCount = transferUi.received,
          receiverActive = receiverActive,
          wifiPeers = wifiPeers.toList(),
          callPeers = callPeers,
          selectedCallPeerFingerprint = selectedCallPeerFingerprint,
          onSelectDiscoveredCallPeer = { selectedCallPeerFingerprint = it },
          selectedCallPeerAddress = selectedCallPeerAddress,
          selectedCallPeerName = selectedCallPeerName,
          discoveredPeers = discovered.map { peer ->
            PulsemeshPeerUiItem(
              peer.deviceAddress,
              peer.deviceName.ifBlank { "Pulsemesh " + peer.peerShortId.toUInt().toString(16).takeLast(6) },
              peer.peerShortId.toUInt().toString(16),
              peer.batteryPercent,
              peer.recommendedRole().name.lowercase().replace('_', ' '),
              peer.rssi
            )
          },
          trustedPeers = trustedPeers.toList(),
          selectedFingerprint = trustedPeerFingerprint,
          trustedLabelInput = trustedPeerLabelInput,
          trustedFingerprintInput = trustedFingerprintInput,
          relayRunning = RelayRuntime.running,
          relayStatus = RelayRuntime.status,
          relayCacheMb = RelayRuntime.cacheMb,
          relayMetrics = RelayRuntime.status,
          relayPeers = relayPeers.toList(),
          relayPeerInput = relayPeerInput,
          portalRunning = portalRunning,
          portalAddress = portalAddress,
          wifiPairingQr = wifiPairingQr,
          onHostWifiDirect = { requestWifiDirectPermissions(discover = false) { wifiDirectController?.createGroup() } },
          onScanPortal = { scanPortalQr() },
          messageKeyInput = messageKeyInput,
          messageInput = messageInput,
          onDiscover = { requestScanPermissions() },
          onDiscoverWifi = { requestWifiDirectPermissions() },
          onConnectWifi = { device ->
            wifiConnectionPending = true
            wifiStatus = "Connecting to ${device.deviceName.ifBlank { device.deviceAddress }}…"
            wifiDirectController?.connect(device)
          },
          onDeviceNameChange = { deviceName = it },
          onSaveDeviceName = { saveDeviceName() },
          onPairDiscoveredPeer = { pairDiscoveredPeer(it) },
          onStartShakePairing = { startShakePairing() },
          shakePairingArmed = shakePairingArmed,
          shakePairingStatus = shakePairingStatus,
          onRespondPairing = { respondToPairing(it) },
          onTrustLabelChange = { trustedPeerLabelInput = it },
          onTrustFingerprintChange = { trustedFingerprintInput = it.trim() },
          onTrust = { trustEnteredPeer() },
          onSelectTrusted = { trustedPeerFingerprint = it },
          onForgetTrusted = { forgetTrustedPeer(it) },
          onForgetSelected = { forgetSelectedPeer() },
          onPickFiles = { filePicker.launch(arrayOf("*/*")) },
          onStartReceiver = { startSecureReceive() },
          onStopReceiver = { stopSecureReceive() },
          // Pick documents, encrypt/import them, then send them to the selected trusted peer.
          onSendFiles = { sendFilePicker.launch(arrayOf("*/*")) },
          onTogglePortal = { togglePortal() },
          onToggleRelay = { toggleRelayNode() },
          onRelayPeerChange = { relayPeerInput = it },
          onAddRelayPeer = { addRelayPeer() },
          onRemoveRelayPeer = { removeRelayPeer(it) },
          onMessageKeyChange = { value ->
            messageKeyInput = value
            if (value.isNotBlank()) MeshMessageKeyStore(this).saveBase64IfValid(value)
          },
          onCopyMessageKey = { copyToClipboard("Pulsemesh mesh-message key", messageKeyInput) },
          onCopyIdentityFingerprint = { copyToClipboard("Pulsemesh device fingerprint", identityFingerprint) },
          onMessageChange = { messageInput = it },
          onBroadcast = { sendBroadcastMessage() },
          localSharedFiles = localSharedFiles,
          onRefreshLocalFiles = { refreshLocalSharedFiles() },
          onOpenLocalFile = { openLocalSharedFile(it) },
          onDeleteLocalFile = { deleteLocalSharedFile(it) },
          themeMode = themeMode,
          onThemeModeChange = { mode ->
            if (mode in setOf("system", "light", "dark")) {
              themeMode = mode
              getSharedPreferences("pulsemesh_settings", MODE_PRIVATE).edit().putString("theme_mode", mode).apply()
            }
          },
          themeMode = themeMode,
          onThemeModeChange = { mode ->
            if (mode in setOf("system", "light", "dark")) {
              themeMode = mode
              getSharedPreferences("pulsemesh_settings", MODE_PRIVATE).edit().putString("theme_mode", mode).apply()
            }
          },
          onSelectCallPeer = { device ->
            selectedCallPeerAddress = device.deviceAddress
            selectedCallPeerName = device.deviceName.ifBlank { device.deviceAddress }
            if (isWifiGroupOwner) {
              wifiStatus = if (device.status == WifiP2pDevice.CONNECTED) {
                "Selected connected client $selectedCallPeerName"
              } else {
                "This phone hosts the group. Select a client marked Connected before calling or sending."
              }
            } else {
              wifiConnectionPending = true
              wifiStatus = "Selected $selectedCallPeerName. Connecting over Wi-Fi Direct…"
              requestWifiDirectPermissions(discover = false) { wifiDirectController?.connect(device) }
            }
          },
          onCall = { startVoiceCallToSelectedPeer() },
          onAcceptCall = { acceptIncomingCall(it) },
          onDeclineCall = { declineIncomingCall(it) }
        )
      }
    }
  }

  // ===== Private UI component functions =====

  private data class PeerData(
    val deviceAddress: String,
    val name: String,
    val shortIdHex: String,
    val batteryPercent: Int,
    val roleLabel: String,
    val rssi: Int
  )

  @Composable
  private fun PulsemeshInlineTheme(content: @Composable () -> Unit) {
    val darkScheme = darkColorScheme(
      primary = Color(0xFF903EE3),
      onPrimary = Color.White,
      primaryContainer = Color(0xFF581C87),
      onPrimaryContainer = Color(0xFFE7DFFE),
      secondary = Color(0xFFB495FA),
      onSecondary = Color.White,
      surface = Color(0xFF121212),
      onSurface = Color(0xFFEAEAEA),
      surfaceVariant = Color(0xFF1E1E1E),
      onSurfaceVariant = Color(0xFFB3B3B3),
      background = Color(0xFF121212),
      onBackground = Color(0xFFEAEAEA),
      error = Color(0xFFCF6679),
      onError = Color.White,
    )
    MaterialTheme(
      colorScheme = darkScheme,
      content = content
    )
  }

  @Composable
  private fun NavButton(label: String, selected: Boolean, onClick: () -> Unit) {
    Button(
      onClick = onClick,
      colors = androidx.compose.material3.ButtonDefaults.buttonColors(
        containerColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
      ),
      modifier = Modifier.fillMaxWidth()
    ) {
      Text(text = label)
    }
  }

  @Composable
  private fun DashboardInline(
    peers: List<PeerData>,
    relayCacheMb: Double,
    onStartCall: () -> Unit,
    onSendMedia: () -> Unit,
    onDiscover: () -> Unit,
    onStartWifiDirect: () -> Unit,
    onTogglePortal: () -> Unit,
    portalRunning: Boolean,
    portalAddress: String,
    wifiStatus: String,
    isWifiGroupOwner: Boolean,
    onStartReceiver: () -> Unit,
    onStopReceiver: () -> Unit,
    receiverActive: Boolean,
    onSendFiles: () -> Unit,
    onToggleRelay: () -> Unit,
    relayRunning: Boolean,
    modifier: Modifier = Modifier
  ) {
    val safeCacheMb = relayCacheMb.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0

    Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Text(
        text = "Offline Wi-Fi Mesh",
        style = MaterialTheme.typography.headlineMedium,
        color = MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = wifiStatus,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Button(
          onClick = onDiscover,
          modifier = Modifier.weight(1f)
        ) {
          Text("Discover Nearby")
        }
        Button(
          onClick = onStartWifiDirect,
          modifier = Modifier.weight(1f)
        ) {
          Text("Wi-Fi Direct")
        }
      }

      Text(
        text = "Nearby Peers",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface
      )

      if (peers.isEmpty()) {
        Surface(
          modifier = Modifier.fillMaxWidth().padding(24.dp),
          color = MaterialTheme.colorScheme.surfaceVariant
        ) {
          Column(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Text(
              text = "No nearby peers discovered yet.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          items(peers, key = { it.deviceAddress }) { peer ->
            Card(
              modifier = Modifier.fillMaxWidth()
            ) {
              Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
              ) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically
                ) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = peer.name,
                      style = MaterialTheme.typography.titleMedium,
                      color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                      text = "#${peer.shortIdHex}  •  ${peer.roleLabel.capitalize()}",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                  }
                  Text(
                    text = "${peer.batteryPercent}%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                  )
                }
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                  TextButton(onClick = onStartCall) {
                    Text("Call")
                  }
                  TextButton(onClick = onSendMedia) {
                    Text("Send")
                  }
                }
              }
            }
          }
        }
      }

      // Sending and receiving are independent capabilities. Wi-Fi Direct's
      // group-owner role must never hide or disable either action.
      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Secure File Receiver",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = if (receiverActive) onStopReceiver else onStartReceiver,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (receiverActive) "Stop Receiver" else "Start Receiver")
            }
          }
          Text(
            text = if (receiverActive) "Receiver active — this device can accept incoming transfers" else "Receiver stopped — start it to accept incoming transfers",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Send File to Peer",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = onSendFiles,
              modifier = Modifier.weight(1f)
            ) {
              Text("Choose & Send File")
            }
          }
          Text(
            text = "Select a trusted connected peer to send files securely over Wi-Fi Direct",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Browser Portal (TLS)",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = onTogglePortal,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (portalRunning) "Stop Portal" else "Start Portal")
            }
          }
          if (portalAddress.isNotBlank()) {
            Text(
              text = portalAddress,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 2
            )
          }
          if (portalRunning) {
            Text(
              text = "Self-signed certificate — accept it on the client device before downloading.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.errorContainer
            )
          }
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Relay Node",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = onToggleRelay,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (relayRunning) "Stop Relay" else "Start Relay")
            }
          }
          Text(
            text = "Relay cache: ${String.format("%.1f MB", safeCacheMb)} / 250.0 MB",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }
  }

  @Composable
  private fun CallsInline(
    callStatus: String,
    incomingCaller: String?,
    onStartCall: () -> Unit,
    onAcceptCall: () -> Unit,
    onDeclineCall: () -> Unit,
    modifier: Modifier = Modifier
  ) {
    Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(20.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Active Call",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          Text(
            text = callStatus,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface
          )
        }
      }

      incomingCaller?.let { caller ->
        Card(
          modifier = Modifier.fillMaxWidth()
        ) {
          Column(
            modifier = Modifier.padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
          ) {
            Text(
              text = "Incoming Call",
              style = MaterialTheme.typography.headlineMedium,
              color = MaterialTheme.colorScheme.onSurface
            )
            Text(
              text = caller,
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurface
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
              TextButton(
                onClick = onDeclineCall,
                modifier = Modifier.weight(1f)
              ) {
                Text("Decline")
              }
              Button(
                onClick = onAcceptCall,
                modifier = Modifier.weight(1f)
              ) {
                Text("Accept")
              }
            }
          }
        }
      }

      Button(
        onClick = onStartCall,
        modifier = Modifier.fillMaxWidth()
      ) {
        Text("Start Voice Call")
      }
    }
  }

  @Composable
  private fun TransfersInline(
    transferStatus: String,
    received: Int,
    receiverActive: Boolean,
    onStartReceiver: () -> Unit,
    onStopReceiver: () -> Unit,
    onPickFiles: () -> Unit,
    modifier: Modifier = Modifier
  ) {
    Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        StatCardInline(
          label = "Received",
          value = received.toString(),
          color = MaterialTheme.colorScheme.primaryContainer,
          textColor = MaterialTheme.colorScheme.onPrimaryContainer,
          modifier = Modifier.weight(1f)
        )
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Text(
              text = "Secure File Receiver",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface
            )
            Surface(
              color = if (receiverActive) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant
            ) {
              Text(
                text = if (receiverActive) "Active" else "Inactive",
                style = MaterialTheme.typography.labelLarge,
                color = if (receiverActive) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
              )
            }
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = if (receiverActive) onStopReceiver else onStartReceiver,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (receiverActive) "Stop Receiver" else "Start Receiver")
            }
          }
          Text(
            text = transferStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Send File",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Text(
            text = "Select files from your device to share securely with a connected peer.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          Button(
            onClick = onPickFiles,
            modifier = Modifier.fillMaxWidth()
          ) {
            Text("Choose Files to Send")
          }
        }
      }

      Text(
        text = "Transfer History",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface
      )
      Surface(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
      ) {
        Column(
          modifier = Modifier.padding(20.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          Text(
            text = "No transfer history yet",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }
  }

  @Composable
  private fun StatCardInline(
    label: String,
    value: String,
    color: Color,
    textColor: Color,
    modifier: Modifier = Modifier
  ) {
    Card(
      modifier = modifier.fillMaxWidth()
    ) {
      Column(
        modifier = Modifier.padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Text(
          text = value,
          style = MaterialTheme.typography.headlineSmall,
          color = textColor
        )
        Text(
          text = label,
          style = MaterialTheme.typography.bodySmall,
          color = textColor
        )
      }
    }
  }

  @Composable
  private fun PortalInline(
    portalRunning: Boolean,
    portalAddress: String,
    onTogglePortal: () -> Unit,
    modifier: Modifier = Modifier
  ) {
    Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(24.dp),
          verticalArrangement = Arrangement.spacedBy(16.dp),
          horizontalAlignment = Alignment.CenterHorizontally
        ) {
          Text(
            text = if (portalRunning) "Portal Active" else "Portal Stopped",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Text(
            text = if (portalRunning) "Share this address with devices on your local network" else "Start the portal to share files via browser",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Portal Address",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          if (portalAddress.isNotBlank()) {
            Surface(
              modifier = Modifier.fillMaxWidth(),
              color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
              Column(
                modifier = Modifier.padding(12.dp)
              ) {
                Text(
                  text = portalAddress,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface
                )
              }
            }
          } else {
            Text(
              text = "Start the portal to see the address",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = onTogglePortal,
              modifier = Modifier.weight(1f)
            ) {
              Text(if (portalRunning) "Stop Portal" else "Start Portal")
            }
          }
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Security Notice",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          Text(
            text = "The portal uses a self-signed TLS certificate. Clients must accept the certificate before downloading. Only share this address with trusted devices on your local network.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }
  }

  @Composable
  private fun SettingsInline(
    trustedPeers: List<Pair<String, String>>,
    onTrustPeer: (String, String) -> Unit,
    onForgetPeer: (String) -> Unit,
    trustedLabelInput: String,
    onLabelChange: (String) -> Unit,
    trustedFingerprintInput: String,
    onFingerprintChange: (String) -> Unit,
    onAddTrusted: () -> Unit,
    modifier: Modifier = Modifier
  ) {
    Column(
      modifier = modifier.fillMaxSize().padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Trusted Peers",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          Text(
            text = "Verify fingerprints out of band before trusting a peer for secure calls and transfers.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
          if (trustedPeers.isEmpty()) {
            Text(
              text = "No trusted peers yet.",
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          } else {
            LazyColumn(
              modifier = Modifier.fillMaxWidth(),
              verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
              items(trustedPeers, key = { it.first }) { (fingerprint, label) ->
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = label,
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                      text = "${fingerprint.take(16)}...",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                  }
                  TextButton(onClick = { onForgetPeer(fingerprint) }) {
                    Text("Forget")
                  }
                }
              }
            }
          }
        }
      }

      Card(
        modifier = Modifier.fillMaxWidth()
      ) {
        Column(
          modifier = Modifier.padding(16.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
          Text(
            text = "Add Trusted Peer",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
          )
          OutlinedTextField(
            value = trustedLabelInput,
            onValueChange = onLabelChange,
            label = { Text("Peer label") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
          OutlinedTextField(
            value = trustedFingerprintInput,
            onValueChange = onFingerprintChange,
            label = { Text("SHA-256 fingerprint (64 hex chars)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Button(
              onClick = onAddTrusted,
              enabled = trustedFingerprintInput.matches(Regex("(?i)^[0-9a-f]{64}$")) && trustedLabelInput.isNotBlank(),
              modifier = Modifier.weight(1f)
            ) {
              Text("Trust Peer")
            }
          }
          Text(
            text = "Only trust fingerprints you verified through an out-of-band channel (QR code, in-person, etc.).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }
  }

  private fun String.capitalize(): String = if (isEmpty()) this else this[0].uppercase() + substring(1)

  // ===== Existing methods (unchanged) =====

  private fun requestWifiDirectPermissions(discover: Boolean = true, afterReady: (() -> Unit)? = null) {
    val required = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    val action: () -> Unit = { startWifiDirect(discover); afterReady?.invoke(); Unit }
    if (missing.isEmpty()) action()
    else {
      pendingWifiPermissionAction = action
      wifiPermissionRequest.launch(missing.toTypedArray())
    }
  }

  private fun startWifiDirect(discover: Boolean = true) {
    if (wifiDirectController == null) {
      wifiDirectController = WifiDirectController(
        this,
        onPeersChanged = { peers -> runOnUiThread { wifiPeers.clear(); wifiPeers.addAll(peers) } },
        onConnectionChanged = { info: WifiP2pInfo -> runOnUiThread {
          AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, info.groupFormed)
          wifiGroupOwnerAddress = if (info.groupFormed) info.groupOwnerAddress?.hostAddress.orEmpty() else ""
          isWifiGroupOwner = info.groupFormed && info.isGroupOwner
          if (info.groupFormed) {
            wifiConnectionPending = false
            // Both group owner and client must advertise a live receiver: either device
            // can be the destination of a file transfer.
            startSecureReceive()
          } else {
            stopSecureReceive()
          }
          wifiStatus = when {
            info.groupFormed && info.isGroupOwner -> "Connected • this device is the Wi-Fi Direct host"
            info.groupFormed -> "Connected • group owner $wifiGroupOwnerAddress"
            wifiConnectionPending || pendingPortalUrl.isNotBlank() -> "Connecting to the Pulsemesh Wi-Fi Direct group…"
            else -> "Wi-Fi Direct not connected"
          }
          if (info.groupFormed && pendingPortalUrl.isNotBlank()) openPendingPortal()
          if (!info.groupFormed && pendingPortalUrl.isBlank()) wifiPairingQr = ""
        } },
        onGroupInfo = { group: WifiP2pGroup? -> runOnUiThread {
          if (group != null) wifiGroupOwnerMac = group.owner?.deviceAddress.orEmpty()
          else if (!wifiConnectionPending) wifiGroupOwnerMac = ""
          publishWifiPairingQr(group)
        } },
        onStatus = { message -> runOnUiThread {
          if (message.contains("failed", ignoreCase = true) ||
              message.contains("timed out", ignoreCase = true) ||
              message.contains("remains busy", ignoreCase = true)) {
            wifiConnectionPending = false
            AdaptiveTransportRuntime.recordFailure(MeshTransport.WIFI_DIRECT)
          }
          wifiStatus = message
        } }
      )
    }
    runCatching { wifiDirectController?.start(); if (discover) wifiDirectController?.discoverPeers() }
      .onFailure { wifiStatus = it.message ?: "Could not start Wi-Fi Direct" }
  }

  private fun saveDeviceName() {
    runCatching {
      deviceName = DeviceNameStore(this).set(deviceName)
      CallSession.updateAdvertisedDeviceName(deviceName)
      refreshAdvertisement()
      pairingStatus = "Device name saved and discovery advertisement refreshed"
      status = "Your device is now advertised as $deviceName"
    }.onFailure { pairingStatus = it.message ?: "Could not save device name" }
  }

  private fun respondToPairing(approved: Boolean) {
    val request = pendingPairingRequest
    val decision = pendingPairingDecision
    pendingPairingDecision = null
    pendingPairingRequest = null
    if (approved && request != null) {
      runCatching {
        TrustedPeerRegistry(this).trustPeerAfterUserConfirmation(request.fingerprint, request.deviceName)
        val entry = request.fingerprint.lowercase() to request.deviceName
        val index = trustedPeers.indexOfFirst { it.first.equals(request.fingerprint, true) }
        if (index >= 0) trustedPeers[index] = entry else trustedPeers.add(entry)
        trustedPeerFingerprint = request.fingerprint.lowercase()
        selectedCallPeerFingerprint = request.fingerprint.lowercase()
      }.onFailure {
        pairingStatus = it.message ?: "Could not save the confirmed device identity"
        decision?.invoke(false)
        return
      }
    }
    decision?.invoke(approved)
    pairingStatus = if (approved) "Pairing approved. The device is now trusted and ready for secure connections." else "Pairing declined"
  }

  private fun pairDiscoveredPeer(peer: DiscoveredCallPeer, pairingMode: String = "manual") {
    val identity = identityKeyPair
    if (identity == null) { pairingStatus = "Secure device identity is unavailable"; return }
    pairingStatus = "Sending a signed pairing request to ${peer.label}…"
    lifecycleScope.launch {
      runCatching {
        val remoteName = withContext(Dispatchers.IO) {
          PairingRequestServer.requestPairing(
            peer.host, DeviceNameStore(this@MainActivity).get(), identity, peer.fingerprint,
            peer.pairingPort, pairingMode
          )
        }
        TrustedPeerRegistry(this@MainActivity).trustPeerAfterUserConfirmation(peer.fingerprint, remoteName)
        val index = trustedPeers.indexOfFirst { it.first.equals(peer.fingerprint, true) }
        val entry = peer.fingerprint.lowercase() to remoteName
        if (index >= 0) trustedPeers[index] = entry else trustedPeers.add(entry)
        trustedPeerFingerprint = peer.fingerprint.lowercase()
        selectedCallPeerFingerprint = peer.fingerprint.lowercase()
        pairingStatus = "Paired with $remoteName. Identity verified and saved on both devices."
      }.onFailure { pairingStatus = it.message ?: "Device pairing failed" }
    }
  }

  private fun startShakePairing() {
    if (identityKeyPair == null) {
      shakePairingStatus = "Secure device identity is unavailable"
      return
    }
    shakeDetector?.close()
    shakePairingTimeoutJob?.cancel()
    shakePairingArmedUntilMs = System.currentTimeMillis() + SHAKE_PAIRING_WINDOW_MS
    shakePairingArmed = true
    shakePairingStatus = "Armed for 20 seconds. Arm the other phone too, then shake both phones."
    shakeDetector = ShakeGestureDetector(this) {
      runOnUiThread {
        if (!isShakePairingArmed()) return@runOnUiThread
        shakeDetector?.close()
        shakeDetector = null
        val eligible = CallSession.discoveredPeers.value.filterNot { peer ->
          trustedPeers.any { it.first.equals(peer.fingerprint, true) }
        }
        when (eligible.size) {
          0 -> shakePairingStatus = "Shake detected, but no untrusted Pulsemesh peer is discovered. Scan both phones and arm again."
          1 -> {
            shakePairingStatus = "Shake detected. Sending a signed shake-pairing challenge to ${eligible.single().label}…"
            pairDiscoveredPeer(eligible.single(), "shake")
          }
          else -> shakePairingStatus = "Shake detected, but ${eligible.size} untrusted peers are nearby. Use Add device to choose the intended peer."
        }
      }
    }.also { detector ->
      if (!detector.start()) {
        detector.close()
        shakeDetector = null
        shakePairingArmed = false
        shakePairingArmedUntilMs = 0L
        shakePairingStatus = "This device has no usable accelerometer; use Add device instead."
      }
    }
    shakePairingTimeoutJob = lifecycleScope.launch {
      delay(SHAKE_PAIRING_WINDOW_MS)
      if (isShakePairingArmed()) {
        disarmShakePairing()
        shakePairingStatus = "Shake-pairing window expired. Arm both phones again."
      }
    }
  }

  private fun isShakePairingArmed(): Boolean =
    shakePairingArmed && System.currentTimeMillis() <= shakePairingArmedUntilMs

  private fun disarmShakePairing() {
    shakePairingArmed = false
    shakePairingArmedUntilMs = 0L
    shakeDetector?.close()
    shakeDetector = null
    shakePairingTimeoutJob?.cancel()
    shakePairingTimeoutJob = null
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
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
      ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
    ) {
      legacyStoragePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
      return
    }
    // Keep the authenticated transfer encrypted in private staging, then publish a decrypted
    // playable copy to the public Internal storage/Pulsemesh folder.
    TransferSession.startReceiver(
      this,
      outputDir = sharedDirectory,
      trustedFingerprintsProvider = { TrustedPeerRegistry(this).trustedFingerprints().toSet() },
      cipher = sharedFileCipher,
      onFileComplete = { encryptedFile ->
        runOnUiThread {
          lifecycleScope.launch {
            val published = withContext(Dispatchers.IO) { publishReceivedFile(encryptedFile) }
            refreshLocalSharedFiles()
            wifiStatus = published.fold(
              onSuccess = { "Received and saved to Internal storage/Pulsemesh/${it.name}" },
              onFailure = { "Received securely, but could not publish playable file: ${it.message ?: "storage error"}" }
            )
          }
        }
      }
    )
    wifiStatus = TransferSession.state.value.status
  }

  private fun publishReceivedFile(encryptedFile: File): Result<File> = runCatching {
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(encryptedFile.extension.lowercase())
      ?: "application/octet-stream"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, encryptedFile.name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pulsemesh/")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }
      // Publish into the media-specific collection so music and video players index
      // the received item immediately; other document types go into Downloads.
      val collection = when {
        mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
      }
      val uri = contentResolver.insert(collection, values)
        ?: error("Android could not create the public Pulsemesh media entry")
      try {
        contentResolver.openOutputStream(uri, "w")?.use { output ->
          encryptedFile.inputStream().use { input ->
            sharedFileCipher.decrypt(input, output, encryptedFile.name.toByteArray())
          }
        } ?: error("Android could not open the public Pulsemesh file")
        contentResolver.update(uri, ContentValues().apply {
          put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
        File(Environment.getExternalStorageDirectory(), "Pulsemesh/${encryptedFile.name}")
      } catch (error: Exception) {
        contentResolver.delete(uri, null, null)
        throw error
      }
    } else {
      val directory = File(Environment.getExternalStorageDirectory(), "Pulsemesh").apply {
        check(isDirectory || mkdirs()) { "Could not create Internal storage/Pulsemesh" }
      }
      val output = File(directory, encryptedFile.name)
      val temporary = File(directory, "${encryptedFile.name}.receiving")
      try {
        encryptedFile.inputStream().use { input ->
          temporary.outputStream().use { target ->
            sharedFileCipher.decrypt(input, target, encryptedFile.name.toByteArray())
          }
        }
        check(temporary.renameTo(output)) { "Could not finalize public file" }
      } finally {
        temporary.delete()
      }
      MediaScannerConnection.scanFile(this, arrayOf(output.absolutePath), arrayOf(mime), null)
      output
    }
  }

  private fun stopSecureReceive() {
    TransferSession.stopReceiver(this)
    wifiStatus = "Authenticated file receiver stopped"
  }

  private fun sendSharedFile(file: File) = sendSharedFiles(listOf(file))

  private fun sendSharedFiles(files: List<File>, deleteAfterSend: Boolean = false) {
    val expectedFingerprint = trustedPeerFingerprint
    val host = resolveTrustedPeerHost(expectedFingerprint)
    if (host.isNullOrBlank() || expectedFingerprint.isBlank()) {
      wifiStatus = if (isWifiGroupOwner) {
        "Waiting for the selected trusted client. Confirm that its secure receiver is running and that both devices are connected."
      } else {
        "Cannot send yet: select a connected Wi-Fi Direct peer and its trusted fingerprint"
      }
      return
    }
    TransferSession.sendFiles(this, files, host, expectedFingerprint, sharedFileCipher, deleteAfterSend)
    wifiStatus = TransferSession.state.value.status
  }

  /**
   * Resolve the remote endpoint consistently for calls and file transfers.
   * A group owner targets the connected client; a group client targets the group owner.
   * The authenticated discovery beacon is preferred on the owner, with the Wi-Fi Direct
   * peer/ARP resolution as a fallback when broadcast discovery has not arrived yet.
   */
  private fun resolveTrustedPeerHost(fingerprint: String): String? {
    if (fingerprint.isBlank()) return null
    // A transfer beacon is tied to the receiver's public-key fingerprint and carries
    // its actual reachable address. Prefer it on both group-owner and group-client
    // devices; assuming the group-owner address is always the recipient breaks sends
    // when the selected trusted peer is a connected group client.
    val advertisedRecipient = TransferSession.peerAddress.takeIf {
      it.isNotBlank() &&
        TransferSession.peerFingerprint.equals(fingerprint, ignoreCase = true)
    }
    return advertisedRecipient ?: resolveSelectedPeerHost()
  }

  /** Resolve the selected peer on either side of the Wi-Fi Direct group. */
  private fun resolveSelectedPeerHost(): String? {
    if (wifiGroupOwnerAddress.isBlank()) return null
    if (!isWifiGroupOwner) {
      // Android supplies the group owner's reachable P2P IPv4 address in WifiP2pInfo.
      // A client does not need a separately selected peer MAC to route to that owner.
      // The trusted fingerprint is still enforced by the secure transfer handshake.
      return wifiGroupOwnerAddress
    }
    // The owner must address a connected client. Prefer the authenticated transfer
    // handshake address; use the selected peer MAC only as a fallback for ARP lookup.
    if (selectedCallPeerAddress.isBlank()) return null
    return resolveWifiDirectPeerIpv4(selectedCallPeerAddress)
  }

  /** The group owner learns a connected client's P2P address from the kernel ARP table. */
  private fun resolveWifiDirectPeerIpv4(macAddress: String): String? = runCatching {
    File("/proc/net/arp").useLines { lines ->
      lines.drop(1).mapNotNull { line ->
        val columns = line.trim().split(Regex("\\s+"))
        if (columns.size >= 4 &&
          columns[3].equals(macAddress, ignoreCase = true) &&
          columns[2] != "0x0") columns[0] else null
      }.firstOrNull { it.isNotBlank() && !it.startsWith("127.") }
    }
  }.getOrNull()

  private fun scanPortalQr() {
    wifiStatus = "Opening on-device QR scanner…"
    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
      qrScannerLauncher.launch(Intent(this, QrScannerActivity::class.java))
    } else {
      cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
    }
  }

  private fun handleScannedQr(rawValue: String) {
    val value = rawValue.trim()
    if (value.isBlank()) {
      wifiStatus = "The scanned QR code is empty"
      return
    }
    val pairing = runCatching { JSONObject(value) }.getOrNull()
    if (pairing?.optString("type") == "pulsemesh-wifi-pair-legacy" && pairing.optInt("version") == 1) {
      val url = pairing.optString("url")
      val uri = runCatching { Uri.parse(url) }.getOrNull()
      if (uri == null || uri.scheme != "http" || uri.host.isNullOrBlank() || uri.port !in 1..65535) {
        wifiStatus = "Legacy Pulsemesh pairing QR contains an invalid portal URL"
      } else {
        pendingPortalUrl = url
        wifiConnectionPending = true
        wifiStatus = "QR scanned. Discovering Wi-Fi Direct hosts; select the host device to finish joining."
        requestWifiDirectPermissions(discover = true)
      }
    } else if (pairing?.optString("type") == "pulsemesh-wifi-pair" && pairing.optInt("version") == 1) {
      val ssid = pairing.optString("ssid")
      val passphrase = pairing.optString("passphrase")
      val url = pairing.optString("url")
      val uri = runCatching { Uri.parse(url) }.getOrNull()
      if (uri == null || uri.scheme != "http" || uri.host.isNullOrBlank() ||
        ssid.isBlank() || passphrase.length !in 8..63) {
        wifiStatus = "Pulsemesh Wi-Fi pairing QR is invalid"
      } else {
        pendingPortalUrl = url
        wifiConnectionPending = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          wifiStatus = "QR scanned. Preparing Wi-Fi Direct connection…"
          requestWifiDirectPermissions(discover = false) {
            wifiDirectController?.connectWithCredentials(ssid, passphrase)
              ?: run {
                pendingPortalUrl = ""
                wifiConnectionPending = false
                wifiStatus = "Wi-Fi Direct controller could not start"
              }
          }
        } else {
          wifiStatus = "QR scanned. This Android version requires selecting the host from Wi-Fi Direct discovery."
          requestWifiDirectPermissions(discover = true)
        }
      }
    } else {
      val uri = runCatching { Uri.parse(value) }.getOrNull()
      if (uri != null && (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
          .onFailure { status = "No browser is available to open the portal link" }
      } else {
        wifiStatus = "QR code is not a valid Pulsemesh pairing code or portal URL"
      }
    }
  }

  /** Resolve the owner address from the actual P2P interface; OEMs vary interface names/subnets. */
  private fun resolveWifiDirectHostIpv4(): String? {
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
    val addresses = interfaces.filter { network ->
      runCatching { network.isUp && !network.isLoopback && network.name.contains("p2p", ignoreCase = true) }.getOrDefault(false)
    }.flatMap { network -> runCatching { network.inetAddresses.toList() }.getOrDefault(emptyList()) }
      .filterIsInstance<Inet4Address>().filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
      .mapNotNull { it.hostAddress }
    if (addresses.isNotEmpty()) return addresses.first()
    return portal.getLocalIpv4Addresses().firstOrNull { it.startsWith("192.168.49.") }
  }

  /** Local P2P address used to force the verification socket onto Wi-Fi Direct. */
  private fun resolveWifiDirectClientIpv4(): Inet4Address? {
    val interfaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }.getOrDefault(emptyList())
    return interfaces.asSequence().filter { network ->
      runCatching { network.isUp && !network.isLoopback && network.name.contains("p2p", ignoreCase = true) }.getOrDefault(false)
    }.flatMap { network -> runCatching { network.inetAddresses.toList().asSequence() }.getOrDefault(emptySequence()) }
      .filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
  }
  private fun publishWifiPairingQr(group: WifiP2pGroup?) {
    // A null group is the explicit host-created callback used by the Android 8/9 fallback.
    // If Android supplies group metadata, never publish a host QR from a client device.
    if (group != null && !group.isGroupOwner) return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
      lifecycleScope.launch {
        runCatching {
          if (!portalRunning) {
            portal.start()
            portalRunning = true
          }
          var hostAddress: String? = null
          repeat(30) {
            if (hostAddress == null) {
              hostAddress = resolveWifiDirectHostIpv4()
              if (hostAddress == null) delay(400)
            }
          }
          val resolvedHost = hostAddress ?: error("Wi-Fi Direct host interface is not visible yet. Keep the group active and retry QR.")
          val url = "http://$resolvedHost:${portal.actualPort}/?token=${portal.accessToken}"
          portalAddress = url
          wifiPairingQr = JSONObject()
            .put("type", "pulsemesh-wifi-pair-legacy")
            .put("version", 1)
            .put("url", url)
            .toString()
          wifiStatus = "Wi-Fi Direct host ready. Scan this QR, then select this host from Wi-Fi Direct discovery."
        }.onFailure {
          wifiPairingQr = ""
          wifiStatus = it.message ?: "Could not prepare legacy Wi-Fi Direct pairing QR"
        }
      }
      return
    }
    if (group == null || !group.isGroupOwner) return
    val ssid = runCatching { group.networkName }.getOrNull().orEmpty()
    val passphrase = runCatching { group.passphrase }.getOrNull().orEmpty()
    if (ssid.isBlank() || passphrase.length !in 8..63) {
      wifiStatus = "Wi-Fi Direct group is active, but Android did not expose valid QR credentials"
      return
    }
    lifecycleScope.launch {
      runCatching {
        if (!portalRunning) {
          portal.start()
          portalRunning = true
        }
        var hostAddress: String? = null
        repeat(30) {
          if (hostAddress == null) {
            hostAddress = resolveWifiDirectHostIpv4()
            if (hostAddress == null) delay(400)
          }
        }
        val resolvedHost = hostAddress ?: error("Wi-Fi Direct host interface is not visible yet. Keep the group active and retry QR.")
        val url = "http://$resolvedHost:${portal.actualPort}/?token=${portal.accessToken}"
        portalAddress = url
        wifiPairingQr = JSONObject()
          .put("type", "pulsemesh-wifi-pair")
          .put("version", 1)
          .put("ssid", ssid)
          .put("passphrase", passphrase)
          .put("url", url)
          .toString()
        refreshAdvertisement()
        wifiStatus = "Wi-Fi Direct host ready • $resolvedHost. Scan this QR from the second device."
      }.onFailure {
        wifiPairingQr = ""
        wifiStatus = it.message ?: "Could not prepare Wi-Fi Direct pairing QR"
      }
    }
  }

  private fun openPendingPortal() {
    val url = pendingPortalUrl
    pendingPortalUrl = ""
    val uri = runCatching { Uri.parse(url) }.getOrNull()
    if (uri == null || uri.scheme != "http" || uri.host.isNullOrBlank() || uri.port !in 1..65535) {
      pendingPortalUrl = ""
      wifiStatus = "Pairing QR contains an invalid portal address"
      return
    }
    lifecycleScope.launch {
      wifiStatus = "Wi-Fi Direct group formed. Verifying the host portal…"
      val reachable = withContext(Dispatchers.IO) {
        repeat(30) {
          val success = runCatching {
            java.net.Socket().use { socket ->
              resolveWifiDirectClientIpv4()?.let { socket.bind(java.net.InetSocketAddress(it, 0)) }
              socket.connect(java.net.InetSocketAddress(uri.host, uri.port), 2_000)
              socket.soTimeout = 2_000
              val token = uri.getQueryParameter("token").orEmpty()
              if (token.isBlank()) error("Pairing URL has no portal token")
              val request = "GET /?token=$token HTTP/1.1\r\nHost: " + uri.host + "\r\nConnection: close\r\n\r\n"
              socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
              socket.getOutputStream().flush()
              socket.getInputStream().bufferedReader().readLine().orEmpty().startsWith("HTTP/1.1 200")
            }
          }.getOrDefault(false)
          if (success) return@withContext true
          delay(700)
        }
        false
      }
      pendingPortalUrl = ""
      if (reachable) {
        wifiStatus = "Connected to host and portal verified. Opening Pulsemesh local portal…"
        runCatching {
          startActivity(Intent(this@MainActivity, PortalBrowserActivity::class.java)
            .putExtra(PortalBrowserActivity.EXTRA_URL, uri.toString()))
        }.onFailure { wifiStatus = "Connected to host, but the local portal could not be opened: ${it.message ?: "unknown error"}" }
      } else {
        wifiStatus = "Wi-Fi Direct group formed, but host portal verification failed. Check that both devices show the same group."
      }
    }
  }

  private fun togglePortal() {    if (portalRunning) {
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
        "http://$it:${portal.actualPort}/?token=${portal.accessToken}"
      }.ifBlank { "Portal running; no LAN IPv4 address found" }
      portalRunning = true
      refreshAdvertisement()
      status = "Portal active on local network. The read-only link contains an access token; share it only with trusted devices on the same Wi-Fi network."
    }.onFailure {
      status = it.message ?: "Could not start the local browser portal"
      portalRunning = false
    }
  }

  private fun copyToClipboard(label: String, value: String) {
    if (value.isBlank()) {
      status = "Nothing to copy"
      return
    }
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    clipboard.setPrimaryClip(android.content.ClipData.newPlainText(label, value))
    status = "$label copied to clipboard"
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
      current.start(localPeerShortId(), capabilities, battery, deviceName)
    }.onFailure {
      status = "BLE advertising unavailable: " + (it.message ?: "permission or adapter error")
    }
  }

  private fun localPeerShortId(): Int = computeLocalPeerShortId(this)

  private fun copySelectedFiles(uris: List<Uri>, sendAfterImport: Boolean = false) {
    lifecycleScope.launch {
      val result = withContext(Dispatchers.IO) {
        val selectedFiles = mutableListOf<File>()
        val errors = mutableListOf<String>()
        for (uri in uris) {
          var temporary: File? = null
          try {
            val suppliedName = queryDisplayName(uri) ?: "shared-file"
            val safeName = suppliedName.substringAfterLast('/').substringAfterLast('\\')
              .replace(Regex("[^A-Za-z0-9._ -]"), "_").take(120).ifBlank { "shared-file" }
            val input = contentResolver.openInputStream(uri) ?: error("Cannot open selected file")
            if (sendAfterImport) {
              // Send directly from one app-private staging copy. The transfer protocol
              // encrypts every frame, so encrypting this file at rest first would add a
              // complete extra read/write pass and then require decrypting it while sending.
              val staging = File(cacheDir, "pulsemesh-send-${UUID.randomUUID()}-$safeName")
              temporary = staging
              input.use { source -> staging.outputStream().use { target -> source.copyTo(target, 256 * 1024) } }
              selectedFiles += staging
            } else {
              var destination = File(sharedDirectory, safeName)
              var suffix = 1
              while (destination.exists()) {
                val stem = safeName.substringBeforeLast('.', safeName)
                val extension = safeName.substringAfterLast('.', "").let { if (it == safeName) "" else ".$it" }
                destination = File(sharedDirectory, "$stem ($suffix)$extension")
                suffix++
              }
              val plainTemporary = File(filesDir, "share-import-${UUID.randomUUID()}.plain")
              val encryptedTemporary = File(sharedDirectory, "${destination.name}.encrypting")
              try {
                input.use { source ->
                  plainTemporary.outputStream().use { target -> source.copyTo(target, 256 * 1024) }
                }
                sharedFileCipher.encrypt(
                  plaintext = plainTemporary.inputStream(),
                  ciphertext = encryptedTemporary.outputStream(),
                  aad = safeName.toByteArray(),
                  plaintextSize = plainTemporary.length()
                )
                check(encryptedTemporary.renameTo(destination)) { "Could not finalize encrypted file" }
                selectedFiles += destination
              } finally {
                plainTemporary.delete()
                encryptedTemporary.delete()
              }
            }
          } catch (error: Exception) {
            temporary?.delete()
            errors += error.message ?: "File copy failed"
          }
        }
        selectedFiles to errors
      }
      status = if (sendAfterImport) {
        "Prepared ${result.first.size} file(s) for direct secure sending" +
          if (result.second.isEmpty()) "" else "; ${result.second.size} could not be opened"
      } else if (result.second.isEmpty()) {
        "Added ${result.first.size} file(s) to the local share folder"
      } else {
        "Added ${result.first.size} file(s); ${result.second.size} could not be copied"
      }
      if (!sendAfterImport) {
        refreshLocalSharedFiles()
        refreshAdvertisement()
      }
      if (sendAfterImport && result.first.isNotEmpty()) {
        sendSharedFiles(result.first, deleteAfterSend = true)
      }
    }
  }
  private fun refreshLocalSharedFiles() {
    localSharedFiles = sharedDirectory.listFiles()
      ?.filter { it.isFile && !it.name.endsWith(".encrypting") && !it.name.endsWith(".plain") }
      ?.sortedByDescending { it.lastModified() }
      ?: emptyList()
  }

  private fun deleteLocalSharedFile(file: File) {
    if (file.parentFile != sharedDirectory || !file.isFile) return
    val deleted = runCatching { file.delete() }.getOrDefault(false)
    refreshLocalSharedFiles()
    status = if (deleted) "Deleted ${file.name}" else "Could not delete ${file.name}"
    refreshAdvertisement()
  }

  private fun openLocalSharedFile(file: File) {
    if (file.parentFile != sharedDirectory || !file.isFile) {
      status = "File is no longer available"
      refreshLocalSharedFiles()
      return
    }
    lifecycleScope.launch {
      val result = runCatching {
        val openDirectory = File(cacheDir, "pulsemesh-open").apply { mkdirs() }
        val safeName = file.name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val plain = File(openDirectory, safeName)
        withContext(Dispatchers.IO) {
          file.inputStream().use { input ->
            plain.outputStream().use { output ->
              sharedFileCipher.decrypt(input, output, file.name.toByteArray())
            }
          }
        }
        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", plain)
        val mime = MimeTypeMap.getSingleton()
          .getMimeTypeFromExtension(plain.extension.lowercase()) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
          .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(intent)
      }
      result.onFailure { error ->
        status = "Could not open ${file.name}: ${error.message ?: error.javaClass.simpleName}"
      }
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
      }, onScanError = { code -> runOnUiThread { AdaptiveTransportRuntime.setAvailability(MeshTransport.BLE, false); status = "BLE scan failed (code " + code + ")" } }).also { it.start(); AdaptiveTransportRuntime.setAvailability(MeshTransport.BLE, true) }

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
          it.start(localPeerShortId(), capabilities, battery, deviceName)
        }
        status = "Scanning and advertising for nearby Pulsemesh devices…"
      }
    }.onFailure { status = it.message ?: "Could not start Bluetooth discovery" }
  }

  override fun onStart() {
    super.onStart()
    // onStop() closes and clears the lifecycle-bound controller. Always recreate it
    // when returning to the foreground; otherwise Wi-Fi Direct silently stays offline
    // until the user manually starts another discovery action.
    if (hasWifiPermission()) {
      runCatching { startWifiDirect(discover = false) }
        .onFailure { wifiStatus = it.message ?: "Could not restore Wi-Fi Direct" }
    }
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

  private fun startVoiceCallToSelectedPeer() {
    if (!hasRecordAudio()) {
      pendingVoiceAction = { startVoiceCallToSelectedPeer() }
      recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
      return
    }

    // Prefer the explicitly selected call-discovery identity. If UDP discovery is unavailable,
    // fall back to the trusted Wi-Fi Direct peer selected in the connection panel.
    val fingerprint = selectedCallPeerFingerprint.takeIf { it.isNotBlank() }
      ?: trustedPeerFingerprint
    if (fingerprint.isBlank()) {
      status = "Select a trusted peer before placing a secure call"
      return
    }
    val peer = CallSession.discoveredPeers.value.firstOrNull {
      it.fingerprint.equals(fingerprint, ignoreCase = true)
    }
    val host = peer?.host ?: resolveTrustedPeerHost(fingerprint)
    if (host.isNullOrBlank()) {
      status = "Selected device is connected but its Wi-Fi Direct address is not available yet. Reconnect or rescan."
      return
    }
    val trusted = runCatching {
      TrustedPeerRegistry(this).trustedFingerprints().any { it.equals(fingerprint, ignoreCase = true) }
    }.getOrDefault(false)
    if (!trusted) {
      status = "Verify and trust this device's fingerprint before placing a secure call"
      return
    }
    if (CallSession.callPeer(host, fingerprint)) {
      status = "Calling " + (peer?.label ?: selectedCallPeerName.ifBlank { host }) + " at " + host + "…"
    } else {
      status = CallSession.state.value.status
    }
  }

  private fun acceptIncomingCall(incoming: IncomingCall) {
    if (!hasRecordAudio()) {
      // Keep the invitation pending while Android displays its runtime permission dialog.
      // Accept only after the user grants microphone access.
      pendingVoiceAction = {
        if (hasRecordAudio()) CallSession.accept(this, incoming)
        else status = "Microphone permission is required to accept calls"
      }
      status = "Allow microphone access to answer this secure call"
      recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
      return
    }
    CallSession.accept(this, incoming)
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
    val fingerprint = trustedPeerFingerprint
    val host = resolveTrustedPeerHost(fingerprint)
    if (host.isNullOrBlank() || fingerprint.isBlank()) {
      status = if (isWifiGroupOwner) {
        "Select a connected trusted client and wait for its secure receiver to advertise"
      } else {
        "Select a connected Wi-Fi Direct peer and its verified fingerprint first"
      }
      return
    }
    sendFilePicker.launch(arrayOf("*/*"))
  }

  override fun onStop() {
    wifiDirectController?.close()
    wifiDirectController = null
    scanner?.stop()
    advertiser?.stop()
    AdaptiveTransportRuntime.setAvailability(MeshTransport.BLE, false)
    AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, false)
    peerExpiryJob?.cancel()
    peerExpiryJob = null
    super.onStop()
  }

  override fun onDestroy() {
    disarmShakePairing()
    pairingServer?.close()
    pairingServer = null
    wifiDirectController?.close()
    wifiDirectController = null
    scanner?.stop()
    AdaptiveTransportRuntime.setAvailability(MeshTransport.BLE, false)
    AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, false)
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
    private const val SHAKE_PAIRING_WINDOW_MS = 20_000L
  }
}
