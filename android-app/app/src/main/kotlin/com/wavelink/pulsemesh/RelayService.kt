package com.wavelink.pulsemesh

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.wavelink.protocol.AesGcmMessageProtector
import com.wavelink.protocol.MeshProtocol
import com.wavelink.protocol.RelayMessenger
import com.wavelink.protocol.RelayMetricsSnapshot
import com.wavelink.protocol.RelayNode
import com.wavelink.protocol.RelayPeerEndpoint
import com.wavelink.relay.AndroidKeystoreAtRestCodec
import com.wavelink.relay.EncryptedRelayCacheStore
import com.wavelink.relay.RelayCacheStore
import com.wavelink.security.AndroidPeerIdentityStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the relay node and optional encrypted messaging.
 *
 * The activity only starts/stops this service and renders [RelayRuntime]. Running the node
 * here keeps it alive independently of the activity and provides a persistent notification.
 */
class RelayService : Service() {
    companion object {
        const val ACTION_START = "com.wavelink.pulsemesh.start_relay"
        const val ACTION_STOP = "com.wavelink.pulsemesh.stop_relay"
        const val EXTRA_KEY = "relay_message_key"

        private const val CHANNEL_ID = "pulsemesh_relay"
        private const val NOTIFICATION_ID = 1001
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitorJob: Job? = null
    @Volatile
    private var cacheStore: RelayCacheStore? = null
    @Volatile
    private var seenStore: SeenMessageStore? = null
    @Volatile
    private var historyStore: MessageHistoryStore? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRelay()
                return START_NOT_STICKY
            }

            else -> {
                val key = intent?.getByteArrayExtra(EXTRA_KEY)?.takeIf { it.size == 32 }
                if (!startRelay(key)) return START_NOT_STICKY
                startForegroundCompat()
                if (monitorJob == null) {
                    monitorJob = scope.launch {
                        while (isActive) {
                            updateRuntime()
                            delay(1_000L)
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startRelay(key: ByteArray?): Boolean {
        if (RelayRuntime.running && RelayRuntime.node != null) return true
        val result = runCatching {
            val peers = RelayPeerStore(this).load().map { RelayPeerEndpoint(it.host, it.port) }
            val identity = runCatching { AndroidPeerIdentityStore().getOrCreate() }.getOrNull()
            val cacheDirectory = File(filesDir, "relay-cache").apply { mkdirs() }
            val store = RelayCacheStore(cacheDirectory)
            val cache = EncryptedRelayCacheStore(store, AndroidKeystoreAtRestCodec())
            val node = RelayNode(
                cache = cache,
                peers = peers,
                bindPort = MeshProtocol.DEFAULT_RELAY_TCP_PORT,
                // Bind every active interface so Wi-Fi Direct and regular Wi-Fi clients can reach the relay.
                bindAddress = null
            )
            seenStore = SeenMessageStore(File(filesDir, "relay-seen-messages.txt"))
            historyStore = MessageHistoryStore(
                File(filesDir, "message-history.enc"),
                AndroidKeystoreAtRestCodec("pulsemesh_message_history_atrest_v1")
            )
            RelayRuntime.receivedMessages.clear()
            RelayRuntime.receivedMessages.addAll(historyStore?.load().orEmpty())
            val messenger = if (key != null && identity != null) {
                RelayMessenger(
                        localShortId = computeLocalPeerShortId(this),
                        identityPrivateKey = identity.private,
                        identityPublicKey = identity.public.encoded,
                        protector = AesGcmMessageProtector(key),
                        sendEnvelope = { envelope -> node.send(envelope) },
                        onMessage = { message, _ ->
                            seenStore?.mark(message.id)
                            RelayRuntime.receivedMessages.add(0, ReceivedMessage(message.text, message.senderShortId, System.currentTimeMillis()))
                            if (RelayRuntime.receivedMessages.size > MessageHistoryStore.MAX_MESSAGES_FOR_UI) {
                                RelayRuntime.receivedMessages.removeAt(RelayRuntime.receivedMessages.lastIndex)
                            }
                            runCatching {
                                historyStore?.save(RelayRuntime.receivedMessages.toList())
                            }
                        }
                    )
                } else null
            if (messenger != null) {
                node.addEnvelopeListener { envelope, source ->
                    if (seenStore?.contains(envelope.messageId) == true) return@addEnvelopeListener
                    if (messenger.onEnvelope(envelope, source)) seenStore?.mark(envelope.messageId)
                }
                val localId = computeLocalPeerShortId(this)
                node.cachedEnvelopesForTarget(localId)
                    .filter { seenStore?.contains(it.messageId) != true }
                    .forEach { envelope ->
                        if (messenger.onEnvelope(envelope, RelayPeerEndpoint("cache", 0))) {
                            seenStore?.mark(envelope.messageId)
                        }
                    }
            }
            node.start()
            cacheStore = store
            RelayRuntime.node = node
            RelayRuntime.messenger = messenger
            RelayRuntime.key = key
            RelayRuntime.running = true
            RelayRuntime.status = buildString {
                append("Relay service listening on port ${MeshProtocol.DEFAULT_RELAY_TCP_PORT}")
                append("; peers=${peers.size}")
                if (messenger == null) append("; message key/identity unavailable")
            }
        }
        return result.fold(
            onSuccess = { true },
            onFailure = { error ->
                runCatching { RelayRuntime.node?.close() }
                cacheStore = null
                RelayRuntime.node = null
                RelayRuntime.messenger = null
                RelayRuntime.key = null
                RelayRuntime.running = false
                RelayRuntime.status = "Could not start relay service: ${error.message ?: error.javaClass.simpleName}"
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
                false
            }
        )
    }

    private fun updateRuntime() {
        val store = cacheStore ?: return
        RelayRuntime.cacheMb = runCatching { store.currentSizeBytes() / (1024.0 * 1024.0) }.getOrDefault(0.0)
        RelayRuntime.metricsSnapshot = RelayRuntime.node?.metrics?.snapshot()
            ?: RelayMetricsSnapshot()
    }

    private fun stopRelay() {
        monitorJob?.cancel()
        monitorJob = null
        runCatching { RelayRuntime.node?.close() }
        cacheStore = null
        RelayRuntime.node = null
        RelayRuntime.messenger = null
        RelayRuntime.key = null
        RelayRuntime.running = false
        RelayRuntime.cacheMb = 0.0
        RelayRuntime.metricsSnapshot = RelayMetricsSnapshot()
        RelayRuntime.status = "Relay service stopped"
        seenStore = null
        historyStore = null
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @SuppressLint("WrongConstant")
    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                4 // ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
    }

    private fun buildNotification(): Notification {
        ensureChannel()
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, RelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Pulsemesh relay")
            .setContentText(RelayRuntime.status)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Relay",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        runCatching { RelayRuntime.node?.close() }
        cacheStore = null
        RelayRuntime.node = null
        RelayRuntime.messenger = null
        RelayRuntime.key = null
        RelayRuntime.running = false
        RelayRuntime.cacheMb = 0.0
        RelayRuntime.metricsSnapshot = RelayMetricsSnapshot()
        RelayRuntime.status = "Relay service stopped"
        seenStore = null
        historyStore = null
        super.onDestroy()
    }
}