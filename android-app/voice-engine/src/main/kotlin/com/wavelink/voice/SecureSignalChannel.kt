package com.wavelink.voice

import com.wavelink.security.AuthenticatedPeerHandshake
import com.wavelink.security.EphemeralSecureSession
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.Closeable
import java.net.Socket
import java.security.PrivateKey
import java.security.PublicKey

/**
 * A call signaling channel protected by a fingerprint-pinned signed ECDH handshake.
 *
 * The channel uses one long-lived [EphemeralSecureSession] for both signaling frames (ordered
 * stream) and, when handed to [UdpVoiceEngine], voice datagrams (separate keys/sequences). The
 * caller must stop voice before closing the session or use [closeSocketOnly] and close the
 * session after media teardown.
 */
class SecureSignalChannel private constructor(
    private val socket: Socket,
    private val session: EphemeralSecureSession
) : Closeable {
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())

    fun send(signal: CallSignal) {
        val encrypted = session.encrypt(signal.encode())
        require(encrypted.size <= MAX_FRAME_BYTES) { "Call signal frame is too large" }
        output.writeInt(encrypted.size)
        output.write(encrypted)
        output.flush()
    }

    /**
     * Returns null on a clean close/EOF; throws on protocol/authentication failures.
     * A positive timeout bounds this read only; zero preserves an indefinite connected-call read.
     */
    @Synchronized
    fun receive(timeoutMs: Int = 0): CallSignal? {
        require(timeoutMs >= 0) { "Receive timeout cannot be negative" }
        val previousTimeout = socket.soTimeout
        if (timeoutMs > 0) socket.soTimeout = timeoutMs
        try {
            val length = try {
                input.readInt()
            } catch (_: EOFException) {
                return null
            }
            require(length in MIN_FRAME_BYTES..MAX_FRAME_BYTES) { "Invalid call signaling frame length" }
            val encrypted = ByteArray(length).also(input::readFully)
            return CallSignal.decode(session.decrypt(encrypted))
        } finally {
            if (!socket.isClosed) socket.soTimeout = previousTimeout
        }
    }

    /** The authenticated session backing this channel; also used for voice media. */
    fun session(): EphemeralSecureSession = session

    /** Closes the TCP socket but keeps the key material for voice media. */
    fun closeSocketOnly() {
        runCatching { socket.close() }
    }

    override fun close() {
        runCatching { socket.close() }
        session.close()
    }

    companion object {
        private const val MIN_FRAME_BYTES = 25
        private const val MAX_FRAME_BYTES = 4096

        fun connect(
            host: String,
            port: Int,
            identityPrivateKey: PrivateKey,
            identityPublicKey: PublicKey,
            expectedFingerprint: String,
            isInitiator: Boolean,
            timeoutMs: Int = 5_000
        ): SecureSignalChannel {
            val socket = Socket()
            try {
                socket.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.tcpNoDelay = true
                val session = AuthenticatedPeerHandshake.exchange(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    identityPrivateKey,
                    identityPublicKey,
                    expectedFingerprint,
                    isInitiator = isInitiator
                )
                // Handshake timeout must not become an idle-call timeout.
                socket.soTimeout = 0
                return SecureSignalChannel(socket, session)
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }

        fun connect(
            host: String,
            port: Int,
            identityPrivateKey: PrivateKey,
            identityPublicKey: PublicKey,
            expectedFingerprints: Collection<String>,
            isInitiator: Boolean,
            timeoutMs: Int = 5_000
        ): SecureSignalChannel {
            val socket = Socket()
            try {
                socket.connect(java.net.InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.tcpNoDelay = true
                val session = AuthenticatedPeerHandshake.exchangeFingerprints(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    identityPrivateKey,
                    identityPublicKey,
                    expectedFingerprints,
                    isInitiator = isInitiator
                )
                // Handshake timeout must not become an idle-call timeout.
                socket.soTimeout = 0
                return SecureSignalChannel(socket, session)
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }

        /** Accepts one pinned client. Returns null if the handshake is rejected or times out. */
        fun accept(
            socket: Socket,
            identityPrivateKey: PrivateKey,
            identityPublicKey: PublicKey,
            expectedFingerprint: String,
            timeoutMs: Int = 5_000
        ): SecureSignalChannel? {
            socket.soTimeout = timeoutMs
            return try {
                val session = AuthenticatedPeerHandshake.exchange(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    identityPrivateKey,
                    identityPublicKey,
                    expectedFingerprint,
                    isInitiator = false
                )
                // Handshake timeout must not become an idle-call timeout.
                socket.soTimeout = 0
                SecureSignalChannel(socket, session)
            } catch (_: Exception) {
                runCatching { socket.close() }
                null
            }
        }

        /** Accepts any one of several pinned clients. Returns null if rejected/times out. */
        fun accept(
            socket: Socket,
            identityPrivateKey: PrivateKey,
            identityPublicKey: PublicKey,
            expectedFingerprints: Collection<String>,
            timeoutMs: Int = 5_000
        ): SecureSignalChannel? {
            socket.soTimeout = timeoutMs
            return try {
                val session = AuthenticatedPeerHandshake.exchangeFingerprints(
                    socket.getInputStream(),
                    socket.getOutputStream(),
                    identityPrivateKey,
                    identityPublicKey,
                    expectedFingerprints,
                    isInitiator = false
                )
                // Handshake timeout must not become an idle-call timeout.
                socket.soTimeout = 0
                SecureSignalChannel(socket, session)
            } catch (_: Exception) {
                runCatching { socket.close() }
                null
            }
        }
    }
}