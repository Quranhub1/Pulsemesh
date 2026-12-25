package com.wavelink.pulsemesh

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Lifecycle-bound Wi-Fi Direct controller with serialized operations and bounded BUSY retries.
 *
 * WifiP2pDevice.deviceAddress and group-owner IP addresses are transport locators only.
 * They can change between sessions and must never be treated as Pulsemesh device identity.
 * Bind a Wi-Fi Direct connection to the authenticated Keystore SHA-256 fingerprint after
 * the Pulsemesh handshake succeeds.
 */
class WifiDirectController(
    context: Context,
    private val onPeersChanged: (List<WifiP2pDevice>) -> Unit,
    private val onConnectionChanged: (WifiP2pInfo) -> Unit,
    private val onGroupInfo: (WifiP2pGroup?) -> Unit,
    private val onStatus: (String) -> Unit
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val handler = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var registered = false
    private var closed = false
    private var operationInFlight = false
    private var connectionPending = false
    private var connectionAttemptStartedAtNs: Long? = null
    private var pendingRetry: Runnable? = null

    private val channelListener: WifiP2pManager.ChannelListener = WifiP2pManager.ChannelListener {
        if (!closed) {
            operationInFlight = false
            connectionPending = false
            cancelPendingRetry()
            AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, false)
            onStatus("Wi-Fi Direct system channel was interrupted; reconnecting…")
            channel = manager?.initialize(appContext, Looper.getMainLooper(), channelListener)
            if (channel == null) {
                onStatus("Wi-Fi Direct could not reconnect to the Android system")
            } else if (registered) {
                requestPeers()
                requestConnectionInfo()
                requestGroupInfo()
            }
        }
    }

    init {
        channel = manager?.initialize(appContext, Looper.getMainLooper(), channelListener)
    }

    private fun cancelPendingRetry() {
        pendingRetry?.let(handler::removeCallbacks)
        pendingRetry = null
    }

    private fun isCurrentChannel(candidate: WifiP2pManager.Channel): Boolean =
        !closed && channel === candidate

    private fun scheduleRetry(delayMs: Long, candidate: WifiP2pManager.Channel, action: () -> Unit) {
        cancelPendingRetry()
        val retry = Runnable {
            pendingRetry = null
            if (isCurrentChannel(candidate) && !operationInFlight) action()
        }
        pendingRetry = retry
        handler.postDelayed(retry, delayMs)
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val enabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE,
                        WifiP2pManager.WIFI_P2P_STATE_DISABLED) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    if (!enabled) AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, false)
                    onStatus(if (enabled) "Wi-Fi Direct is enabled" else "Wi-Fi Direct is disabled")
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> { requestConnectionInfo(); requestGroupInfo() }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> Unit
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (registered || closed) return
        if (manager == null) {
            onStatus("Wi-Fi Direct is not supported on this device")
            return
        }
        if (channel == null) {
            channel = manager.initialize(appContext, Looper.getMainLooper(), channelListener)
            if (channel == null) {
                onStatus("Wi-Fi Direct could not connect to the Android system")
                return
            }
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
        requestGroupInfo()
    }

    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        if (closed) return
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        if (operationInFlight) {
            onStatus("Wi-Fi Direct is busy; waiting for the current operation")
            return
        }
        cancelPendingRetry()
        runDiscovery(mgr, ch, 0)
    }

    @SuppressLint("MissingPermission")
    private fun runDiscovery(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
        if (closed) return
        operationInFlight = true
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                onStatus("Searching for nearby Wi-Fi Direct devices…")
                requestPeers()
                handler.postDelayed({ if (isCurrentChannel(ch)) requestPeers() }, 2_000L)
            }
            override fun onFailure(reason: Int) {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                if (reason == WifiP2pManager.BUSY && attempt < MAX_BUSY_RETRIES) {
                    val wait = RETRY_BASE_DELAY_MS * (attempt + 1)
                    onStatus("Wi-Fi Direct is busy; retrying discovery (${attempt + 1}/$MAX_BUSY_RETRIES)…")
                    scheduleRetry(wait, ch) { runDiscovery(mgr, ch, attempt + 1) }
                } else {
                    onStatus(when (reason) {
                        WifiP2pManager.BUSY -> "Wi-Fi Direct remains busy. Wait a moment and scan again."
                        WifiP2pManager.ERROR -> "Wi-Fi Direct could not start discovery. Check Wi-Fi and device compatibility."
                        WifiP2pManager.P2P_UNSUPPORTED -> "This device does not support Wi-Fi Direct."
                        else -> "Wi-Fi Direct discovery failed (code $reason)"
                    })
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun createGroup() {
        if (closed) return
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        if (operationInFlight) {
            onStatus("Wi-Fi Direct is busy; wait for the current operation to finish")
            return
        }
        cancelPendingRetry()
        operationInFlight = true
        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                onStatus("Creating Wi-Fi Direct group…")
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    onGroupInfo(null)
                } else {
                    handler.postDelayed({ if (isCurrentChannel(ch)) requestGroupInfo() }, 1_000L)
                    handler.postDelayed({ if (isCurrentChannel(ch)) requestGroupInfo() }, 3_000L)
                }
            }
            override fun onFailure(reason: Int) {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                onStatus("Could not create Wi-Fi Direct group (code $reason). Disconnect any existing group and retry.")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun connectWithCredentials(networkName: String, passphrase: String) {
        if (closed) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onStatus("QR Wi-Fi pairing requires Android 10 or later")
            return
        }
        if (networkName.length !in 1..32 || passphrase.length !in 8..63) {
            onStatus("The Wi-Fi Direct pairing code has invalid credentials")
            return
        }
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        if (operationInFlight) {
            onStatus("Wi-Fi Direct is busy; wait for the current operation to finish")
            return
        }
        cancelPendingRetry()
        val config = WifiP2pConfig.Builder()
            .setNetworkName(networkName)
            .setPassphrase(passphrase)
            .build()
        connectionAttemptStartedAtNs = System.nanoTime()
        runConnect(mgr, ch, config, 0)
    }

    @SuppressLint("MissingPermission")
    private fun requestGroupInfo() {
        val mgr = manager ?: return
        val ch = channel ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        mgr.requestGroupInfo(ch) { group ->
            if (isCurrentChannel(ch)) onGroupInfo(group)
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(device: WifiP2pDevice) {
        if (closed) return
        val mgr = manager ?: return onStatus("Wi-Fi Direct is unavailable")
        val ch = channel ?: return onStatus("Wi-Fi Direct is unavailable")
        if (operationInFlight) {
            onStatus("Wi-Fi Direct is busy; wait for the current operation to finish")
            return
        }
        cancelPendingRetry()
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        connectionAttemptStartedAtNs = System.nanoTime()
        runConnect(mgr, ch, config, 0)
    }

    @SuppressLint("MissingPermission")
    private fun runConnect(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, config: WifiP2pConfig, attempt: Int) {
        if (closed) return
        operationInFlight = true
        mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                connectionPending = true
                onStatus("Connection negotiation started. Waiting for both devices to join the Wi-Fi Direct group…")
                pollConnectionInfo(mgr, ch, 0)
            }
            override fun onFailure(reason: Int) {
                if (!isCurrentChannel(ch)) return
                operationInFlight = false
                connectionPending = false
                if (reason == WifiP2pManager.BUSY && attempt < MAX_BUSY_RETRIES) {
                    val wait = RETRY_BASE_DELAY_MS * (attempt + 1)
                    onStatus("Wi-Fi Direct is busy; retrying connection (${attempt + 1}/$MAX_BUSY_RETRIES)…")
                    scheduleRetry(wait, ch) { runConnect(mgr, ch, config, attempt + 1) }
                } else {
                    onStatus(when (reason) {
                        WifiP2pManager.BUSY -> "Wi-Fi Direct remains busy. Wait and tap Connect again."
                        WifiP2pManager.ERROR -> "Wi-Fi Direct could not connect. Rescan and try again."
                        WifiP2pManager.P2P_UNSUPPORTED -> "This device does not support Wi-Fi Direct."
                        else -> "Wi-Fi Direct connection failed (code $reason)"
                    })
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun pollConnectionInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, attempt: Int) {
        if (!isCurrentChannel(ch) || !connectionPending) return
        mgr.requestConnectionInfo(ch) { info ->
            if (!isCurrentChannel(ch) || !connectionPending) return@requestConnectionInfo
            if (info.groupFormed) {
                connectionPending = false
                val setupStarted = connectionAttemptStartedAtNs
                connectionAttemptStartedAtNs = null
                val setupLatencyMs = setupStarted?.let {
                    ((System.nanoTime() - it).coerceAtLeast(0L) / 1_000_000L)
                        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                AdaptiveTransportRuntime.setAvailability(
                    MeshTransport.WIFI_DIRECT,
                    available = true,
                    latencyMs = setupLatencyMs
                )
                onConnectionChanged(info)
                onStatus("Wi-Fi Direct connected on this device")
            } else if (attempt < MAX_CONNECTION_CHECKS) {
                handler.postDelayed({ if (isCurrentChannel(ch)) pollConnectionInfo(mgr, ch, attempt + 1) }, CONNECTION_CHECK_INTERVAL_MS)
            } else {
                connectionPending = false
                connectionAttemptStartedAtNs = null
                AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, false)
                onStatus("Wi-Fi Direct connection timed out. Keep both devices nearby and scan the host QR again.")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.requestPeers(ch) { peers ->
            if (isCurrentChannel(ch)) onPeersChanged(peers.deviceList.toList())
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestConnectionInfo() {
        val mgr = manager ?: return
        val ch = channel ?: return
        mgr.requestConnectionInfo(ch) { info ->
            if (!isCurrentChannel(ch)) return@requestConnectionInfo
            if (info.groupFormed) {
                // A connection broadcast can arrive before the connect() polling callback.
                // Treat the framework's formed-group state as authoritative and stop polling.
                connectionPending = false
                connectionAttemptStartedAtNs = null
                cancelPendingRetry()
            } else if (!connectionPending) {
                connectionAttemptStartedAtNs = null
            }
            AdaptiveTransportRuntime.setAvailability(MeshTransport.WIFI_DIRECT, info.groupFormed)
            onConnectionChanged(info)
        }
    }

    override fun close() {
        closed = true
        cancelPendingRetry()
        handler.removeCallbacksAndMessages(null)
        if (registered) {
            runCatching { appContext.unregisterReceiver(receiver) }
            registered = false
        }
        operationInFlight = false
        connectionPending = false
        connectionAttemptStartedAtNs = null
        // This controller is recreated across Activity stop/start. Release the old
        // framework channel so callbacks cannot accumulate against a stale lifecycle.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { channel?.close() }
        }
        channel = null
    }

    companion object {
        private const val MAX_CONNECTION_CHECKS = 30
        private const val CONNECTION_CHECK_INTERVAL_MS = 800L
        private const val MAX_BUSY_RETRIES = 3
        private const val RETRY_BASE_DELAY_MS = 1_000L
    }
}
