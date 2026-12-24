package com.wavelink.security

import java.nio.ByteBuffer
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec

/**
 * Signed ephemeral-key exchange for pin-verified peer authentication.
 *
 * The caller must compare the remote identity fingerprint with a fingerprint the user
 * previously verified out of band. Never trust a fingerprint merely because it arrived
 * in this handshake.
 */
object AuthenticatedPeerHandshake {
    private const val VERSION: Byte = 1
    private const val INITIATOR: Byte = 1
    private const val RESPONDER: Byte = 2
    private const val MAX_KEY_BYTES = 4096
    private const val MAX_SIGNATURE_BYTES = 1024
    private val DOMAIN = "Pulsemesh authenticated ECDH handshake v1".toByteArray(Charsets.UTF_8)

    class Offer internal constructor(
        identityPublicKey: ByteArray,
        ephemeralPublicKey: ByteArray,
        val isInitiator: Boolean,
        signature: ByteArray
    ) {
        private val identityKeyBytes = identityPublicKey.copyOf()
        private val ephemeralKeyBytes = ephemeralPublicKey.copyOf()
        private val signatureBytes = signature.copyOf()
        val identityPublicKey: ByteArray get() = identityKeyBytes.copyOf()
        val ephemeralPublicKey: ByteArray get() = ephemeralKeyBytes.copyOf()
        val signature: ByteArray get() = signatureBytes.copyOf()

        fun copy(
            identityPublicKey: ByteArray = this.identityPublicKey,
            ephemeralPublicKey: ByteArray = this.ephemeralPublicKey,
            isInitiator: Boolean = this.isInitiator,
            signature: ByteArray = this.signature
        ): Offer = Offer(identityPublicKey, ephemeralPublicKey, isInitiator, signature)

        fun encode(): ByteArray {
            require(identityPublicKey.size in 1..MAX_KEY_BYTES)
            require(ephemeralPublicKey.size in 1..MAX_KEY_BYTES)
            require(signature.size in 1..MAX_SIGNATURE_BYTES)
            val role = if (isInitiator) INITIATOR else RESPONDER
            return ByteBuffer.allocate(1 + 1 + 2 + identityPublicKey.size + 2 +
                ephemeralPublicKey.size + 2 + signature.size)
                .put(VERSION)
                .put(role)
                .putShort(identityPublicKey.size.toShort())
                .put(identityPublicKey)
                .putShort(ephemeralPublicKey.size.toShort())
                .put(ephemeralPublicKey)
                .putShort(signature.size.toShort())
                .put(signature)
                .array()
        }
    }

    fun createOffer(
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        ephemeral: EphemeralSecureSession.EphemeralKeyPair,
        isInitiator: Boolean
    ): Offer {
        val identityBytes = identityPublicKey.encoded
        val ephemeralBytes = ephemeral.publicKeyEncoded
        require(identityBytes.size in 1..MAX_KEY_BYTES)
        require(ephemeralBytes.size in 1..MAX_KEY_BYTES)
        val role = if (isInitiator) INITIATOR else RESPONDER
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(identityPrivateKey)
            update(signedPayload(role, identityBytes, ephemeralBytes))
            sign()
        }
        return Offer(identityBytes.copyOf(), ephemeralBytes.copyOf(), isInitiator, signature)
    }

    /**
     * Exchanges signed ephemeral offers over an already-connected duplex stream and returns
     * an authenticated session. Both peers write their offer before reading, so the exchange
     * works symmetrically over TCP. The caller must still bind the resulting session to one
     * transfer/connection lifecycle and close it when finished.
     */
    fun exchange(
        input: InputStream,
        output: OutputStream,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        expectedFingerprint: String,
        isInitiator: Boolean
    ): EphemeralSecureSession = exchangeFingerprints(
        input,
        output,
        identityPrivateKey,
        identityPublicKey,
        listOf(expectedFingerprint),
        isInitiator
    )

    /**
     * Same exchange but accepts any one of several trusted identity fingerprints. Useful when
     * multiple peers are pinned and the receiver does not want to guess which one connected.
     */
    fun exchangeFingerprints(
        input: InputStream,
        output: OutputStream,
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        expectedFingerprints: Iterable<String>,
        isInitiator: Boolean
    ): EphemeralSecureSession {
        val fingerprints = expectedFingerprints
            .map { it.trim() }
            .filter { it.matches(Regex("(?i)^[0-9a-f]{64}$")) }
            .distinct()
        require(fingerprints.isNotEmpty()) { "At least one trusted fingerprint is required" }

        val ephemeral = EphemeralSecureSession.generateEphemeralKeyPair()
        val offerObject = createOffer(
            identityPrivateKey, identityPublicKey, ephemeral, isInitiator
        )
        verifyOffer(
            offerObject,
            fingerprint(identityPublicKey),
            expectedRemoteIsInitiator = isInitiator
        )
        val localOffer = offerObject.encode()
        val dataOutput = DataOutputStream(output)
        dataOutput.writeInt(localOffer.size)
        dataOutput.write(localOffer)
        dataOutput.flush()

        val dataInput = DataInputStream(input)
        val remoteLength = dataInput.readInt()
        require(remoteLength in 11..MAX_OFFER_BYTES) { "Invalid remote handshake length" }
        val remoteBytes = ByteArray(remoteLength)
        dataInput.readFully(remoteBytes)
        val remoteOffer = decode(remoteBytes)

        var remoteEphemeral: ByteArray? = null
        var lastError: Exception? = null
        for (fingerprint in fingerprints) {
            try {
                remoteEphemeral = verifyOffer(
                    remoteOffer,
                    fingerprint,
                    expectedRemoteIsInitiator = !isInitiator
                )
                break
            } catch (error: Exception) {
                lastError = error
            }
        }
        val remoteKey = remoteEphemeral
            ?: throw lastError ?: IllegalArgumentException("No trusted fingerprint matched")
        return EphemeralSecureSession.establish(ephemeral, remoteKey, isInitiator)
    }

    /** Decodes a bounded wire offer. Cryptographic and trust checks happen in [verifyOffer]. */
    fun decode(encoded: ByteArray): Offer {
        require(encoded.size in 11..MAX_OFFER_BYTES) { "Invalid handshake offer size" }
        val input = ByteBuffer.wrap(encoded)
        require(input.get() == VERSION) { "Unsupported handshake version" }
        val role = input.get()
        require(role == INITIATOR || role == RESPONDER) { "Invalid handshake role" }
        val identity = readField(input, MAX_KEY_BYTES, "identity key")
        val ephemeral = readField(input, MAX_KEY_BYTES, "ephemeral key")
        val signature = readField(input, MAX_SIGNATURE_BYTES, "signature")
        require(!input.hasRemaining()) { "Unexpected trailing handshake data" }
        return Offer(identity, ephemeral, role == INITIATOR, signature)
    }

    /**
     * Verifies the identity pin, role and signature. Returns the verified remote ephemeral key.
     * [expectedFingerprint] is lowercase or uppercase SHA-256 hex (64 characters).
     */
    fun verifyOffer(
        offer: Offer,
        expectedFingerprint: String,
        expectedRemoteIsInitiator: Boolean
    ): ByteArray {
        require(expectedFingerprint.matches(Regex("(?i)^[0-9a-f]{64}$"))) {
            "A 64-character SHA-256 identity fingerprint is required"
        }
        require(offer.isInitiator == expectedRemoteIsInitiator) { "Unexpected handshake role" }
        val identityFingerprint = MessageDigest.getInstance("SHA-256")
            .digest(offer.identityPublicKey)
        val expectedBytes = expectedFingerprint.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        require(MessageDigest.isEqual(identityFingerprint, expectedBytes)) {
            "Peer identity fingerprint does not match the trusted identity"
        }

        val identityKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(offer.identityPublicKey))
        val role = if (offer.isInitiator) INITIATOR else RESPONDER
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(identityKey)
            update(signedPayload(role, offer.identityPublicKey, offer.ephemeralPublicKey))
            verify(offer.signature)
        }
        require(valid) { "Invalid peer handshake signature" }
        return offer.ephemeralPublicKey.copyOf()
    }

    fun fingerprint(publicKey: PublicKey): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
            .joinToString("") { "%02x".format(it) }

    private fun signedPayload(role: Byte, identity: ByteArray, ephemeral: ByteArray): ByteArray =
        ByteBuffer.allocate(DOMAIN.size + 1 + 2 + identity.size + 2 + ephemeral.size)
            .put(DOMAIN)
            .put(role)
            .putShort(identity.size.toShort())
            .put(identity)
            .putShort(ephemeral.size.toShort())
            .put(ephemeral)
            .array()

    private fun readField(input: ByteBuffer, maximum: Int, label: String): ByteArray {
        require(input.remaining() >= 2) { "Missing $label length" }
        val length = input.short.toInt() and 0xffff
        require(length in 1..maximum && input.remaining() >= length) { "Invalid $label length" }
        return ByteArray(length).also(input::get)
    }

    private const val MAX_OFFER_BYTES = 2 + (2 + MAX_KEY_BYTES) * 2 + 2 + MAX_SIGNATURE_BYTES
}
