package com.wavelink.discovery

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.ParcelUuid
import com.wavelink.protocol.MeshProtocol
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * Publishes the Pulsemesh 7-byte service-data record consumed by [BlePeerScanner].
 *
 * Advertising is discoverability only. It does not authenticate a peer or establish
 * a transport session. The caller must hold BLUETOOTH_ADVERTISE on Android 12+.
 */
class BlePeerAdvertiser(
    private val advertiser: BluetoothLeAdvertiser,
    private val serviceUuid: UUID = BlePeerScanner.DEFAULT_SERVICE_UUID,
    private val onStarted: () -> Unit = {},
    private val onStartError: (Int) -> Unit = {}
) : AutoCloseable {
    @Volatile
    private var advertising = false

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            onStarted()
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            onStartError(errorCode)
        }
    }

    @Synchronized
    fun start(peerShortId: Int, capabilities: Int, batteryPercent: Int) {
        require(batteryPercent in 0..100) { "Battery percentage must be between 0 and 100" }
        require(capabilities in 0..0xFFFF) { "Capabilities must fit an unsigned 16-bit value" }
        if (advertising) return

        val payload = ByteBuffer.allocate(SERVICE_DATA_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(peerShortId)
            .putShort(capabilities.toShort())
            .put(batteryPercent.toByte())
            .array()

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceData(ParcelUuid(serviceUuid), payload)
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .build()

        advertiser.startAdvertising(settings, data, callback)
    }

    @Synchronized
    fun stop() {
        if (!advertising) return
        advertiser.stopAdvertising(callback)
        advertising = false
    }

    fun isAdvertising(): Boolean = advertising

    override fun close() = stop()

    companion object {
        const val SERVICE_DATA_SIZE = 7
    }
}
