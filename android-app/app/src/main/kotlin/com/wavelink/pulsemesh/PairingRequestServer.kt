package com.wavelink.pulsemesh

import android.content.Context
import com.wavelink.security.TrustedPeerRegistry
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Semaphore
import java.util.concurrent.ConcurrentHashMap

data class IncomingPairingRequest(
    val deviceName: String,
    val fingerprint: String,
    val host: String,
    val pairingMode: String = "manual"
)

/**
 * User-confirmed first-contact pairing. Both sides sign the same one-time challenge
 * with their Android Keystore identity; the receiver never trusts a key before approval.
 */
class PairingRequestServer(
    context: Context,
    private val identity: KeyPair,
    private val deviceName: () -> String,
    private val onRequest: (IncomingPairingRequest, (Boolean) -> Unit) -> Unit
) : AutoCloseable {
    private val app = context.applicationContext
    private val running = AtomicBoolean(false)
    private val requestSlots = Semaphore(2)
    private val seenNonces = ConcurrentHashMap<String, Long>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            try {
                ServerSocket(PORT).use { listener ->
                    server = listener
                    listener.soTimeout = 1000
                    while (running.get()) {
                        try {
                            val socket = listener.accept()
                            if (requestSlots.tryAcquire()) {
                                Thread({
                                    try { handle(socket) } finally { requestSlots.release() }
                                }, "pulsemesh-pairing-request").apply {
                                    isDaemon = true
                                    start()
                                }
                            } else {
                                runCatching { socket.close() }
                            }
                        } catch (_: java.net.SocketTimeoutException) { }
                    }
                }
            } catch (_: Exception) {
                running.set(false)
            } finally {
                server = null
            }
        }, "pulsemesh-pairing-server").apply { isDaemon = true; start() }
    }

    private fun handle(socket: Socket) {
        socket.use { connection ->
            connection.soTimeout = REQUEST_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(connection.getInputStream(), Charsets.UTF_8))
            val writer = PrintWriter(OutputStreamWriter(connection.getOutputStream(), Charsets.UTF_8), true)
            val request = JSONObject(reader.readLineBounded())
            require(request.optInt("version") == VERSION) { "Unsupported pairing protocol" }
            val requesterName = cleanName(request.getString("name"))
            val pairingMode = request.optString("mode", "manual")
            require(pairingMode == "manual" || pairingMode == "shake") { "Unsupported pairing mode" }
            val publicBytes = Base64.getUrlDecoder().decode(request.getString("publicKey"))
            require(publicBytes.size in 1..4096) { "Invalid requester identity key size" }
            val requesterKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(publicBytes))
            val requesterFingerprint = fingerprint(publicBytes)
            require(requesterFingerprint.equals(request.getString("fingerprint"), true)) {
                "Requester fingerprint does not match its public key"
            }
            val nonce = Base64.getUrlDecoder().decode(request.getString("nonce"))
            require(nonce.size == NONCE_BYTES) { "Invalid pairing challenge" }
            val nonceId = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce)
            val now = System.currentTimeMillis()
            seenNonces.entries.removeAll { now - it.value > NONCE_REPLAY_WINDOW_MS }
            require(seenNonces.putIfAbsent(nonceId, now) == null) { "Pairing request was already used" }
            val requestSignature = Base64.getUrlDecoder().decode(request.getString("signature"))
            require(requestSignature.size in 1..1024) { "Invalid pairing request signature size" }
            require(verify(requesterKey, requestPayload(requesterFingerprint, requesterName, nonce, pairingMode), requestSignature)) {
                "Invalid pairing request signature"
            }

            val latch = CountDownLatch(1)
            var approved = false
            val incoming = IncomingPairingRequest(
                requesterName, requesterFingerprint, connection.inetAddress.hostAddress.orEmpty(), pairingMode
            )
            onRequest(incoming) { accepted ->
                approved = accepted
                latch.countDown()
            }
            val confirmed = latch.await(USER_CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS) && approved
            val localPublic = identity.public.encoded
            val localFingerprint = fingerprint(localPublic)
            val signature = sign(identity, responsePayload(
                confirmed, requesterFingerprint, nonce, localFingerprint, cleanName(deviceName())
            ))
            writer.println(JSONObject()
                .put("version", VERSION)
                .put("approved", confirmed)
                .put("name", cleanName(deviceName()))
                .put("publicKey", Base64.getUrlEncoder().withoutPadding().encodeToString(localPublic))
                .put("fingerprint", localFingerprint)
                .put("signature", Base64.getUrlEncoder().withoutPadding().encodeToString(signature))
                .toString())
            if (confirmed) {
                TrustedPeerRegistry(app).trustPeerAfterUserConfirmation(requesterFingerprint, requesterName)
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { server?.close() }
        worker?.interrupt()
        worker = null
    }

    companion object {
        const val PORT = 8991
        private const val VERSION = 1
        private const val NONCE_BYTES = 32
        private const val REQUEST_TIMEOUT_MS = 65_000
        private const val USER_CONFIRM_TIMEOUT_MS = 60_000L
        private const val NONCE_REPLAY_WINDOW_MS = 10 * 60 * 1000L
        private const val DOMAIN = "Pulsemesh first-contact pairing v1"

        fun requestPairing(
            host: String,
            localName: String,
            identity: KeyPair,
            expectedFingerprint: String,
            pairingPort: Int = PORT,
            pairingMode: String = "manual"
        ): String {
            require(pairingMode == "manual" || pairingMode == "shake") { "Unsupported pairing mode" }
            val nonce = ByteArray(NONCE_BYTES).also(java.security.SecureRandom()::nextBytes)
            val publicBytes = identity.public.encoded
            val localFingerprint = fingerprint(publicBytes)
            val safeName = cleanName(localName)
            val signature = sign(identity, requestPayload(localFingerprint, safeName, nonce, pairingMode))
            Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress(host, pairingPort), 5000)
                socket.soTimeout = REQUEST_TIMEOUT_MS
                val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                writer.println(JSONObject()
                    .put("version", VERSION)
                    .put("name", safeName)
                    .put("mode", pairingMode)
                    .put("publicKey", Base64.getUrlEncoder().withoutPadding().encodeToString(publicBytes))
                    .put("fingerprint", localFingerprint)
                    .put("nonce", Base64.getUrlEncoder().withoutPadding().encodeToString(nonce))
                    .put("signature", Base64.getUrlEncoder().withoutPadding().encodeToString(signature))
                    .toString())
                val response = JSONObject(reader.readLineBounded())
                require(response.optInt("version") == VERSION) { "Unsupported pairing response" }
                val remoteName = cleanName(response.getString("name"))
                val remoteBytes = Base64.getUrlDecoder().decode(response.getString("publicKey"))
                require(remoteBytes.size in 1..4096) { "Invalid responder identity key size" }
                val remoteFingerprint = fingerprint(remoteBytes)
                require(remoteFingerprint.equals(response.getString("fingerprint"), true) &&
                    remoteFingerprint.equals(expectedFingerprint, true)) {
                    "The responding device identity does not match the discovered fingerprint"
                }
                val remoteKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(remoteBytes))
                val approved = response.getBoolean("approved")
                val responseSignature = Base64.getUrlDecoder().decode(response.getString("signature"))
                require(responseSignature.size in 1..1024) { "Invalid pairing response signature size" }
                require(verify(remoteKey, responsePayload(
                    approved, localFingerprint, nonce, remoteFingerprint, remoteName
                ), responseSignature)) {
                    "Invalid signed pairing response"
                }
                require(approved) { "The other device declined or did not confirm the pairing request" }
                return remoteName
            }
        }

        private fun requestPayload(
            fingerprint: String, name: String, nonce: ByteArray, mode: String = "manual"
        ): ByteArray = if (mode == "manual") {
            // Preserve the v1 manual-pairing signature for older installations.
            "$DOMAIN|REQUEST|$fingerprint|$name|".toByteArray(Charsets.UTF_8) + nonce
        } else {
            "$DOMAIN|REQUEST|$fingerprint|$name|$mode|".toByteArray(Charsets.UTF_8) + nonce
        }

        private fun responsePayload(
            approved: Boolean, requesterFingerprint: String, nonce: ByteArray,
            localFingerprint: String, localName: String
        ): ByteArray = "$DOMAIN|RESPONSE|$approved|$requesterFingerprint|".toByteArray(Charsets.UTF_8) +
            nonce + "|$localFingerprint|$localName".toByteArray(Charsets.UTF_8)

        private fun sign(pair: KeyPair, payload: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(pair.private); update(payload); sign()
            }

        private fun verify(key: PublicKey, payload: ByteArray, signature: ByteArray): Boolean =
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key); update(payload); verify(signature)
            }

        private fun fingerprint(publicKey: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(publicKey).joinToString("") { "%02x".format(it) }

        private fun cleanName(value: String): String =
            value.trim().replace(Regex("[\\r\\n\\u0000-\\u001f]"), " ").take(48)
                .ifBlank { "Pulsemesh device" }

        private fun BufferedReader.readLineBounded(): String {
            val line = StringBuilder()
            while (true) {
                val next = read()
                if (next == -1) error("Pairing peer disconnected")
                if (next == 10) break
                if (next != 13) {
                    require(line.length < 12_000) { "Pairing message is too large" }
                    line.append(next.toChar())
                }
            }
            require(line.length >= 2) { "Pairing message is empty" }
            return line.toString()
        }
    }
}
