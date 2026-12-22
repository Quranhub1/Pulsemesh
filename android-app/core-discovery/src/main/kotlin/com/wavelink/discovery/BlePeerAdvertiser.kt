package com.wavelink.discovery

import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.os.ParcelUuid
import com.wavelink.protocol.BlePeerAdvertisement
import java.util.UUID

/**
 * Publishes the service-data record consumed by [BlePeerScanner].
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
    private var startRequested = false

    @Volatile
    private var advertising = false

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            if (startRequested) {
                advertising = true
                onStarted()
            } else {
                // A stop may race the asynchronous start callback.
                runCatching { advertiser.stopAdvertising(this) }
            }
        }

        override fun onStartFailure(errorCode: Int) {
            startRequested = false
            advertising = false
            onStartError(errorCode)
        }
    }

    @Synchronized
    fun start(peerShortId: Int, capabilities: Int, batteryPercent: Int) {
        if (startRequested) return
        val payload = BlePeerAdvertisement(peerShortId, capabilities, batteryPercent).toBytes()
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

        startRequested = true
        try {
            advertiser.startAdvertising(settings, data, callback)
        } catch (error: Exception) {
            startRequested = false
            advertising = false
            throw error
        }
    }

    @Synchronized
    fun stop() {
        if (!startRequested) return
        startRequested = false
        advertising = false
        advertiser.stopAdvertising(callback)
    }

    fun isAdvertising(): Boolean = advertising

    override fun close() = stop()
}
