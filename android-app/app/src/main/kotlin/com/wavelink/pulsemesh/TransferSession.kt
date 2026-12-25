package com.wavelink.pulsemesh

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.wavelink.media.SecureChunkedFileTransfer
import com.wavelink.media.SharedFileCipher
import com.wavelink.media.TransferBudget
import com.wavelink.security.AndroidPeerIdentityStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    private var discovery: TransferPeerDiscovery? = null
    @Volatile var peerAddress: String = ""
        private set
    @Volatile var peerPort: Int = TransferPeerDiscovery.TRANSFER_PORT
        private set
    @Volatile var peerFingerprint: String = ""
        private set
    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var sendJob: Job? = null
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
        runCatching {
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
            val localFingerprint = com.wavelink.security.AuthenticatedPeerHandshake.fingerprint(identity.public)
            discovery?.close()
            discovery = TransferPeerDiscovery(
                onPeer = { host, port, fingerprint ->
                    peerAddress = host
                    peerPort = port
                    peerFingerprint = fingerprint
                    _state.update { it.copy(status = "Transfer peer discovered at $host") }
                },
                onError = { message -> _state.update { it.copy(status = message) } }
            ).also { it.start(localFingerprint) }
            receiverActive.value = true
            _state.update { it.copy(active = true, status = "Authenticated file receiver listening on port $PORT") }
            ensureForeground(app)
        }.onFailure { error ->
            receiver?.close()
            receiver = null
            receiverActive.value = false
            _state.update { it.copy(active = sendActive, status = "Could not start secure receiver: ${error.message ?: error.javaClass.simpleName}") }
        }
    }

    fun stopReceiver(context: Context) {
        val app = ensure(context)
        receiver?.close()
        receiver = null
        discovery?.close()
        discovery = null
        peerAddress = ""
        peerPort = TransferPeerDiscovery.TRANSFER_PORT
        peerFingerprint = ""
        receiverActive.value = false
        _state.update {
            it.copy(active = it.active && sendActive, status = if (sendActive) it.status else "Secure file transfer idle")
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
            _state.update { it.copy(status = "Another secure transfer is already running") }
            return
        }
        if (!file.isFile || !file.canRead()) {
            _state.update { it.copy(status = "Selected file is missing or cannot be read: ${file.name}") }
            return
        }
        try {
            ensureForeground(app)
        } catch (error: Exception) {
            _state.update { it.copy(status = "Android could not start the transfer service: ${error.message ?: error.javaClass.simpleName}") }
            return
        }
        _state.update { it.copy(active = true, status = "Authenticating peer and sending ${file.name}") }
        sendJob = scope.launch {
            val result = runCatching {
                val identity = AndroidPeerIdentityStore().getOrCreate()
                SecureChunkedFileTransfer(transferBudget = transferBudget).use { transfer ->
                    transfer.sendFileAuthenticated(
                        host = host,
                        port = PORT,
                        file = file,
                        identityPrivateKey = identity.private,
                        identityPublicKey = identity.public,
                        expectedFingerprint = fingerprint,
                        cipher = cipher
                    )
                }
            }
            _state.update { current ->
                current.copy(
                    status = result.fold(
                        { "Secure transfer sent and acknowledged: ${file.name}" },
                        { "Secure transfer failed: ${it.message ?: it.javaClass.simpleName}" }
                    ),
                    active = receiverActive.value
                )
            }
        }
    }

    fun reportServiceFailure(error: Exception) {
        _state.update {
            it.copy(
                active = receiverActive.value || sendActive,
                status = "Android transfer service could not stay active: ${error.message ?: error.javaClass.simpleName}"
            )
        }
    }

    val sendActive: Boolean get() = sendJob?.isActive == true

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