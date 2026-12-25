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
    private var activeCallback: AdvertiseCallback? = null

    @Volatile
    private var advertising = false

    @Synchronized
    fun start(peerShortId: Int, capabilities: Int, batteryPercent: Int, deviceName: String = "") {
        if (activeCallback != null) return

        val payload = BlePeerAdvertisement(peerShortId, capabilities, batteryPercent, deviceName).toBytes()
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

        // Each start gets its own callback. A late callback from a stopped advertising
        // session must not mark a newer session as active.
        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                if (activeCallback === this) {
                    advertising = true
                    onStarted()
                } else {
                    runCatching { advertiser.stopAdvertising(this) }
                }
            }

            override fun onStartFailure(errorCode: Int) {
                if (activeCallback === this) {
                    activeCallback = null
                    advertising = false
                    onStartError(errorCode)
                }
            }
        }

        activeCallback = callback
        try {
            advertiser.startAdvertising(settings, data, callback)
        } catch (error: Exception) {
            if (activeCallback === callback) activeCallback = null
            advertising = false
            throw error
        }
    }

    @Synchronized
    fun stop() {
        val callback = activeCallback ?: return
        activeCallback = null
        advertising = false
        advertiser.stopAdvertising(callback)
    }

    fun isAdvertising(): Boolean = advertising

    override fun close() = stop()
}
