package com.wavelink.security

import java.io.Closeable
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec as HmacKeySpec

/**
 * Ephemeral ECDH + HKDF-SHA256 + AES-256-GCM transport protection.
 *
 * The exchanged public keys are NOT authenticated by this class. Callers must verify them
 * against a trusted identity or an out-of-band fingerprint before establishing a trusted peer.
 */
class EphemeralSecureSession private constructor(
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    private val sendNoncePrefix: ByteArray,
    private val receiveNoncePrefix: ByteArray,
    private val sessionId: ByteArray
) : Closeable {
    private var sendSequence = 0L
    private var receiveSequence = 0L
    private var closed = false

    @Synchronized
    fun encrypt(plaintext: ByteArray): ByteArray {
        checkOpen()
        require(plaintext.isNotEmpty()) { "Plaintext must not be empty" }
        check(sendSequence != Long.MAX_VALUE) { "Send sequence exhausted" }
        val sequence = sendSequence
        val sequenceBytes = ByteBuffer.allocate(SEQUENCE_BYTES).putLong(sequence).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(sendKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce(sendNoncePrefix, sequence))
        )
        cipher.updateAAD(sessionId)
        cipher.updateAAD(sequenceBytes)
        val encrypted = cipher.doFinal(plaintext)
        sendSequence++
        return sequenceBytes + encrypted
    }

    @Synchronized
    fun decrypt(packet: ByteArray): ByteArray {
        checkOpen()
        require(packet.size > SEQUENCE_BYTES + GCM_TAG_BYTES) { "Encrypted packet is too short" }
        val buffer = ByteBuffer.wrap(packet, 0, SEQUENCE_BYTES)
        val sequence = buffer.long
        require(sequence == receiveSequence) { "Unexpected or replayed packet sequence" }
        check(receiveSequence != Long.MAX_VALUE) { "Receive sequence exhausted" }
        val sequenceBytes = packet.copyOfRange(0, SEQUENCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(receiveKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, nonce(receiveNoncePrefix, sequence))
        )
        cipher.updateAAD(sessionId)
        cipher.updateAAD(sequenceBytes)
        val plaintext = cipher.doFinal(packet, SEQUENCE_BYTES, packet.size - SEQUENCE_BYTES)
        receiveSequence++
        return plaintext
    }

    @Synchronized
    override fun close() {
        if (closed) return
        sendKey.fill(0)
        receiveKey.fill(0)
        sendNoncePrefix.fill(0)
        receiveNoncePrefix.fill(0)
        sessionId.fill(0)
        closed = true
    }

    private fun checkOpen() {
        check(!closed) { "Secure session is closed" }
    }

    companion object {
        private const val SEQUENCE_BYTES = 8
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = 16
        private const val KEY_BYTES = 32
        private const val NONCE_PREFIX_BYTES = 4

        class EphemeralKeyPair internal constructor(
            publicKeyEncoded: ByteArray,
            internal val keyPair: KeyPair
        ) {
            private val encodedPublicKey = publicKeyEncoded.copyOf()
            val publicKeyEncoded: ByteArray
                get() = encodedPublicKey.copyOf()
        }

        /** Generates a fresh P-256 ECDH key pair. Keep the returned object private to the handshake. */
        fun generateEphemeralKeyPair(): EphemeralKeyPair {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            val pair = generator.generateKeyPair()
            return EphemeralKeyPair(pair.public.encoded.copyOf(), pair)
        }

        /**
         * Establishes directional traffic keys from an ephemeral ECDH exchange.
         * Both peers must pass the same initiator/responder roles.
         */
        fun establish(
            local: EphemeralKeyPair,
            remotePublicKeyEncoded: ByteArray,
            isInitiator: Boolean
        ): EphemeralSecureSession {
            require(remotePublicKeyEncoded.isNotEmpty()) { "Remote public key is required" }
            val remotePublic: PublicKey = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(remotePublicKeyEncoded))
            val localEncoded = local.publicKeyEncoded
            require(!localEncoded.contentEquals(remotePublicKeyEncoded)) {
                "Remote key must be different from local key"
            }

            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(local.keyPair.private)
            agreement.doPhase(remotePublic, true)
            val sharedSecret = agreement.generateSecret()
            try {
                val initiatorPublic = if (isInitiator) localEncoded else remotePublicKeyEncoded
                val responderPublic = if (isInitiator) remotePublicKeyEncoded else localEncoded
                val transcript = initiatorPublic + responderPublic
                val salt = sha256(transcript)
                val material = hkdfSha256(sharedSecret, salt, "Pulsemesh secure transport v1".toByteArray(), 72)
                try {
                    val initiatorKey = material.copyOfRange(0, KEY_BYTES)
                    val responderKey = material.copyOfRange(KEY_BYTES, KEY_BYTES * 2)
                    val initiatorNonce = material.copyOfRange(KEY_BYTES * 2, KEY_BYTES * 2 + NONCE_PREFIX_BYTES)
                    val responderNonce = material.copyOfRange(KEY_BYTES * 2 + NONCE_PREFIX_BYTES, 72)
                    val sessionId = sha256(transcript).copyOf(16)
                    return if (isInitiator) {
                        EphemeralSecureSession(
                            initiatorKey, responderKey, initiatorNonce, responderNonce, sessionId
                        )
                    } else {
                        EphemeralSecureSession(
                            responderKey, initiatorKey, responderNonce, initiatorNonce, sessionId
                        )
                    }
                } finally {
                    material.fill(0)
                }
            } finally {
                sharedSecret.fill(0)
            }
        }

        private fun nonce(prefix: ByteArray, sequence: Long): ByteArray =
            prefix + ByteBuffer.allocate(SEQUENCE_BYTES).putLong(sequence).array()

        private fun sha256(input: ByteArray): ByteArray =
            java.security.MessageDigest.getInstance("SHA-256").digest(input)

        private fun hkdfSha256(
            inputKeyMaterial: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            length: Int
        ): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(HmacKeySpec(salt, "HmacSHA256"))
            val pseudoRandomKey = mac.doFinal(inputKeyMaterial)
            try {
                val output = ByteArray(length)
                var previous = ByteArray(0)
                var offset = 0
                var counter = 1
                while (offset < length) {
                    mac.init(HmacKeySpec(pseudoRandomKey, "HmacSHA256"))
                    mac.update(previous)
                    mac.update(info)
                    mac.update(counter.toByte())
                    val block = mac.doFinal()
                    val count = minOf(block.size, length - offset)
                    block.copyInto(output, offset, 0, count)
                    previous.fill(0)
                    previous = block
                    offset += count
                    counter++
                }
                previous.fill(0)
                return output
            } finally {
                pseudoRandomKey.fill(0)
            }
        }
    }
}
