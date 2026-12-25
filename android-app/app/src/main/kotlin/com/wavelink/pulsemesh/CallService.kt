package com.wavelink.pulsemesh

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps an active voice call in the foreground with a microphone-typed service and a persistent
 * notification. The actual manager/media live in [CallSession]; this service only prevents the
 * process from being backgrounded while a call or incoming ring is active.
 */
class CallService : Service() {
    companion object {
        const val ACTION_ENSURE = "com.wavelink.pulsemesh.ensure_call"
        const val ACTION_STOP = "com.wavelink.pulsemesh.stop_call"
        private const val CHANNEL_ID = "pulsemesh_calls"
        private const val NOTIFICATION_ID = 1101
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitor: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                CallSession.stop(this)
                return START_NOT_STICKY
            }

            else -> {
                if (CallSession.ensure(this) == null) {
                    stopForeground(Service.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    startForegroundCompat()
                } catch (error: Exception) {
                    CallSession.onForegroundStartFailed(error)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                if (monitor == null) {
                    monitor = scope.launch {
                        while (isActive) {
                            val state = CallSession.state.value
                            if (!state.active && state.incoming == null) {
                                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                                stopSelf()
                                return@launch
                            }
                            showNotification()
                            delay(1_000L)
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("WrongConstant")
    private fun startForegroundCompat() {
        val channel = NotificationChannel(CHANNEL_ID, "Calls", NotificationManager.IMPORTANCE_LOW)
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(CallSession.state.value.incoming?.let { "Incoming call" } ?: "Pulsemesh call")
            .setContentText(CallSession.state.value.status)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("NotificationPermission")
    private fun showNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        val state = CallSession.state.value
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (state.incoming != null) "Incoming call" else "Pulsemesh call")
            .setContentText(state.status)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setOngoing(state.active)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE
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