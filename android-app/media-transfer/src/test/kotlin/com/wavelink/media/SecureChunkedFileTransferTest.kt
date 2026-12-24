package com.wavelink.media

import com.wavelink.security.EphemeralSecureSession
import com.wavelink.security.AuthenticatedPeerHandshake
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SecureChunkedFileTransferTest {
    private fun sessions(): Pair<EphemeralSecureSession, EphemeralSecureSession> {
        val initiator = EphemeralSecureSession.generateEphemeralKeyPair()
        val responder = EphemeralSecureSession.generateEphemeralKeyPair()
        return EphemeralSecureSession.establish(initiator, responder.publicKeyEncoded, true) to
            EphemeralSecureSession.establish(responder, initiator.publicKeyEncoded, false)
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun identity(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    @Test
    fun encryptsMetadataResumeChunksAndTerminatorEndToEnd() {
        val root = Files.createTempDirectory("pulsemesh-secure-transfer").toFile()
        val sourceDir = File(root, "source").apply { mkdirs() }
        val destinationDir = File(root, "destination").apply { mkdirs() }
        val source = File(sourceDir, "payload.bin")
        val expected = ByteArray(180_123) { index -> (index * 31).toByte() }
        source.writeBytes(expected)
        // Simulate a previous interrupted transfer; the secure resume offset must be protected too.
        File(destinationDir, "payload.bin.part").writeBytes(expected.copyOfRange(0, 4096))

        val port = freePort()
        val (senderSession, receiverSession) = sessions()
        val completed = CountDownLatch(1)
        val errors = AtomicReference<Exception?>()
        val received = AtomicReference<File?>()
        val receiver = SecureChunkedFileTransfer(chunkSizeBytes = 8192)
        val sender = SecureChunkedFileTransfer(chunkSizeBytes = 8192)
        try {
            receiver.startReceiver(
                port = port,
                outputDir = destinationDir,
                sessionForClient = { receiverSession },
                onFileComplete = {
                    received.set(it)
                    completed.countDown()
                },
                onError = {
                    errors.compareAndSet(null, it)
                    completed.countDown()
                }
            )
            sender.sendFile("127.0.0.1", port, source, senderSession)
            assertTrue("Transfer did not complete", completed.await(10, TimeUnit.SECONDS))
            errors.get()?.let { throw AssertionError("Secure transfer failed", it) }
            assertArrayEquals(expected, received.get()!!.readBytes())
            assertTrue(!File(destinationDir, "payload.bin.part").exists())
        } finally {
            senderSession.close()
            receiver.close()
            sender.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun authenticatesPeerAndTransfersOnTheSameSocket() {
        val root = Files.createTempDirectory("pulsemesh-authenticated-transfer").toFile()
        val destinationDir = File(root, "received").apply { mkdirs() }
        val source = File(root, "source.bin")
        val expected = ByteArray(97_531) { index -> (index * 17).toByte() }
        source.writeBytes(expected)
        val senderIdentity = identity()
        val receiverIdentity = identity()
        val port = freePort()
        val completed = CountDownLatch(1)
        val errors = AtomicReference<Exception?>()
        val received = AtomicReference<File?>()
        val receiver = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        val sender = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        try {
            receiver.startAuthenticatedReceiver(
                port = port,
                outputDir = destinationDir,
                identityPrivateKey = receiverIdentity.private,
                identityPublicKey = receiverIdentity.public,
                trustedFingerprintForClient = {
                    AuthenticatedPeerHandshake.fingerprint(senderIdentity.public)
                },
                onFileComplete = {
                    received.set(it)
                    completed.countDown()
                },
                onError = {
                    errors.compareAndSet(null, it)
                    completed.countDown()
                }
            )
            sender.sendFileAuthenticated(
                host = "127.0.0.1",
                port = port,
                file = source,
                identityPrivateKey = senderIdentity.private,
                identityPublicKey = senderIdentity.public,
                expectedFingerprint = AuthenticatedPeerHandshake.fingerprint(receiverIdentity.public)
            )
            assertTrue("Authenticated transfer did not complete", completed.await(10, TimeUnit.SECONDS))
            errors.get()?.let { throw AssertionError("Authenticated transfer failed", it) }
            assertArrayEquals(expected, received.get()!!.readBytes())
        } finally {
            receiver.close()
            sender.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun receiverEncryptsAtRestAndSenderDecryptsEncryptedSource() {
        val root = Files.createTempDirectory("pulsemesh-encrypted-transfer").toFile()
        val destinationDir = File(root, "received").apply { mkdirs() }
        val source = File(root, "payload.bin")
        val plaintext = ByteArray(120_000) { index -> (index * 13 + 7).toByte() }
        val cipher = AesGcmSharedFileCipher(ByteArray(32) { it.toByte() })
        val encryptedSource = ByteArrayOutputStream()
        cipher.encrypt(
            plaintext.inputStream(),
            encryptedSource,
            "payload.bin".toByteArray(),
            plaintext.size.toLong()
        )
        source.writeBytes(encryptedSource.toByteArray())
        val identities = pairedIdentities()
        val port = freePort()
        val completed = CountDownLatch(1)
        val errors = AtomicReference<Exception?>()
        val received = AtomicReference<File?>()
        val receiver = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        val sender = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        try {
            receiver.startAuthenticatedReceiverForFingerprints(
                port = port,
                outputDir = destinationDir,
                identityPrivateKey = identities.second.private,
                identityPublicKey = identities.second.public,
                trustedFingerprintsForClient = {
                    setOf(AuthenticatedPeerHandshake.fingerprint(identities.first.public))
                },
                onFileComplete = {
                    received.set(it)
                    completed.countDown()
                },
                onError = {
                    errors.compareAndSet(null, it)
                    completed.countDown()
                },
                cipher = cipher
            )
            sender.sendFileAuthenticated(
                host = "127.0.0.1",
                port = port,
                file = source,
                identityPrivateKey = identities.first.private,
                identityPublicKey = identities.first.public,
                expectedFingerprint = AuthenticatedPeerHandshake.fingerprint(identities.second.public),
                cipher = cipher
            )
            assertTrue("Encrypted transfer did not complete", completed.await(10, TimeUnit.SECONDS))
            errors.get()?.let { throw AssertionError("Encrypted transfer failed", it) }
            val receivedFile = received.get()!!
            val headerFile = receivedFile
            assertNotNull("Received file should be encrypted", cipher.peek(headerFile))
            val header = requireNotNull(cipher.peek(headerFile))
            assertEquals(plaintext.size.toLong(), header.plaintextSize)
            val decrypted = ByteArrayOutputStream()
            cipher.decrypt(receivedFile.inputStream(), decrypted, "payload.bin".toByteArray())
            assertArrayEquals(plaintext, decrypted.toByteArray())
            assertFalse("Plaintext partial should be removed", File(destinationDir, "payload.bin.part").exists())
            assertFalse(
                "Encryption temporary should be removed",
                destinationDir.listFiles()?.any { it.name.contains(".encrypting") } == true
            )
        } finally {
            receiver.close()
            sender.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun refusesToStartSecureTransferWithoutAuthenticatedSession() {
        val root = Files.createTempDirectory("pulsemesh-secure-no-session").toFile()
        val port = freePort()
        val receiver = SecureChunkedFileTransfer()
        val error = CountDownLatch(1)
        try {
            receiver.startReceiver(
                port = port,
                outputDir = root,
                sessionForClient = { null },
                onFileComplete = {},
                onError = { error.countDown() }
            )
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000)
                socket.getOutputStream().write(byteArrayOf(0, 0, 0, 1, 0))
                socket.getOutputStream().flush()
            }
            assertTrue("Unauthenticated client was not rejected", error.await(5, TimeUnit.SECONDS))
            assertTrue(root.listFiles().isNullOrEmpty())
        } finally {
            receiver.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun corruptPartialOfExpectedLengthIsDiscardedAndSenderRetries() {
        val root = Files.createTempDirectory("pulsemesh-secure-corrupt-partial").toFile()
        val destinationDir = File(root, "received").apply { mkdirs() }
        val source = File(root, "payload.bin")
        val expected = ByteArray(180_123) { index -> (index * 31).toByte() }
        source.writeBytes(expected)
        // Same length as a legitimate resume point, but with the wrong bytes. Without recovery
        // the receiver would resume into the corruption and fail on every retry.
        File(destinationDir, "payload.bin.part").writeBytes(ByteArray(4096) { 0x5a })

        val identities = pairedIdentities()
        val senderFingerprint = AuthenticatedPeerHandshake.fingerprint(identities.first.public)
        val receiverFingerprint = AuthenticatedPeerHandshake.fingerprint(identities.second.public)
        val port = freePort()
        val completed = CountDownLatch(1)
        val errors = AtomicReference<Exception?>()
        val received = AtomicReference<File?>()
        val receiver = SecureChunkedFileTransfer(chunkSizeBytes = 8192)
        val sender = SecureChunkedFileTransfer(chunkSizeBytes = 8192)
        try {
            receiver.startAuthenticatedReceiver(
                port = port,
                outputDir = destinationDir,
                identityPrivateKey = identities.second.private,
                identityPublicKey = identities.second.public,
                trustedFingerprintForClient = { senderFingerprint },
                onFileComplete = {
                    received.set(it)
                    completed.countDown()
                },
                onError = {
                    errors.compareAndSet(null, it)
                    completed.countDown()
                }
            )
            sender.sendFileAuthenticated(
                host = "127.0.0.1",
                port = port,
                file = source,
                identityPrivateKey = identities.first.private,
                identityPublicKey = identities.first.public,
                expectedFingerprint = receiverFingerprint,
                maxAttempts = 3
            )
            assertTrue("Transfer did not complete after restart", completed.await(10, TimeUnit.SECONDS))
            assertNull("Receiver reported an error", errors.get())
            assertArrayEquals(expected, received.get()!!.readBytes())
            assertFalse("Corrupt partial should have been discarded", File(destinationDir, "payload.bin.part").exists())
        } finally {
            receiver.close()
            sender.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun retryAfterSuccessfulCompletionIsIdempotent() {
        val root = Files.createTempDirectory("pulsemesh-secure-idempotent").toFile()
        val destinationDir = File(root, "received").apply { mkdirs() }
        val source = File(root, "payload.bin")
        val expected = ByteArray(97_531) { index -> (index * 17).toByte() }
        source.writeBytes(expected)
        val identities = pairedIdentities()
        val port = freePort()
        val receiver = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        val sender = SecureChunkedFileTransfer(chunkSizeBytes = 4096)
        try {
            receiver.startAuthenticatedReceiver(
                port = port,
                outputDir = destinationDir,
                identityPrivateKey = identities.second.private,
                identityPublicKey = identities.second.public,
                trustedFingerprintForClient = { AuthenticatedPeerHandshake.fingerprint(identities.first.public) },
                onFileComplete = {},
                onError = { error -> throw error }
            )
            repeat(2) {
                sender.sendFileAuthenticated(
                    host = "127.0.0.1",
                    port = port,
                    file = source,
                    identityPrivateKey = identities.first.private,
                    identityPublicKey = identities.first.public,
                    expectedFingerprint = AuthenticatedPeerHandshake.fingerprint(identities.second.public)
                )
            }
            assertArrayEquals(expected, File(destinationDir, "payload.bin").readBytes())
        } finally {
            receiver.close()
            sender.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun senderStopsWhenGlobalBudgetIsFull() {
        val root = Files.createTempDirectory("pulsemesh-budget").toFile()
        val file = File(root, "payload.bin")
        file.writeBytes(ByteArray(1000) { it.toByte() })
        val budget = TransferBudget(maxConcurrentTransfers = 1, maxTotalBytes = 1000)
        assertTrue(budget.acquire("other-transfer", 1000))
        val identities = pairedIdentities()
        val sender = SecureChunkedFileTransfer(transferBudget = budget)
        try {
            val error = assertThrows(IOException::class.java) {
                sender.sendFileAuthenticated(
                    host = "127.0.0.1",
                    port = freePort(),
                    file = file,
                    identityPrivateKey = identities.first.private,
                    identityPublicKey = identities.first.public,
                    expectedFingerprint = AuthenticatedPeerHandshake.fingerprint(identities.second.public)
                )
            }
            assertTrue(error.message?.contains("budget") == true)
        } finally {
            sender.close()
            root.deleteRecursively()
        }
    }

    private fun pairedIdentities(): Pair<KeyPair, KeyPair> = identity() to identity()

    @Test
    fun quotaRejectsOverflowAndAllowsRelease() {
        val quota = SecureChunkedFileTransfer.ByteArrayQuota(100)
        assertTrue(quota.reserve(60))
        assertFalse("Quota should reject the second overlapping transfer", quota.reserve(60))
        quota.release(60)
        assertTrue(quota.reserve(60))
        quota.release(60)
        assertTrue(quota.reserve(100))
        assertFalse(quota.reserve(1))
    }

    private fun availablePort(): Int =
        ServerSocket(0).use { it.localPort }
}
