package com.wavelink.pulsemesh

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps an active secure file transfer or receiver in the foreground with a data-sync-typed
 * service and notification. The transfer itself lives in [TransferSession].
 */
class TransferService : Service() {
    companion object {
        const val ACTION_ENSURE = "com.wavelink.pulsemesh.ensure_transfer"
        const val ACTION_STOP = "com.wavelink.pulsemesh.stop_transfer"
        private const val CHANNEL_ID = "pulsemesh_transfers"
        private const val NOTIFICATION_ID = 1201
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitor: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                TransferSession.stopReceiver(this)
                return START_NOT_STICKY
            }

            else -> {
                if (TransferSession.receiverActive.value || TransferSession.sendActive) {
                    try {
                        startForegroundCompat()
                    } catch (error: Exception) {
                        TransferSession.reportServiceFailure(error)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    if (monitor == null) {
                        monitor = scope.launch {
                            while (isActive) {
                                if (!TransferSession.receiverActive.value && !TransferSession.sendActive) {
                                    stopForeground(Service.STOP_FOREGROUND_REMOVE)
                                    stopSelf()
                                    return@launch
                                }
                                showNotification()
                                delay(1_000L)
                            }
                        }
                    }
                } else {
                    stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("WrongConstant")
    private fun startForegroundCompat() {
        val channel = NotificationChannel(CHANNEL_ID, "Secure file transfers", NotificationManager.IMPORTANCE_LOW)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Secure file transfer")
            .setContentText(TransferSession.state.value.status)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("NotificationPermission")
    private fun showNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        val state = TransferSession.state.value
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (TransferSession.receiverActive.value) "Secure file receiver" else "Secure file transfer")
            .setContentText(state.status)
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(TransferSession.receiverActive.value || TransferSession.sendActive)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                android.app.PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    android.app.PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        monitor?.cancel()
        monitor = null
        super.onDestroy()
    }
}