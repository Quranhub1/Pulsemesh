package com.wavelink.discovery

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import com.wavelink.protocol.BlePeerAdvertisement
import com.wavelink.protocol.MeshProtocol
import java.util.UUID

/**
 * Runtime role recommendation derived from the battery level advertised by a peer.
 *
 * A role is advisory: connection and relay policy must still consider peer capabilities,
 * current network topology, thermal state, and local battery state.
 */
enum class NodeRole {
    RELAY_HOST,
    STANDARD,
    LEAF_ONLY
}

data class DiscoveredPeer(
    val peerShortId: Int,
    val deviceAddress: String,
    val rssi: Int,
    val capabilities: Int,
    val batteryPercent: Int,
    val lastSeenEpochMs: Long,
    val deviceName: String = ""
) {
    fun recommendedRole(): NodeRole = when {
        batteryPercent !in 0..100 -> NodeRole.STANDARD
        batteryPercent < MeshProtocol.LOW_BATTERY_LEAF_THRESHOLD -> NodeRole.LEAF_ONLY
        batteryPercent >= RELAY_HOST_BATTERY_THRESHOLD -> NodeRole.RELAY_HOST
        else -> NodeRole.STANDARD
    }

    companion object {
        const val RELAY_HOST_BATTERY_THRESHOLD: Int = 70
    }
}

/**
 * Scans BLE advertisements for the Pulsemesh service UUID and decodes its service data.
 * The scanner does not connect to peers or authenticate their advertised identity.
 *
 * The caller is responsible for checking/requesting Android Bluetooth scan permissions.
 */
class BlePeerScanner(
    private val scanner: BluetoothLeScanner,
    private val serviceUuid: UUID = DEFAULT_SERVICE_UUID,
    private val onPeerDetected: (DiscoveredPeer) -> Unit,
    private val onScanError: (Int) -> Unit = {}
) {
    @Volatile
    private var isScanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val payload = record.getServiceData(ParcelUuid(serviceUuid)) ?: return
            val advertisement = BlePeerAdvertisement.fromBytes(payload) ?: return

            onPeerDetected(
                DiscoveredPeer(
                    peerShortId = advertisement.peerShortId,
                    deviceAddress = result.device.address,
                    rssi = result.rssi,
                    capabilities = advertisement.capabilities,
                    batteryPercent = advertisement.batteryPercent,
                    deviceName = advertisement.deviceName,
                    lastSeenEpochMs = System.currentTimeMillis()
                )
            )
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            onScanError(errorCode)
        }
    }

    @Synchronized
    fun start(lowPowerMode: Boolean = false) {
        if (isScanning) return
        val settings = ScanSettings.Builder()
            .setScanMode(
                if (lowPowerMode) ScanSettings.SCAN_MODE_LOW_POWER
                else ScanSettings.SCAN_MODE_BALANCED
            )
            .build()
        scanner.startScan(null, settings, scanCallback)
        isScanning = true
    }

    @Synchronized
    fun stop() {
        if (!isScanning) return
        scanner.stopScan(scanCallback)
        isScanning = false
    }

    companion object {
        val DEFAULT_SERVICE_UUID: UUID =
            UUID.fromString("0000FE00-0000-1000-8000-00805F9B34FB")
    }
}
