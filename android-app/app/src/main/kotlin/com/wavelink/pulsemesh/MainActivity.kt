package com.wavelink.pulsemesh

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wavelink.discovery.BlePeerScanner
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.ui.MeshDashboardScreen
import com.wavelink.ui.PeerUiItem

class MainActivity : ComponentActivity() {
 private val discovered = mutableStateListOf<DiscoveredPeer>()
 private var status by mutableStateOf("Ready to discover nearby devices")
 private var scanner: BlePeerScanner? = null
 private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
  if (grants.values.all { it }) startBleScan() else status = "Bluetooth permissions were not granted"
 }

 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  setContent {
   MaterialTheme {
    Surface(Modifier.fillMaxSize()) {
     Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Text("PULSEMESH", style = MaterialTheme.typography.headlineMedium)
      Text(status, style = MaterialTheme.typography.bodyMedium)
      Button(onClick = { requestScanPermissions() }) { Text("Discover nearby devices") }
      MeshDashboardScreen(
       modifier = Modifier.weight(1f),
       peers = discovered.map { peer ->
        PeerUiItem("Pulsemesh " + peer.peerShortId.toUInt().toString(16).takeLast(6), peer.peerShortId.toUInt().toString(16), peer.batteryPercent, peer.recommendedRole().name.lowercase().replace('_', ' '))
       },
       relayCacheMb = 0.0,
       onStartCall = { status = "Voice calling requires an established peer transport." },
       onSendMedia = { status = "Connect to a peer before sending media." }
      )
     }
    }
   }
  }
 }

 private fun requestScanPermissions() {
  val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
  val missing = required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
  if (missing.isEmpty()) startBleScan() else permissionRequest.launch(missing.toTypedArray())
 }

 private fun startBleScan() {
  val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
  if (adapter == null || !adapter.isEnabled) { status = "Bluetooth is unavailable or switched off"; return }
  val bleScanner = adapter.bluetoothLeScanner
  if (bleScanner == null) { status = "BLE scanning is not supported on this device"; return }
  runCatching {
   scanner?.stop()
   scanner = BlePeerScanner(bleScanner, onPeerDetected = { peer ->
    runOnUiThread {
     val index = discovered.indexOfFirst { it.deviceAddress == peer.deviceAddress }
     if (index >= 0) discovered[index] = peer else discovered.add(peer)
     status = "Discovering • " + discovered.size + " device(s) found"
    }
   }, onScanError = { code -> runOnUiThread { status = "BLE scan failed (code " + code + ")" } }).also { it.start() }
   status = "Scanning for nearby Pulsemesh devices…"
  }.onFailure { status = it.message ?: "Could not start Bluetooth discovery" }
 }

 override fun onStop() { scanner?.stop(); super.onStop() }
 override fun onDestroy() { scanner?.stop(); scanner = null; super.onDestroy() }
}
