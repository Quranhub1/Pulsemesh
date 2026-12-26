package com.wavelink.pulsemesh

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.wavelink.media.SecureChunkedFileTransfer
import com.wavelink.media.SharedFileCipher
import com.wavelink.media.TransferBudget
import com.wavelink.security.AndroidPeerIdentityStore
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide owner of authenticated file transfers and observable per-file progress.
 * Four sends may run concurrently; additional files start as soon as a slot is released.
 */
object TransferSession {
    data class FileProgress(
        val id: String,
        val name: String,
        val totalBytes: Long,
        val sentBytes: Long = 0L,
        val bytesPerSecond: Long = 0L,
        val status: String = "Queued",
        val error: String? = null
    ) {
        val percent: Int get() = if (totalBytes <= 0L) 0 else
            ((sentBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
        val remainingSeconds: Long get() =
            if (bytesPerSecond <= 0L) 0L else ((totalBytes - sentBytes).coerceAtLeast(0L) / bytesPerSecond)
    }

    data class UiState(
        val status: String = "Secure file transfer idle",
        val active: Boolean = false,
        val received: Int = 0,
        val files: List<FileProgress> = emptyList()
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendJobs = ConcurrentHashMap<String, Job>()
    private val activeSendTransfers = ConcurrentHashMap<String, SecureChunkedFileTransfer>()
    private data class PendingSend(
        val context: Context,
        val file: File,
        val host: String,
        val fingerprint: String,
        val cipher: SharedFileCipher,
        val deleteAfterSend: Boolean
    )
    // Retain retry metadata while the app process is alive. The receiver's authenticated
    // .part file supplies the actual resume offset on the next connection.
    private val pendingSends = ConcurrentHashMap<String, PendingSend>()
    private val sendSlots = Semaphore(4)
    private val transferBudget = TransferBudget(
        maxConcurrentTransfers = 4,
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
        cipher: SharedFileCipher,
        onFileComplete: (File) -> Unit = {}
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
                    runCatching { onFileComplete(file) }.onFailure { error ->
                        _state.update { it.copy(status = "Received securely, but publishing failed: ${error.message ?: "storage error"}") }
                    }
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
            it.copy(active = sendActive, status = if (sendActive) it.status else "Secure file transfer idle")
        }
        maybeStopForeground(app)
    }

    /** Enqueue a batch for one verified peer. Up to four files use the link concurrently. */
    fun sendFiles(
        context: Context,
        files: List<File>,
        host: String,
        fingerprint: String,
        cipher: SharedFileCipher,
        deleteAfterSend: Boolean = false
    ) {
        ensure(context)
        val app = appContext ?: return
        val validFiles = files.filter { it.isFile && it.canRead() }
        if (validFiles.isEmpty()) {
            _state.update { it.copy(status = "No selected files are readable") }
            return
        }
        val rejected = files.size - validFiles.size
        val entries = validFiles.map { file ->
            FileProgress(
                id = UUID.randomUUID().toString(),
                name = file.name,
                totalBytes = file.length()
            )
        }
        entries.zip(validFiles).forEach { (entry, file) ->
            pendingSends[entry.id] = PendingSend(app, file, host, fingerprint, cipher, deleteAfterSend)
        }
        _state.update { current ->
            current.copy(
                active = true,
                status = "Queued ${entries.size} file(s) for secure transfer" +
                    if (rejected > 0) "; skipped $rejected unreadable file(s)" else "",
                files = current.files.filter { it.status in setOf("Queued", "Connecting", "Transferring") } + entries
            )
        }

        // Resolve the device identity once per batch, off the UI thread. Every file in
        // this batch targets the same peer and uses the same long-lived device identity.
        val identityDeferred = scope.async(Dispatchers.IO) {
            AndroidPeerIdentityStore().getOrCreate()
        }
        val jobs = entries.zip(validFiles).map { (entry, file) ->
            entry.id to scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                try {
                    sendSlots.withPermit {
                        val identity = identityDeferred.await()
                        updateFile(entry.id) { it.copy(status = "Connecting") }
                        val transferStartedAt = System.nanoTime()
                        var firstProgressLatencyMs: Long? = null
                        var lastBytes = 0L
                        var lastAt = transferStartedAt
                        // Use the advertised listener port only when its beacon fingerprint
                        // matches the explicitly selected trusted recipient. Otherwise retain
                        // the protocol default and let the authenticated handshake reject a mismatch.
                        val advertisedPort = peerPort.takeIf {
                            peerAddress == host && peerFingerprint.equals(fingerprint, ignoreCase = true)
                        } ?: PORT
                        val transfer = SecureChunkedFileTransfer(transferBudget = transferBudget)
                        activeSendTransfers[entry.id] = transfer
                        try {
                            currentCoroutineContext().ensureActive()
                            transfer.use {
                                transfer.sendFileAuthenticated(
                                host = host,
                                port = advertisedPort,
                                file = file,
                                identityPrivateKey = identity.private,
                                identityPublicKey = identity.public,
                                expectedFingerprint = fingerprint,
                                cipher = cipher,
                                onProgress = { sent, total ->
                                    val now = System.nanoTime()
                                    if (firstProgressLatencyMs == null) {
                                        firstProgressLatencyMs = ((now - transferStartedAt).coerceAtLeast(0L) / 1_000_000L)
                                    }
                                    val elapsed = (now - lastAt).coerceAtLeast(1L) / 1_000_000_000.0
                                    val rate = ((sent - lastBytes).coerceAtLeast(0L) / elapsed).toLong()
                                    lastBytes = sent
                                    lastAt = now
                                    updateFile(entry.id) {
                                        it.copy(
                                            sentBytes = sent.coerceAtMost(total),
                                            totalBytes = total,
                                            bytesPerSecond = rate,
                                            status = if (sent >= total) "Finishing" else "Transferring"
                                        )
                                    }
                                }
                            )
                            val completedAt = System.nanoTime()
                            AdaptiveTransportRuntime.recordSuccess(
                                transport = MeshTransport.LOCAL_WIFI,
                                setupLatencyMs = firstProgressLatencyMs ?: AdaptiveTransportHealthMonitor.DEFAULT_STALE_AFTER_MS / 6L,
                                bytes = file.length().coerceAtLeast(1L),
                                durationMs = ((completedAt - transferStartedAt).coerceAtLeast(1L) / 1_000_000L).coerceAtLeast(1L)
                            )
                                AdaptiveTransportRuntime.choose(TransferIntent.FILE)
                            }
                        } finally {
                            activeSendTransfers.remove(entry.id, transfer)
                        }
                        updateFile(entry.id) {
                            it.copy(sentBytes = it.totalBytes, status = "Completed", bytesPerSecond = 0L)
                        }
                    }
                } catch (error: Exception) {
                    val cancelled = error is kotlinx.coroutines.CancellationException
                    if (!cancelled) {
                        AdaptiveTransportRuntime.recordFailure(MeshTransport.LOCAL_WIFI)
                        AdaptiveTransportRuntime.choose(TransferIntent.FILE)
                    }
                    updateFile(entry.id) {
                        it.copy(
                            status = if (cancelled) "Cancelled" else "Failed",
                            error = if (cancelled) null else error.message ?: error.javaClass.simpleName,
                            bytesPerSecond = 0L
                        )
                    }
                } finally {
                    if (deleteAfterSend) runCatching { file.delete() }
                    sendJobs.remove(entry.id)
                    val active = sendActive
                    _state.update {
                        it.copy(
                            active = receiverActive.value || active,
                            status = if (active) "Secure file transfers in progress" else
                                "File batch finished — review completed and failed items"
                        )
                    }
                    maybeStopForeground(app)
                }
            }
        }
        jobs.forEach { (id, job) -> sendJobs[id] = job }
        try {
            ensureForeground(app)
        } catch (error: Exception) {
            jobs.forEach { (id, job) ->
                job.cancel()
                if (deleteAfterSend) validFiles.firstOrNull { file -> entries.any { it.id == id && it.name == file.name } }?.let { runCatching { it.delete() } }
                updateFile(id) {
                    it.copy(status = "Failed", error = "Could not start background transfer service")
                }
            }
            sendJobs.clear()
            _state.update {
                it.copy(
                    active = receiverActive.value,
                    status = "Android could not start the transfer service: ${error.message ?: error.javaClass.simpleName}"
                )
            }
            return
        }
        jobs.forEach { it.second.start() }
    }

    fun sendFile(
        context: Context,
        file: File,
        host: String,
        fingerprint: String,
        cipher: SharedFileCipher
    ) = sendFiles(context, listOf(file), host, fingerprint, cipher)

    /**
     * Retry a failed/cancelled send. The receiver negotiates its authenticated partial-file
     * offset, so this reconnect resumes the existing .part file rather than restarting bytes.
     * A new progress row is created to preserve the original attempt in transfer history.
     */
    fun retryTransfer(id: String) {
        val pending = pendingSends[id] ?: run {
            _state.update { it.copy(status = "Cannot resume: original file or transfer details are unavailable") }
            return
        }
        if (!pending.file.isFile || !pending.file.canRead()) {
            updateFile(id) { it.copy(status = "Failed", error = "Original file is no longer available") }
            return
        }
        if (sendJobs[id]?.isActive == true) return
        sendFiles(
            context = pending.context,
            files = listOf(pending.file),
            host = pending.host,
            fingerprint = pending.fingerprint,
            cipher = pending.cipher,
            deleteAfterSend = pending.deleteAfterSend
        )
    }

    /** Cancel one queued or active outgoing transfer without stopping other files. */
    fun cancelTransfer(id: String) {
        val job = sendJobs[id]
        if (job == null) {
            updateFile(id) { item ->
                if (item.status == "Queued") item.copy(status = "Cancelled", error = null)
                else item
            }
            return
        }
        activeSendTransfers[id]?.cancelActiveSend()
        job.cancel(kotlinx.coroutines.CancellationException("Cancelled by user"))
    }

    private fun updateFile(id: String, transform: (FileProgress) -> FileProgress) {
        _state.update { current ->
            current.copy(files = current.files.map { if (it.id == id) transform(it) else it })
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

    val sendActive: Boolean get() = sendJobs.isNotEmpty()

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
