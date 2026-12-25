package com.wavelink.pulsemesh

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.wavelink.media.SecureChunkedFileTransfer
import com.wavelink.media.SharedFileCipher
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.lifecycle.Observer
import com.wavelink.media.TransferBudget
import com.wavelink.security.AndroidPeerIdentityStore
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide owner of secure file transfers and the UI state shown by [MainActivity].
 *
 * The receiver is a long-lived [SecureChunkedFileTransfer]; the sender runs in an
 * application-scoped coroutine. [TransferService] keeps the process in the foreground
 * (data-sync type) while either is active and updates a persistent notification.
 */
object TransferSession {
    data class UiState(
        val status: String = "Secure file transfer idle",
        val active: Boolean = false,
        val received: Int = 0
    )

    private val _state = MutableStateFlow(UiState())
    val state = _state
    val receiverActive = MutableStateFlow(false)

    private var receiver: SecureChunkedFileTransfer? = null
    private var appContext: Context? = null
    @Volatile private var queuedSendActive = false
    private val transferBudget = TransferBudget(
        maxConcurrentTransfers = 2,
        maxTotalBytes = 4L * 1024 * 1024 * 1024
    )

    private const val PORT = 8988

    fun ensure(context: Context): Context {
        val app = context.applicationContext
        appContext = app
        return app
    }

    fun startReceiver(
        context: Context,
        outputDir: File,
        trustedFingerprintsProvider: () -> Set<String>,
        cipher: SharedFileCipher
    ) {
        ensure(context)
        if (receiver != null) {
            _state.update { it.copy(status = "Authenticated receiver is already running") }
            return
        }
        val app = appContext ?: return
        val identity = runCatching { AndroidPeerIdentityStore().getOrCreate() }.getOrNull()
        if (identity == null) {
            _state.update { it.copy(status = "Secure identity unavailable; cannot start receiver") }
            return
        }
        val started = SecureChunkedFileTransfer(transferBudget = transferBudget)
        started.startAuthenticatedReceiverForFingerprints(
            port = PORT,
            outputDir = outputDir,
            identityPrivateKey = identity.private,
            identityPublicKey = identity.public,
            trustedFingerprintsForClient = { _ -> trustedFingerprintsProvider() },
            onFileComplete = { file ->
                _state.update { it.copy(status = "Received and verified: ${file.name}", received = it.received + 1) }
            },
            onError = { error ->
                _state.update { it.copy(status = "Secure receive rejected: ${error.message ?: "transfer error"}") }
            },
            cipher = cipher
        )
        receiver = started
        receiverActive.value = true
        _state.update { it.copy(active = true, status = "Authenticated file receiver listening on port $PORT") }
        ensureForeground(app)
    }

    fun stopReceiver(context: Context) {
        val app = ensure(context)
        receiver?.close()
        receiver = null
        receiverActive.value = false
        _state.update {
            it.copy(active = sendActive, status = if (sendActive) it.status else "Secure file transfer idle")
        }
        maybeStopForeground(app)
    }

    fun sendFile(
        context: Context,
        file: File,
        host: String,
        fingerprint: String,
        cipher: SharedFileCipher
    ) {
        ensure(context)
        val app = appContext ?: return
        if (sendActive) {
            _state.update { it.copy(status = "Another secure transfer is already queued or running") }
            return
        }
        val workId = runCatching {
            TransferWorkScheduler.enqueue(app, file, host, fingerprint)
        }.getOrElse { error ->
            _state.update { it.copy(status = "Could not queue transfer: ${error.message ?: "invalid transfer"}", active = false) }
            return
        }
        queuedSendActive = true
        _state.update { it.copy(active = true, status = "Transfer queued; waiting for a connection to $host") }
        val liveData = WorkManager.getInstance(app).getWorkInfoByIdLiveData(workId)
        val observer = object : Observer<WorkInfo?> {
            override fun onChanged(info: WorkInfo?) {
                if (info == null) return
                when (info.state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                        queuedSendActive = true
                        _state.update { it.copy(active = true, status = "Transfer queued; will retry automatically when the network is available") }
                    }
                    WorkInfo.State.RUNNING -> {
                        queuedSendActive = true
                        _state.update { it.copy(active = true, status = "Authenticating peer and sending ${file.name}") }
                    }
                    WorkInfo.State.SUCCEEDED -> {
                        queuedSendActive = false
                        _state.update { it.copy(active = receiverActive.value, status = "Secure transfer sent and acknowledged: ${file.name}") }
                        liveData.removeObserver(this)
                    }
                    WorkInfo.State.FAILED -> {
                        queuedSendActive = false
                        _state.update { it.copy(active = receiverActive.value, status = "Secure transfer failed after retries. Check peer reachability and trust.") }
                        liveData.removeObserver(this)
                    }
                    WorkInfo.State.CANCELLED -> {
                        queuedSendActive = false
                        _state.update { it.copy(active = receiverActive.value, status = "Secure transfer cancelled") }
                        liveData.removeObserver(this)
                    }
                }
            }
        }
        liveData.observeForever(observer)
    }

    val sendActive: Boolean get() = queuedSendActive

    private fun ensureForeground(app: Context) {
        ContextCompat.startForegroundService(
            app,
            Intent(app, TransferService::class.java).setAction(TransferService.ACTION_ENSURE)
        )
    }

    private fun maybeStopForeground(app: Context) {
        if (!receiverActive.value && !sendActive) {
            app.stopService(Intent(app, TransferService::class.java))
        }
    }
}