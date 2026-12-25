package com.wavelink.security

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * First-contact shake pairing cryptographic transcript.
 *
 * Motion data is only a candidate-correlation signal. Authentication comes from the
 * identity-key signature over the complete hello and ephemeral ECDH key agreement.
 * Call verifyHello() against the fingerprint shown to the user before deriving a session.
 */
object ShakePairingCrypto {
    private const val VERSION: Byte = 1
    private const val INITIATOR: Byte = 1
    private const val RESPONDER: Byte = 2
    private const val MAX_KEY_BYTES = 2048
    private const val MAX_SIGNATURE_BYTES = 256
    private const val NONCE_BYTES = 32
    private const val PEER_ID_BYTES = 16
    private const val COMMITMENT_BYTES = 32
    private const val SAS_DOMAIN = "Pulsemesh shake-pair SAS v1"
    private const val LINK_DOMAIN = "Pulsemesh shake-pair link key v1"
    private const val HELLO_DOMAIN = "Pulsemesh shake-pair hello v1"

    class Hello internal constructor(
        identityPublicKey: ByteArray,
        ephemeralPublicKey: ByteArray,
        nonce: ByteArray,
        peerId: ByteArray,
        motionCommitment: ByteArray,
        val isInitiator: Boolean,
        signature: ByteArray
    ) {
        private val identity = identityPublicKey.copyOf()
        private val ephemeral = ephemeralPublicKey.copyOf()
        private val nonceBytes = nonce.copyOf()
        private val peerIdBytes = peerId.copyOf()
        private val commitment = motionCommitment.copyOf()
        private val signatureBytes = signature.copyOf()

        val identityPublicKey get() = identity.copyOf()
        val ephemeralPublicKey get() = ephemeral.copyOf()
        val nonce get() = nonceBytes.copyOf()
        val peerId get() = peerIdBytes.copyOf()
        val motionCommitment get() = commitment.copyOf()
        val signature get() = signatureBytes.copyOf()

        fun encode(): ByteArray {
            require(identity.size in 1..MAX_KEY_BYTES)
            require(ephemeral.size in 1..MAX_KEY_BYTES)
            require(signatureBytes.size in 1..MAX_SIGNATURE_BYTES)
            return ByteBuffer.allocate(
                2 + 2 + identity.size + 2 + ephemeral.size + NONCE_BYTES +
                    PEER_ID_BYTES + COMMITMENT_BYTES + 2 + signatureBytes.size
            ).put(VERSION).put(if (isInitiator) INITIATOR else RESPONDER)
                .putShort(identity.size.toShort()).put(identity)
                .putShort(ephemeral.size.toShort()).put(ephemeral)
                .put(nonceBytes).put(peerIdBytes).put(commitment)
                .putShort(signatureBytes.size.toShort()).put(signatureBytes).array()
        }
    }

    class Result internal constructor(
        val sasCode: String,
        transcriptHash: ByteArray,
        linkKey: ByteArray
    ) {
        private val transcript = transcriptHash.copyOf()
        private val key = linkKey.copyOf()
        val transcriptHash: ByteArray get() = transcript.copyOf()
        val linkKey: ByteArray get() = key.copyOf()
        fun destroy() { key.fill(0); transcript.fill(0) }
    }

    fun createMotionCommitment(summary: ByteArray, nonce: ByteArray, peerId: ByteArray): ByteArray {
        require(summary.size in 1..128) { "Motion summary must be 1..128 bytes" }
        require(nonce.size == NONCE_BYTES) { "Nonce must be 32 bytes" }
        require(peerId.size == PEER_ID_BYTES) { "Ephemeral peer ID must be 16 bytes" }
        return sha256(HELLO_DOMAIN.toByteArray(Charsets.UTF_8) + byteArrayOf(0x4d) +
            lengthPrefix(summary) + nonce + peerId)
    }

    fun verifyMotionReveal(
        summary: ByteArray,
        nonce: ByteArray,
        peerId: ByteArray,
        expectedCommitment: ByteArray
    ): Boolean {
        if (expectedCommitment.size != COMMITMENT_BYTES) return false
        return MessageDigest.isEqual(
            createMotionCommitment(summary, nonce, peerId), expectedCommitment
        )
    }

    fun createHello(
        identityPrivateKey: PrivateKey,
        identityPublicKey: PublicKey,
        ephemeralPublicKey: ByteArray,
        nonce: ByteArray,
        peerId: ByteArray,
        motionCommitment: ByteArray,
        isInitiator: Boolean
    ): Hello {
        require(ephemeralPublicKey.size in 1..MAX_KEY_BYTES)
        require(nonce.size == NONCE_BYTES)
        require(peerId.size == PEER_ID_BYTES)
        require(motionCommitment.size == COMMITMENT_BYTES)
        val payload = signedPayload(
            identityPublicKey.encoded, ephemeralPublicKey, nonce, peerId,
            motionCommitment, isInitiator
        )
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(identityPrivateKey); update(payload); sign()
        }
        return Hello(
            identityPublicKey.encoded, ephemeralPublicKey, nonce, peerId,
            motionCommitment, isInitiator, signature
        )
    }

    fun decode(encoded: ByteArray): Hello {
        require(encoded.size in 2 + 2 + 1 + 2 + 1 + NONCE_BYTES + PEER_ID_BYTES +
            COMMITMENT_BYTES + 2 + 1..MAX_HELLO_BYTES) { "Invalid shake hello size" }
        val input = ByteBuffer.wrap(encoded)
        require(input.get() == VERSION) { "Unsupported shake pairing version" }
        val role = input.get()
        require(role == INITIATOR || role == RESPONDER) { "Invalid shake pairing role" }
        val identity = readField(input, MAX_KEY_BYTES, "identity key")
        val ephemeral = readField(input, MAX_KEY_BYTES, "ephemeral key")
        require(input.remaining() >= NONCE_BYTES + PEER_ID_BYTES + COMMITMENT_BYTES + 2) {
            "Truncated shake hello"
        }
        val nonce = ByteArray(NONCE_BYTES).also(input::get)
        val peerId = ByteArray(PEER_ID_BYTES).also(input::get)
        val commitment = ByteArray(COMMITMENT_BYTES).also(input::get)
        val signature = readField(input, MAX_SIGNATURE_BYTES, "signature")
        require(!input.hasRemaining()) { "Unexpected trailing shake hello data" }
        return Hello(identity, ephemeral, nonce, peerId, commitment, role == INITIATOR, signature)
    }

    /** Verify the identity pin, role and signature before accepting the ephemeral key. */
    fun verifyHello(
        hello: Hello,
        expectedFingerprint: String,
        expectedRemoteIsInitiator: Boolean
    ): ByteArray {
        require(expectedFingerprint.matches(Regex("(?i)^[0-9a-f]{64}$"))) {
            "Expected a SHA-256 fingerprint"
        }
        require(hello.isInitiator == expectedRemoteIsInitiator) { "Unexpected peer role" }
        val actual = sha256(hello.identityPublicKey)
        val expected = expectedFingerprint.chunked(2)
            .map { it.toInt(16).toByte() }.toByteArray()
        require(MessageDigest.isEqual(actual, expected)) { "Peer identity fingerprint mismatch" }
        val identityKey = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(hello.identityPublicKey))
        val valid = Signature.getInstance("SHA256withECDSA").run {
            initVerify(identityKey)
            update(signedPayload(
                hello.identityPublicKey, hello.ephemeralPublicKey, hello.nonce,
                hello.peerId, hello.motionCommitment, hello.isInitiator
            ))
            verify(hello.signature)
        }
        require(valid) { "Invalid shake pairing hello signature" }
        return hello.ephemeralPublicKey
    }

    /**
     * Derive the same six-digit SAS and 256-bit transport link key on both peers.
     * The caller must first verify the remote hello and must require explicit local and
     * remote SAS confirmation before persisting trust or upgrading the transport.
     */
    fun deriveResult(
        localEphemeralPrivateKey: PrivateKey,
        localHello: Hello,
        verifiedRemoteEphemeralPublicKey: ByteArray,
        remoteHello: Hello
    ): Result {
        require(localHello.isInitiator != remoteHello.isInitiator) { "Roles must be complementary" }
        require(localHello.peerId.contentEquals(remoteHello.peerId).not()) {
            "Peer IDs must be unique"
        }
        require(MessageDigest.isEqual(remoteHello.ephemeralPublicKey, verifiedRemoteEphemeralPublicKey)) {
            "Verified remote key must match the signed remote hello"
        }
        val initiatorHello = if (localHello.isInitiator) localHello else remoteHello
        val responderHello = if (localHello.isInitiator) remoteHello else localHello
        val transcript = HELLO_DOMAIN.toByteArray(Charsets.UTF_8) +
            lengthPrefix(initiatorHello.encode()) + lengthPrefix(responderHello.encode())
        val transcriptHash = sha256(transcript)

        val remotePublic = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(verifiedRemoteEphemeralPublicKey))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(localEphemeralPrivateKey)
        agreement.doPhase(remotePublic, true)
        val sharedSecret = agreement.generateSecret()
        try {
            val sasMaterial = hkdf(sharedSecret, transcriptHash, SAS_DOMAIN.toByteArray(), 32)
            val linkKey = hkdf(sharedSecret, transcriptHash, LINK_DOMAIN.toByteArray(), 32)
            try {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(sasMaterial, "HmacSHA256"))
                val sasBytes = mac.doFinal(transcriptHash)
                val raw = ByteBuffer.wrap(sasBytes, 0, 4).int.toLong() and 0xffffffffL
                val code = (raw % 1_000_000L).toString().padStart(6, '0')
                return Result(code, transcriptHash, linkKey)
            } finally {
                sasMaterial.fill(0)
                linkKey.fill(0)
            }
        } finally {
            sharedSecret.fill(0)
        }
    }

    fun fingerprint(publicKey: ByteArray): String =
        sha256(publicKey).joinToString("") { "%02x".format(it) }

    private fun signedPayload(
        identity: ByteArray, ephemeral: ByteArray, nonce: ByteArray, peerId: ByteArray,
        commitment: ByteArray, isInitiator: Boolean
    ): ByteArray = HELLO_DOMAIN.toByteArray(Charsets.UTF_8) + byteArrayOf(VERSION,
        if (isInitiator) INITIATOR else RESPONDER) + lengthPrefix(identity) +
        lengthPrefix(ephemeral) + nonce + peerId + commitment

    private fun readField(input: ByteBuffer, maximum: Int, name: String): ByteArray {
        require(input.remaining() >= 2) { "Missing $name length" }
        val size = input.short.toInt() and 0xffff
        require(size in 1..maximum && input.remaining() >= size) { "Invalid $name length" }
        return ByteArray(size).also(input::get)
    }

    private fun lengthPrefix(value: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + value.size).putInt(value.size).put(value).array()

    private fun sha256(value: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(value)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        try {
            val output = ByteArray(length)
            var previous = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(previous); mac.update(info); mac.update(counter.toByte())
                val block = mac.doFinal()
                val count = minOf(block.size, length - offset)
                block.copyInto(output, offset, 0, count)
                previous.fill(0); previous = block
                offset += count; counter++
            }
            previous.fill(0)
            return output
        } finally {
            prk.fill(0)
        }
    }

    private const val MAX_HELLO_BYTES =
        2 + (2 + MAX_KEY_BYTES) * 2 + NONCE_BYTES + PEER_ID_BYTES + COMMITMENT_BYTES +
            2 + MAX_SIGNATURE_BYTES
}
