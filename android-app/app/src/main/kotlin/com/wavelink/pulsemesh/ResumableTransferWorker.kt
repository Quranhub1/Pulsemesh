package com.wavelink.pulsemesh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.ForegroundService
import androidx.work.ForegroundServiceType
import com.wavelink.media.SecureChunkedFileTransfer
import com.wavelink.security.AndroidPeerIdentityStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Persistent, retryable sender. SecureChunkedFileTransfer negotiates a verified resume offset,
 * so WorkManager retries continue from the receiver's last authenticated chunk.
 */
class ResumableTransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val path = inputData.getString(KEY_FILE).orEmpty()
        val host = inputData.getString(KEY_HOST).orEmpty()
        val fingerprint = inputData.getString(KEY_FINGERPRINT).orEmpty()
        val file = File(path)
        if (!file.isFile || !file.canRead() || host.isBlank() || fingerprint.isBlank()) {
            return Result.failure()
        }

        return try {
            setForeground(createForegroundInfo(file.name))
            withContext(Dispatchers.IO) {
                val identity = AndroidPeerIdentityStore().getOrCreate()
                SecureChunkedFileTransfer().use { transfer ->
                    transfer.sendFileAuthenticated(
                        host = host,
                        port = TRANSFER_PORT,
                        file = file,
                        identityPrivateKey = identity.private,
                        identityPublicKey = identity.public,
                        expectedFingerprint = fingerprint,
                        cipher = AndroidKeystoreSharedFileCipher()
                    )
                }
            }
            Result.success()
        } catch (error: SecurityException) {
            Result.failure()
        } catch (error: IOException) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } catch (error: Exception) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    private fun createForegroundInfo(fileName: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "PULSEMESH transfers", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("PULSEMESH sending file")
            .setContentText(fileName)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_FILE = "file_path"
        const val KEY_HOST = "peer_host"
        const val KEY_FINGERPRINT = "peer_fingerprint"
        private const val TRANSFER_PORT = 8988
        private const val MAX_RETRIES = 8
        private const val CHANNEL_ID = "pulsemesh_durable_transfers"
        private const val NOTIFICATION_ID = 1301
    }
}
