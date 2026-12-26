package com.wavelink.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import com.wavelink.protocol.MeshHeader
import com.wavelink.protocol.MeshProtocol
import com.wavelink.security.EphemeralSecureSession
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Full-duplex, single-peer UDP voice engine.
 *
 * Audio is captured as 16-bit mono PCM, optionally encoded with [AudioCodec], encrypted as
 * independent UDP datagrams (when a [EphemeralSecureSession] is supplied), and replayed through
 * a [JitterBuffer] so network reordering/latency does not play directly out of the audio track.
 *
 * Received encoded payloads are reordered before decode. Stateful codecs such as Opus are
 * decoded only on the playback thread, and loss concealment advances decoder state in order.
 *
 * The caller must obtain RECORD_AUDIO permission at runtime before calling [startCall] or
 * [startSecureCall], and must ensure the selected UDP port is available for local binding.
 */
class UdpVoiceEngine(
    private val senderShortId: Int,
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
) : AutoCloseable {

    private val running = AtomicBoolean(false)
    private val plaintextReceiveSequence = AtomicLong(0L)

    @Volatile
    private var sendThread: Thread? = null

    @Volatile
    private var receiveThread: Thread? = null

    @Volatile
    private var playerThread: Thread? = null

    @Volatile
    private var receiveSocket: DatagramSocket? = null

    @SuppressLint("MissingPermission")
    @Synchronized
    fun startCall(
        peerHost: String,
        peerShortId: Int,
        udpPort: Int = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
        maxHops: Int = MeshProtocol.MAX_LIVE_VOICE_HOPS,
        onLocalHopExceeded: () -> Unit = {},
        onError: (Exception) -> Unit = {},
        codec: AudioCodec = PcmCodec(),
        jitterPlayoutMs: Long = 60,
        jitterCapacity: Int = 32,
        onMetrics: (JitterBufferStats) -> Unit = {},
        localUdpPort: Int = udpPort
    ) {
        startCallInternal(
            peerHost, peerShortId, udpPort, maxHops, onLocalHopExceeded, onError,
            secureSession = null, codec = codec,
            jitterPlayoutMs = jitterPlayoutMs, jitterCapacity = jitterCapacity,
            onMetrics = onMetrics, localUdpPort = localUdpPort
        )
    }

    /** Starts a call using a session established by the fingerprint-pinned peer handshake. */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun startSecureCall(
        peerHost: String,
        peerShortId: Int,
        secureSession: EphemeralSecureSession,
        udpPort: Int = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
        maxHops: Int = MeshProtocol.MAX_LIVE_VOICE_HOPS,
        onLocalHopExceeded: () -> Unit = {},
        onError: (Exception) -> Unit = {},
        codec: AudioCodec = PcmCodec(),
        jitterPlayoutMs: Long = 60,
        jitterCapacity: Int = 32,
        onMetrics: (JitterBufferStats) -> Unit = {},
        localUdpPort: Int = udpPort
    ) {
        startCallInternal(
            peerHost, peerShortId, udpPort, maxHops, onLocalHopExceeded, onError,
            secureSession = secureSession, codec = codec,
            jitterPlayoutMs = jitterPlayoutMs, jitterCapacity = jitterCapacity,
            onMetrics = onMetrics, localUdpPort = localUdpPort
        )
    }

    @SuppressLint("MissingPermission")
    private fun startCallInternal(
        peerHost: String,
        peerShortId: Int,
        udpPort: Int,
        maxHops: Int,
        onLocalHopExceeded: () -> Unit,
        onError: (Exception) -> Unit,
        secureSession: EphemeralSecureSession?,
        codec: AudioCodec,
        jitterPlayoutMs: Long,
        jitterCapacity: Int,
        onMetrics: (JitterBufferStats) -> Unit,
        localUdpPort: Int
    ) {
        if (maxHops !in 1..MeshProtocol.MAX_LIVE_VOICE_HOPS) {
            onLocalHopExceeded()
            return
        }
        require(peerHost.isNotBlank()) { "Peer host must not be blank" }
        require(udpPort in 1..65535) { "Remote UDP port must be between 1 and 65535" }
        require(localUdpPort in 1..65535) { "Local UDP port must be between 1 and 65535" }
        require(sampleRateHz in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) {
            "Unsupported sample rate: $sampleRateHz"
        }
        require(codec.id in SUPPORTED_CODEC_IDS) {
            "Unsupported audio codec: ${codec.id}"
        }
        require(jitterPlayoutMs >= 0)
        require(jitterCapacity > 0)
        if (!running.compareAndSet(false, true)) return

        var recorder: AudioRecord? = null
        var player: AudioTrack? = null
        var rxSocket: DatagramSocket? = null
        var activeJitter: JitterBuffer? = null

        try {
            val minRecBuf = AudioRecord.getMinBufferSize(
                sampleRateHz,
                channelConfigIn,
                audioFormat
            )
            check(minRecBuf > 0) { "AudioRecord rejected the requested audio format ($minRecBuf)" }

            val minPlayBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
                channelConfigOut,
                audioFormat
            )
            check(minPlayBuf > 0) { "AudioTrack rejected the requested audio format ($minPlayBuf)" }

            // 20 ms of 16-bit mono PCM per frame. The encoded form may be smaller.
            val frameBytes = sampleRateHz / 50 * BYTES_PER_SAMPLE
            val recBufSize = maxOf(minRecBuf, frameBytes * AUDIO_BUFFER_MULTIPLIER)
            val playBufSize = maxOf(minPlayBuf, frameBytes * AUDIO_BUFFER_MULTIPLIER)

            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz,
                channelConfigIn,
                audioFormat,
                recBufSize
            )
            check(recorder.state == AudioRecord.STATE_INITIALIZED) {
                "AudioRecord failed to initialize"
            }

            player = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(audioFormat)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(channelConfigOut)
                        .build()
                )
                .setBufferSizeInBytes(playBufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            check(player.state == AudioTrack.STATE_INITIALIZED) {
                "AudioTrack failed to initialize"
            }

            rxSocket = DatagramSocket(null).apply {
                reuseAddress = false
                bind(InetSocketAddress(localUdpPort))
            }
            receiveSocket = rxSocket

            val targetAddress = InetAddress.getByName(peerHost)
            val activeRecorder = recorder
            val activePlayer = player
            val activeReceiveSocket = rxSocket
            val hopLimit = maxHops
            val jitter = JitterBuffer(
                capacity = jitterCapacity,
                initialPlayoutDelayMs = jitterPlayoutMs,
                silenceFrameBytes = frameBytes
            )
            activeJitter = jitter

            sendThread = Thread({
                try {
                    DatagramSocket().use { txSocket ->
                        val pcmBuffer = ByteArray(frameBytes)
                        activeRecorder.startRecording()

                        while (running.get() && !Thread.currentThread().isInterrupted) {
                            var filled = 0
                            while (filled < pcmBuffer.size && running.get() &&
                                !Thread.currentThread().isInterrupted) {
                                val read = activeRecorder.read(pcmBuffer, filled, pcmBuffer.size - filled)
                                if (read < 0) {
                                    throw IllegalStateException("AudioRecord read failed: $read")
                                }
                                if (read == 0) continue
                                filled += read
                            }
                            if (!running.get() || Thread.currentThread().isInterrupted) break
                            if (filled != pcmBuffer.size) continue
                            val encoded = codec.encode(pcmBuffer.copyOf())

                            val header = MeshHeader(
                                type = MeshProtocol.TYPE_VOICE_FRAME,
                                hopCount = 0,
                                maxHops = hopLimit.toByte(),
                                flags = 0,
                                senderShortId = senderShortId,
                                targetShortId = peerShortId,
                                payloadLength = encoded.size
                            ).toBytes()

                            val packetData = ByteArray(header.size + encoded.size)
                            System.arraycopy(header, 0, packetData, 0, header.size)
                            System.arraycopy(encoded, 0, packetData, header.size, encoded.size)

                            val wireData = secureSession?.encryptDatagram(packetData) ?: packetData
                            txSocket.send(
                                DatagramPacket(
                                    wireData,
                                    wireData.size,
                                    targetAddress,
                                    udpPort
                                )
                            )
                        }
                    }
                } catch (error: Exception) {
                    if (running.get()) failCall(error, onError)
                } finally {
                    runCatching { activeRecorder.stop() }
                    activeRecorder.release()
                }
            }, "pulsemesh-voice-tx").apply {
                isDaemon = true
            }

            receiveThread = Thread({
                try {
                    val maxEncodedBytes = when (codec.id) {
                        0 -> frameBytes
                        1 -> frameBytes / 2
                        2 -> MAX_OPUS_PACKET_BYTES
                        else -> throw IllegalArgumentException("Unsupported audio codec: ${codec.id}")
                    }
                    val rxBuffer = ByteArray(MeshHeader.HEADER_SIZE + maxEncodedBytes + SECURE_PACKET_OVERHEAD_BYTES)
                    while (running.get() && !Thread.currentThread().isInterrupted) {
                        val datagram = DatagramPacket(rxBuffer, rxBuffer.size)
                        activeReceiveSocket.receive(datagram)

                        val sequence: Long
                        val packetBytes: ByteArray
                        if (secureSession != null) {
                            val decrypted = try {
                                secureSession.decryptDatagramWithSequence(
                                    datagram.data.copyOfRange(datagram.offset, datagram.offset + datagram.length)
                                )
                            } catch (_: Exception) {
                                continue
                            }
                            sequence = decrypted.sequence
                            packetBytes = decrypted.plaintext
                        } else {
                            sequence = plaintextReceiveSequence.incrementAndGet()
                            packetBytes = datagram.data.copyOfRange(datagram.offset, datagram.offset + datagram.length)
                        }
                        if (packetBytes.size < MeshHeader.HEADER_SIZE) continue

                        val header = runCatching { MeshHeader.fromBytes(packetBytes) }
                            .getOrNull() ?: continue

                        val hopCount = header.hopCount.toInt() and 0xFF
                        val packetMaxHops = header.maxHops.toInt() and 0xFF
                        val expectedLength = MeshHeader.HEADER_SIZE + header.payloadLength

                        if (header.type != MeshProtocol.TYPE_VOICE_FRAME) continue
                        if (header.senderShortId != peerShortId) continue
                        if (header.targetShortId != senderShortId) continue
                        if (header.payloadLength !in 1..maxEncodedBytes) continue
                        if (packetBytes.size != expectedLength) continue
                        if (packetMaxHops !in 1..MeshProtocol.MAX_LIVE_VOICE_HOPS) continue
                        if (hopCount > packetMaxHops || hopCount > hopLimit) continue

                        val encodedPayload = packetBytes.copyOfRange(MeshHeader.HEADER_SIZE, packetBytes.size)
                        jitter.enqueue(
                            AudioPacket(
                                sequence = sequence,
                                payload = encodedPayload,
                                receivedAtMs = System.currentTimeMillis()
                            )
                        )
                    }
                } catch (error: SocketException) {
                    if (running.get()) failCall(error, onError)
                } catch (error: Exception) {
                    if (running.get()) failCall(error, onError)
                }
            }, "pulsemesh-voice-rx").apply {
                isDaemon = true
            }

            playerThread = Thread({
                try {
                    activePlayer.play()
                    var lastMetricsAtMs = 0L
                    var lastDecodedPcm: ByteArray? = null
                    while (running.get() && !Thread.currentThread().isInterrupted) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastMetricsAtMs >= METRICS_INTERVAL_MS) {
                            runCatching { onMetrics(jitter.stats()) }
                            lastMetricsAtMs = nowMs
                        }
                        val frame = jitter.poll(nowMs)
                        if (frame == null) {
                            Thread.sleep(5)
                            continue
                        }
                        val pcm = if (frame.concealed) {
                            codec.conceal(lastDecodedPcm, frameBytes / BYTES_PER_SAMPLE)
                        } else {
                            codec.decode(frame.payload).also { decoded ->
                                require(decoded.size == frameBytes) {
                                    "Codec ${codec.id} returned ${decoded.size} PCM bytes; expected $frameBytes"
                                }
                                lastDecodedPcm = decoded
                            }
                        }
                        val written = activePlayer.write(
                            pcm,
                            0,
                            pcm.size,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (written < 0) {
                            throw IllegalStateException("AudioTrack write failed: $written")
                        }
                    }
                } catch (error: Exception) {
                    if (running.get()) failCall(error, onError)
                } finally {
                    runCatching { activePlayer.stop() }
                    activePlayer.release()
                }
            }, "pulsemesh-voice-player").apply {
                isDaemon = true
            }

            playerThread?.start()
            sendThread?.start()
            receiveThread?.start()
        } catch (error: Exception) {
            running.set(false)
            runCatching { rxSocket?.close() }
            receiveSocket = null
            runCatching { recorder?.release() }
            runCatching { player?.release() }
            activeJitter?.clear()
            sendThread = null
            receiveThread = null
            playerThread = null
            onError(error)
        }
    }

    /** Stops the call and closes the receive socket to unblock a blocking UDP receive. */
    @Synchronized
    fun stopCall() {
        if (!running.getAndSet(false)) return

        runCatching { receiveSocket?.close() }
        receiveSocket = null

        sendThread?.interrupt()
        receiveThread?.interrupt()
        playerThread?.interrupt()
        sendThread = null
        receiveThread = null
        playerThread = null
    }

    override fun close() = stopCall()

    private fun failCall(error: Exception, onError: (Exception) -> Unit) {
        if (!running.compareAndSet(true, false)) return
        runCatching { receiveSocket?.close() }
        receiveSocket = null
        onError(error)
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ: Int = 16_000
        const val MIN_SAMPLE_RATE_HZ: Int = 8_000
        const val MAX_SAMPLE_RATE_HZ: Int = 48_000
        const val BYTES_PER_SAMPLE: Int = 2
        const val AUDIO_BUFFER_MULTIPLIER: Int = 4
        private val channelConfigIn = AudioFormat.CHANNEL_IN_MONO
        private val channelConfigOut = AudioFormat.CHANNEL_OUT_MONO
        private val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        private const val SECURE_PACKET_OVERHEAD_BYTES: Int = 24
        private const val METRICS_INTERVAL_MS: Long = 1_000L
        private const val MAX_OPUS_PACKET_BYTES: Int = 1_275
        private val SUPPORTED_CODEC_IDS = setOf(0, 1, 2)
    }
}
