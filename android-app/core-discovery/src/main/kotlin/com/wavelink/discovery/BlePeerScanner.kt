package com.wavelink.discovery

import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import com.wavelink.protocol.MeshProtocol
import java.util.UUID

/**
 * Runtime role recommendation derived from the battery level advertised by a peer.
 *
 * A role is advisory: connection and relay policy must still consider peer capabilities,
 * current network topology, thermal state, and local battery state.
 */
enum class NodeRole {
    /** Suitable for hosting a Wi-Fi Direct group or forwarding traffic when needed. */
    RELAY_HOST,

    /** Participates in normal peer-to-peer communication. */
    STANDARD,

    /** Conserves power and avoids hosting or forwarding duties. */
    LEAF_ONLY
}

data class DiscoveredPeer(
    val peerShortId: Int,
    val deviceAddress: String,
    val rssi: Int,
    val capabilities: Int,
    val batteryPercent: Int,
    val lastSeenEpochMs: Long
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
 *
 * Service-data payload layout (network byte order):
 * - bytes 0..3: peer short ID (signed 32-bit integer representation)
 * - bytes 4..5: capability bitmask (unsigned 16-bit integer)
 * - byte 6: battery percentage (0..100)
 *
 * The scanner does not connect to peers. It only discovers and reports advertisements.
 *
 * The caller is responsible for checking/requesting the Android Bluetooth scan permissions
 * appropriate to the device OS before calling [start].
 */
class BlePeerScanner(
    private val scanner: BluetoothLeScanner,
    private val serviceUuid: UUID = DEFAULT_SERVICE_UUID,
    private val onPeerDetected: (DiscoveredPeer) -> Unit,
    private val onScanError: (Int) -> Unit = {},
    private val peerDirectory: PeerDirectory? = null
) {
    @Volatile
    private var isScanning = false

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val record = result.scanRecord ?: return
            val payload = record.getServiceData(ParcelUuid(serviceUuid)) ?: return

            // The defined service-data structure is exactly 7 bytes. Ignore truncated data.
            if (payload.size < SERVICE_DATA_MIN_SIZE) return

            val shortId = ((payload[0].toInt() and 0xFF) shl 24) or
                ((payload[1].toInt() and 0xFF) shl 16) or
                ((payload[2].toInt() and 0xFF) shl 8) or
                (payload[3].toInt() and 0xFF)

            val capabilities = ((payload[4].toInt() and 0xFF) shl 8) or
                (payload[5].toInt() and 0xFF)

            val battery = payload[6].toInt() and 0xFF
            if (battery !in 0..100) return

            val peer = DiscoveredPeer(
                peerShortId = shortId,
                deviceAddress = result.device.address,
                rssi = result.rssi,
                capabilities = capabilities,
                batteryPercent = battery,
                lastSeenEpochMs = System.currentTimeMillis()
            )
            peerDirectory?.observeBle(peer)
            onPeerDetected(peer)
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            onScanError(errorCode)
        }
    }

    /**
     * Starts BLE discovery. Calling this while already scanning has no effect.
     *
     * [lowPowerMode] selects Android's low-power scan mode; otherwise balanced mode is used.
     * A [SecurityException] is intentionally allowed to propagate so the application layer
     * can handle missing/revoked Bluetooth permissions.
     */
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

    /** Stops BLE discovery. Calling this while stopped has no effect. */
    @Synchronized
    fun stop() {
        if (!isScanning) return
        scanner.stopScan(scanCallback)
        isScanning = false
    }

    companion object {
        val DEFAULT_SERVICE_UUID: UUID =
            UUID.fromString("0000FE00-0000-1000-8000-00805F9B34FB")

        const val SERVICE_DATA_MIN_SIZE: Int = 7
    }
}
