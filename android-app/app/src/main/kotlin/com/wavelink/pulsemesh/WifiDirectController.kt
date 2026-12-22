package com.wavelink.pulsemesh

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * Lifecycle-bound Wi-Fi Direct discovery and group-state observer.
 * Call [start] only after the platform's Wi-Fi Direct runtime permissions are granted.
 */
class WifiDirectController(
    context: Context,
    private val onPeersChanged: (List<WifiP2pDevice>) -> Unit,
    private val onConnectionChanged: (WifiP2pInfo) -> Unit,
    private val onStatus: (String) -> Unit
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val channel = manager?.initialize(appContext, Looper.getMainLooper(), null)
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val enabled = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED
                    ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    onStatus(if (enabled) "Wi-Fi Direct is enabled" else "Wi-Fi Direct is disabled")
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> Unit
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (registered) return
        if (manager == null || channel == null) {
            onStatus("Wi-Fi Direct is not supported on this device")
            return
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(receiver, filter)
        }
        registered = true
        requestPeers()
        requestConnectionInfo()
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onStatus("Searching for Wi-Fi Direct peers…")
            override fun onFailure(reason: Int) = onStatus("Wi-Fi Direct discovery failed (code $reason)")
        })
    }

    @SuppressLint("MissingPermission")
    fun connect(device: WifiP2pDevice) {
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onStatus("Wi-Fi Direct connection negotiation started")
            override fun onFailure(reason: Int) = onStatus("Wi-Fi Direct connection failed (code $reason)")
        })
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.requestPeers(ch) { peers -> onPeersChanged(peers.deviceList.toList()) }
    }

    @SuppressLint("MissingPermission")
    private fun requestConnectionInfo() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.requestConnectionInfo(ch) { info -> onConnectionChanged(info) }
    }

    override fun close() {
        if (registered) {
            runCatching { appContext.unregisterReceiver(receiver) }
            registered = false
        }
    }
}
