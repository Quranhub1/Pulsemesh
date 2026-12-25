package com.wavelink.pulsemesh

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Enqueues durable sends; the receiver's chunk protocol makes retries resumable. */
object TransferWorkScheduler {
    fun enqueue(context: Context, file: File, host: String, fingerprint: String): UUID {
        require(file.isFile && file.canRead()) { "File is missing or unreadable" }
        require(host.isNotBlank() && fingerprint.isNotBlank()) { "Peer address and verified fingerprint are required" }
        val request = OneTimeWorkRequestBuilder<ResumableTransferWorker>()
            .setInputData(
                androidx.work.workDataOf(
                    ResumableTransferWorker.KEY_FILE to file.absolutePath,
                    ResumableTransferWorker.KEY_HOST to host,
                    ResumableTransferWorker.KEY_FINGERPRINT to fingerprint
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("pulsemesh-send-${UUID.randomUUID()}", ExistingWorkPolicy.KEEP, request)
        return request.id
    }

    const val TAG = "pulsemesh-durable-transfer"
}
