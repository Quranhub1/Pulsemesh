package com.wavelink.pulsemesh

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.aware.WifiAwareManager
import android.nfc.NfcAdapter
import android.os.Build

/** Hardware/platform feature checks only; a positive result does not mean a peer is reachable. */
data class AndroidTransportCapabilitySnapshot(
    val bleCodedPhySupported: Boolean,
    val wifiAwareAvailable: Boolean,
    val uwbFeaturePresent: Boolean,
    val nfcEnabled: Boolean,
    val usbHostSupported: Boolean,
    val cameraAvailable: Boolean,
    val microphoneAvailable: Boolean
)

class AndroidTransportCapabilityProbe(context: Context) {
    private val appContext = context.applicationContext
    private val packageManager = appContext.packageManager

    fun snapshot(): AndroidTransportCapabilitySnapshot {
        val bluetooth = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetooth?.adapter
        val wifiAware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        ) {
            appContext.getSystemService(WifiAwareManager::class.java)?.isAvailable == true
        } else false

        return AndroidTransportCapabilitySnapshot(
            bleCodedPhySupported = adapter?.isLeCodedPhySupported == true,
            wifiAwareAvailable = wifiAware,
            uwbFeaturePresent = Build.VERSION.SDK_INT >= 31 &&
                packageManager.hasSystemFeature("android.hardware.uwb"),
            nfcEnabled = NfcAdapter.getDefaultAdapter(appContext)?.isEnabled == true,
            usbHostSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST),
            cameraAvailable = packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY),
            microphoneAvailable = packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        )
    }
}
