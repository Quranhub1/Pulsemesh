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
      PulsemeshInlineTheme {
        val callUiState by CallSession.state.collectAsState()
        val transferUi by TransferSession.state.collectAsState()
        val receiverActive by TransferSession.receiverActive.collectAsState()
        val callStatus = callUiState.status
        val incomingCaller = callUiState.incoming?.let { "${it.senderIp}:${it.senderUdpPort}" }
        val transferStatus = transferUi.status + if (transferUi.received > 0) " • received ${transferUi.received}" else ""
        val received = transferUi.received

        var nav by remember { mutableStateOf(0) }

        Surface(
          modifier = Modifier.fillMaxSize(),
          color = MaterialTheme.colorScheme.background
        ) {
          Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(0.dp)
          ) {
            Row(
              modifier = Modifier.fillMaxWidth().padding(16.dp),
              verticalAlignment = Alignment.CenterVertically
            ) {
              Text(
                text = "PULSEMESH",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
              )
            }

            when (nav) {
              0 -> DashboardInline(
                peers = discovered.map { peer ->
                  PeerData(
                    peer.deviceAddress,
                    "Pulsemesh " + peer.peerShortId.toUInt().toString(16).takeLast(6),
                    peer.peerShortId.toUInt().toString(16),
                    peer.batteryPercent,
                    peer.recommendedRole().name.lowercase().replace('_', ' '),
                    peer.rssi
                  )
                },
                relayCacheMb = RelayRuntime.cacheMb,
                discoveryRequested = discoveryRequested,
                onStartCall = { startVoiceCallToGroupOwner() },
                onSendMedia = { sendSharedFiles() },
                onDiscover = { requestScanPermissions() },
                onStartWifiDirect = { requestWifiDirectPermissions() },
                onTogglePortal = { togglePortal() },
                portalRunning = portalRunning,
                portalAddress = portalAddress,
                wifiStatus = wifiStatus,
                isWifiGroupOwner = isWifiGroupOwner,
                onStartReceiver = { startSecureReceive() },
                onStopReceiver = { stopSecureReceive() },
                receiverActive = receiverActive,
                onSendFiles = { sendSharedFiles() },
                onToggleRelay = { toggleRelayNode() },
                relayRunning = RelayRuntime.running
              )
              1 -> CallsInline(
                callStatus = callStatus,
                incomingCaller = incomingCaller,
                onStartCall = { startVoiceCallToGroupOwner() },
                onAcceptCall = { callUiState.incoming?.let { acceptIncomingCall(it) } },
                onDeclineCall = { callUiState.incoming?.let { declineIncomingCall(it, "declined") } }
              )
              2 -> TransfersInline(
                transferStatus = transferStatus,
                received = received,
                receiverActive = receiverActive,
                onStartReceiver = { startSecureReceive() },
                onStopReceiver = { stopSecureReceive() },
                onPickFiles = { filePicker.launch(arrayOf("*/*")) }
              )
              3 -> PortalInline(
                portalRunning = portalRunning,
                portalAddress = portalAddress,
                onTogglePortal = { togglePortal() }
              )
              else -> SettingsInline(
                trustedPeers = trustedPeers,
                onTrustPeer = { label, fp ->
                  trustedPeerLabelInput = label
                  trustedFingerprintInput = fp
                  trustEnteredPeer()
                },
                onForgetPeer = { fp -> forgetTrustedPeer(fp) },
                trustedLabelInput = trustedPeerLabelInput,
                onLabelChange = { trustedPeerLabelInput = it },
                trustedFingerprintInput = trustedFingerprintInput,
                onFingerprintChange = { trustedFingerprintInput = it.trim() },
                onAddTrusted = { trustEnteredPeer() }
              )
            }

            androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(8.dp))

            Row(
              modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
              horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
              NavButton(
                label = "Dashboard",
                selected = nav == 0,
                onClick = { nav = 0 }
              )
              NavButton(
                label = "Calls",
                selected = nav == 1,
                onClick = { nav = 1 }
              )
              NavButton(
                label = "Transfers",
                selected = nav == 2,
                onClick = { nav = 2 }
              )
              NavButton(
                label = "Portal",
                selected = nav == 3,
                onClick = { nav = 3 }
              )
              NavButton(
                label = "Settings",
                selected = nav == 4,
                onClick = { nav = 4 }
              )
            }
          }
        }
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
  private fun RadarScreen(
    peers: List<PeerData>,
    scanning: Boolean,
    modifier: Modifier = Modifier
  ) {
    Column(
      modifier = modifier,
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Text(
        text = if (scanning) "Scanning for nearby devices…" else "Nearby devices",
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface
      )

      // Radar rings — concentric circles using nested Surfaces
      Surface(
        color = Color(0xFF00FF00).copy(alpha = 0.12f),
        shape = CircleShape,
        modifier = Modifier.size(280.dp)
      ) {
        Surface(
          color = Color(0xFF00FF00).copy(alpha = 0.09f),
          shape = CircleShape,
          modifier = Modifier.size(210.dp)
        ) {
          Surface(
            color = Color(0xFF00FF00).copy(alpha = 0.06f),
            shape = CircleShape,
            modifier = Modifier.size(140.dp)
          ) {
            Surface(
              color = Color(0xFF00FF00).copy(alpha = 0.04f),
              shape = CircleShape,
              modifier = Modifier.size(70.dp)
            ) {
              // Center point — your device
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

      // Peer positions around the radar
      if (peers.isNotEmpty()) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
          horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
          peers.forEach { peer ->
            val rssiClamped = peer.rssi.coerceIn(-100, -30)
            val angleDeg = (peer.deviceAddress.hashCode().toFloat().absoluteValue % 360f)
            val direction = when {
              angleDeg in 315f..360f || angleDeg in 0f..45f -> "N"
              angleDeg in 45f..135f -> "E"
              angleDeg in 135f..225f -> "S"
              else -> "W"
            }
            val estimatedMeters = (27.55 - (20 * Math.log10(2.412)) + Math.abs(peer.rssi.toDouble())) / 20.0
            val distanceText = if (estimatedMeters < 1) "<1m" else "${estimatedMeters.roundToInt()}m"

            Column(
              modifier = Modifier.size(56.dp),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
              // Green dot sized by signal strength
              Surface(
                color = Color(0xFF00FF00),
                shape = CircleShape,
                modifier = Modifier.size(10.dp)
              ) {
              }
              Text(
                text = peer.name.take(8),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
              )
              Text(
                text = "$direction • $distanceText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
          }
        }

        // Signal legend
        Surface(
          color = MaterialTheme.colorScheme.surfaceVariant,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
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
    }
  }

  @Composable
  private fun DashboardInline(
    peers: List<PeerData>,
    relayCacheMb: Double,
    discoveryRequested: Boolean,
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
      // Radar sweep when scanning
      if (discoveryRequested || peers.isNotEmpty()) {
        RadarScreen(
          peers = peers,
          scanning = discoveryRequested,
          modifier = Modifier.fillMaxWidth().height(300.dp)
        )
      }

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
          modifier = Modifier
        ) {
          Text("Discover Nearby")
        }
        Button(
          onClick = onStartWifiDirect,
          modifier = Modifier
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
                  Column(modifier = Modifier) {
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
                modifier = Modifier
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
                modifier = Modifier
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
              modifier = Modifier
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
              modifier = Modifier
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
                modifier = Modifier
              ) {
                Text("Decline")
              }
              Button(
                onClick = onAcceptCall,
                modifier = Modifier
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
          modifier = Modifier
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
              modifier = Modifier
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
              modifier = Modifier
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
                  Column(modifier = Modifier) {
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
              modifier = Modifier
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
