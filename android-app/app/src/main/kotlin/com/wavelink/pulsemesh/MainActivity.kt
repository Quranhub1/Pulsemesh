package com.wavelink.pulsemesh

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
  private val discovered = mutableStateListOf<DiscoveredPeer>()
  private val wifiPeers = mutableStateListOf<WifiP2pDevice>()
  private val nearbyEndpoints = mutableStateListOf<Pair<String, String>>()
  private var nearbyPendingRequest by mutableStateOf<Triple<String, String, String>?>(null)
  private var nearbyTransport: NearbyConnectionsTransport? = null
  private val trustedPeers = mutableStateListOf<Pair<String, String>>()
  private var wifiDirectController: WifiDirectController? = null
  private var wifiStatus by mutableStateOf("Wi-Fi Direct not started")
  private var networkStatus by mutableStateOf("Network status: detecting")
  private var networkMonitor: ConnectivityNetworkMonitor? = null
  private var networkMonitorJob: Job? = null
  private var wifiGroupOwnerAddress by mutableStateOf("")
  private var wifiPairingQr by mutableStateOf("")
  private var pendingPortalUrl = ""
  private var pendingWifiPermissionAction: (() -> Unit)? = null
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
    val bluetoothGranted = grants.filterKeys { it != Manifest.permission.NEARBY_WIFI_DEVICES }.values.all { it }
    if (bluetoothGranted) startBleScan() else status = "Bluetooth permissions were not granted; native Wi-Fi Direct remains available"
  }
  private val wifiPermissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
    if (grants.values.all { it }) { startWifiDirect(); pendingWifiPermissionAction?.invoke() } else wifiStatus = "Nearby Wi-Fi permission was not granted"
    pendingWifiPermissionAction = null
  }
  private val filePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    if (uris.isNotEmpty()) copySelectedFiles(uris)
  }
  private val sendFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri != null) copySelectedFiles(listOf(uri), sendAfterImport = true)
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
      MaterialTheme(
        colorScheme = darkColorScheme(
          primary = Color(0xFF27D7C0),
          onPrimary = Color(0xFF06201E),
          secondary = Color(0xFF5B9CFF),
          onSecondary = Color.White,
          tertiary = Color(0xFFFFB86B),
          background = Color(0xFF081426),
          surface = Color(0xFF101D35),
          onSurface = Color(0xFFF2F6FF),
          onSurfaceVariant = Color(0xFFB8C8DD)
        )
      ) {
        PulsemeshNavigation(
          status = status,
          identityFingerprint = identityFingerprint,
          wifiStatus = wifiStatus,
          networkStatus = networkStatus,
          wifiGroupOwnerAddress = wifiGroupOwnerAddress,
          isWifiGroupOwner = isWifiGroupOwner,
          callStatus = callUiState.status,
          incomingCall = callUiState.incoming,
          transferStatus = transferUi.status + if (transferUi.received > 0) " • received " + transferUi.received else "",
          receivedCount = transferUi.received,
          receiverActive = receiverActive,
          wifiPeers = wifiPeers.toList(),
          nearbyEndpoints = nearbyEndpoints.toList(),
          nearbyPendingRequest = nearbyPendingRequest,
          onConnectNearby = { endpointId -> nearbyTransport?.requestConnection("Pulsemesh", endpointId) },
          onAcceptNearby = { endpointId -> nearbyTransport?.acceptConnection(endpointId); nearbyPendingRequest = null },
          onRejectNearby = { endpointId -> nearbyTransport?.rejectConnection(endpointId); nearbyPendingRequest = null },
          discoveredPeers = discovered.map { peer ->
            PulsemeshPeerUiItem(
              peer.deviceAddress,
              "Pulsemesh " + peer.peerShortId.toUInt().toString(16).takeLast(6),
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
          onConnectWifi = { device -> wifiDirectController?.connect(device) },
          onTrustLabelChange = { trustedPeerLabelInput = it },
          onTrustFingerprintChange = { trustedFingerprintInput = it.trim() },
          onTrust = { trustEnteredPeer() },
          onSelectTrusted = { trustedPeerFingerprint = it },
          onForgetTrusted = { forgetTrustedPeer(it) },
          onForgetSelected = { forgetSelectedPeer() },
          onPickFiles = { filePicker.launch(arrayOf("*/*")) },
          onStartReceiver = { startSecureReceive() },
          onStopReceiver = { stopSecureReceive() },
          onSendFiles = { sendSharedFiles() },
          onTogglePortal = { togglePortal() },
          onToggleRelay = { toggleRelayNode() },
          onRelayPeerChange = { relayPeerInput = it },
          onAddRelayPeer = { addRelayPeer() },
          onRemoveRelayPeer = { removeRelayPeer(it) },
          onMessageKeyChange = { messageKeyInput = it },
          onMessageChange = { messageInput = it },
          onBroadcast = { sendBroadcastMessage() },
          onCall = { startVoiceCallToGroupOwner() },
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

      if (isWifiGroupOwner) {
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
              text = if (receiverActive) "Receiver active — waiting for incoming transfers" else "Start the receiver on this device to accept files",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        }
      } else {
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
              text = "Select a trusted peer, then send a file securely over Wi-Fi Direct",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant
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
    if (missing.isEmpty()) { startWifiDirect(discover); afterReady?.invoke() }
    else { pendingWifiPermissionAction = { startWifiDirect(discover); afterReady?.invoke() }; wifiPermissionRequest.launch(missing.toTypedArray()) }
  }

  private fun startWifiDirect(discover: Boolean = true) {
    if (wifiDirectController == null) {
      wifiDirectController = WifiDirectController(
        this,
        onPeersChanged = { peers -> runOnUiThread { wifiPeers.clear(); wifiPeers.addAll(peers) } },
        onConnectionChanged = { info: WifiP2pInfo -> runOnUiThread {
          wifiGroupOwnerAddress = if (info.groupFormed) info.groupOwnerAddress?.hostAddress.orEmpty() else ""
          isWifiGroupOwner = info.groupFormed && info.isGroupOwner
          wifiStatus = if (info.groupFormed) "Wi-Fi Direct connected" else "Wi-Fi Direct not connected"
          if (info.groupFormed && pendingPortalUrl.isNotBlank()) openPendingPortal()
          if (!info.groupFormed) wifiPairingQr = ""
        } },
        onGroupInfo = { group: WifiP2pGroup? -> runOnUiThread { publishWifiPairingQr(group) } },
        onStatus = { message -> runOnUiThread { wifiStatus = message } }
      )
    }
    runCatching { wifiDirectController?.start(); if (discover) wifiDirectController?.discoverPeers() }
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

  private fun scanPortalQr() {
    wifiStatus = "Opening camera scanner…"
    val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(this, options).startScan()
      .addOnSuccessListener { barcode ->
        val value = barcode.rawValue?.trim().orEmpty()
        val pairing = runCatching { JSONObject(value) }.getOrNull()
        if (pairing?.optString("type") == "pulsemesh-wifi-pair" && pairing.optInt("version") == 1) {
          val ssid = pairing.optString("ssid")
          val passphrase = pairing.optString("passphrase")
          val url = pairing.optString("url")
          val uri = runCatching { Uri.parse(url) }.getOrNull()
          if (uri == null || uri.scheme != "http" || uri.host.isNullOrBlank() || ssid.isBlank() || passphrase.length !in 8..63) {
            status = "Pulsemesh Wi-Fi pairing QR is invalid"
          } else {
            pendingPortalUrl = url
            wifiStatus = "QR scanned. Preparing Wi-Fi Direct connection…"
            requestWifiDirectPermissions(discover = false) {
              wifiDirectController?.connectWithCredentials(ssid, passphrase)
                ?: run { pendingPortalUrl = ""; wifiStatus = "Wi-Fi Direct controller could not start" }
            }
          }
        } else {
          val uri = runCatching { Uri.parse(value) }.getOrNull()
          if (uri != null && (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
              .onFailure { status = "No browser is available to open the portal link" }
          } else status = "QR code is not a valid Pulsemesh pairing code or portal URL"
        }
      }
      .addOnCanceledListener { wifiStatus = "QR scanning cancelled" }
      .addOnFailureListener { error -> wifiStatus = "Could not open camera scanner: " + (error.message ?: "Google code scanner unavailable") }
  }

  private fun publishWifiPairingQr(group: WifiP2pGroup?) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || group == null || !group.isGroupOwner) return
    val ssid = runCatching { group.networkName }.getOrNull().orEmpty()
    val passphrase = runCatching { group.passphrase }.getOrNull().orEmpty()
    if (ssid.isBlank() || passphrase.length !in 8..63) {
      wifiStatus = "Wi-Fi Direct group is active, but this device does not expose QR credentials"
      return
    }
    runCatching {
      if (!portalRunning) {
        portal.start()
        portalRunning = true
      }
      val hostAddress = portal.getLocalIpv4Addresses().firstOrNull { it.startsWith("192.168.49.") } ?: "192.168.49.1"
      val url = "http://" + hostAddress + ":" + portal.actualPort + "/?token=" + portal.accessToken
      portalAddress = url
      wifiPairingQr = JSONObject()
        .put("type", "pulsemesh-wifi-pair")
        .put("version", 1)
        .put("ssid", ssid)
        .put("passphrase", passphrase)
        .put("url", url)
        .toString()
      refreshAdvertisement()
      wifiStatus = "Wi-Fi Direct host ready. Show the pairing QR to a trusted device."
    }.onFailure { wifiStatus = it.message ?: "Could not prepare Wi-Fi Direct pairing QR" }
  }

  private fun openPendingPortal() {
    val url = pendingPortalUrl
    pendingPortalUrl = ""
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
    lifecycleScope.launch {
      repeat(12) {
        val reachable = withContext(Dispatchers.IO) {
          runCatching {
            val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 1_000
            connection.readTimeout = 1_000
            connection.inputStream.use { }
            true
          }.getOrDefault(false)
        }
        if (reachable) {
          runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            .onFailure { status = "Wi-Fi Direct connected, but no browser is available" }
          return@launch
        }
        delay(750)
      }
      wifiStatus = "Wi-Fi Direct connected, but the portal did not respond. Check the host portal."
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

  private fun copySelectedFiles(uris: List<Uri>, sendAfterImport: Boolean = false) {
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
      if (sendAfterImport && result.first > 0) {
        val imported = sharedDirectory.listFiles()?.maxByOrNull { it.lastModified() }
        if (imported != null) sendSharedFile(imported)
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
    val required = when {
      Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.NEARBY_WIFI_DEVICES
      )
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE
      )
      else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }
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

      if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
        status = "BLE is active; Nearby Connections needs Nearby devices permission"
      } else if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(this) == ConnectionResult.SUCCESS) {
        runCatching {
          nearbyTransport?.close()
          nearbyEndpoints.clear()
          nearbyTransport = NearbyConnectionsTransport(
            context = this,
            onEndpointFound = { endpointId, name ->
              runOnUiThread {
                val index = nearbyEndpoints.indexOfFirst { it.first == endpointId }
                if (index >= 0) nearbyEndpoints[index] = endpointId to name else nearbyEndpoints.add(endpointId to name)
              }
            },
            onEndpointLost = { endpointId -> runOnUiThread { nearbyEndpoints.removeAll { it.first == endpointId } } },
            onConnectionRequest = { endpointId, name, token ->
              runOnUiThread {
                nearbyPendingRequest = Triple(endpointId, name, token)
                status = "Nearby connection request from $name. Compare the displayed authentication token on both devices before accepting."
              }
            },
            onConnectionState = { endpointId, connected, code ->
              runOnUiThread {
                status = if (connected) "Nearby link established with $endpointId. Verify the Pulsemesh identity fingerprint before exchanging sensitive data."
                  else "Nearby connection ended" + (code?.let { " (status $it)" } ?: "")
              }
            },
            onPayload = { endpointId, _ ->
              runOnUiThread { status = "Nearby payload received from $endpointId; payload is not trusted until Pulsemesh identity verification completes." }
            },
            onTransferUpdate = { endpointId, update ->
              runOnUiThread { status = "Nearby transfer $endpointId: ${update.bytesTransferred} / ${update.totalBytes} bytes" }
            },
            onError = { message -> runOnUiThread { status = message } }
          ).also { transport ->
            val localName = "Pulsemesh-" + localPeerShortId().toUInt().toString(16)
            transport.startAdvertising(localName)
            transport.startDiscovery()
          }
        }.onFailure { error ->
          nearbyTransport?.close()
          nearbyTransport = null
          status = "Nearby Connections unavailable; BLE and Wi-Fi Direct remain available: ${error.message ?: "Google Play services error"}"
        }
      } else {
        status = "Google Play services unavailable; using native BLE and Wi-Fi Direct discovery"
      }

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
    networkMonitor?.close()
    val monitor = ConnectivityNetworkMonitor(this)
    networkMonitor = monitor
    monitor.start()
    networkMonitorJob?.cancel()
    networkMonitorJob = lifecycleScope.launch {
      monitor.state.collect { snapshot ->
        val radios = snapshot.transports.joinToString(" + ").ifBlank { "no active network" }
        networkStatus = "Networks: $radios • Internet: ${if (snapshot.validatedInternet) "available" else "not required / unavailable"}"
      }
    }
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
      status = "Connect to the peer over Wi-Fi Direct and select its verified fingerprint first"
      return
    }
    sendFilePicker.launch(arrayOf("*/*"))
  }

  override fun onStop() {
    wifiDirectController?.close()
    wifiDirectController = null
    scanner?.stop()
    advertiser?.stop()
    nearbyTransport?.close()
    nearbyTransport = null
    peerExpiryJob?.cancel()
    peerExpiryJob = null
    networkMonitorJob?.cancel()
    networkMonitorJob = null
    networkMonitor?.close()
    networkMonitor = null
    super.onStop()
  }

  override fun onDestroy() {
    wifiDirectController?.close()
    wifiDirectController = null
    scanner?.stop()
    scanner = null
    advertiser?.close()
    advertiser = null
    nearbyTransport?.close()
    nearbyTransport = null
    peerExpiryJob?.cancel()
    networkMonitorJob?.cancel()
    networkMonitor?.close()
    networkMonitor = null
    CallSession.stopIfIdle(this)
    if (portalRunning) portal.close()
    super.onDestroy()
  }

  companion object {
    private const val PEER_STALE_AFTER_MS = 15_000L
  }
}
