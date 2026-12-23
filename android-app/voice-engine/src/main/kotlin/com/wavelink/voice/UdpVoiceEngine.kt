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

/**
 * Full-duplex, single-peer UDP voice engine using 16-bit mono PCM frames.
 *
 * This is a low-level transport/audio prototype, not a production VoIP codec. PCM is
 * uncompressed. When [secureSession] is supplied, the complete mesh header and PCM payload
 * are encrypted and authenticated with replay-window handling; otherwise packets are plaintext.
 * A codec, jitter buffer, congestion control, and authenticated call signaling are still needed.
 *
 * The caller must obtain RECORD_AUDIO permission at runtime before calling [startCall].
 * The caller must also ensure the selected UDP port is available for local binding.
 */
class UdpVoiceEngine(
    private val senderShortId: Int,
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ
) : AutoCloseable {

    private val running = AtomicBoolean(false)

    @Volatile
    private var sendThread: Thread? = null

    @Volatile
    private var receiveThread: Thread? = null

    @Volatile
    private var receiveSocket: DatagramSocket? = null

    private val channelConfigIn = AudioFormat.CHANNEL_IN_MONO
    private val channelConfigOut = AudioFormat.CHANNEL_OUT_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    /**
     * Starts a full-duplex call with one peer.
     *
     * The local UDP receiver binds to [udpPort]. The sender transmits to the peer's same
     * port using a separate ephemeral local socket. This assumes the peer has also bound
     * its receiver to that port and that the network permits peer-to-peer UDP traffic.
     *
     * [maxHops] is rejected if outside 1..MAX_LIVE_VOICE_HOPS; it is never silently clamped.
     */
    @SuppressLint("MissingPermission")
    @Synchronized
    fun startCall(
        peerHost: String,
        peerShortId: Int,
        udpPort: Int = MeshProtocol.DEFAULT_VOICE_UDP_PORT,
        maxHops: Int = MeshProtocol.MAX_LIVE_VOICE_HOPS,
        onLocalHopExceeded: () -> Unit = {},
        onError: (Exception) -> Unit = {}
    ) {
        startCallInternal(peerHost, peerShortId, udpPort, maxHops, onLocalHopExceeded, onError, null)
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
        onError: (Exception) -> Unit = {}
    ) {
        startCallInternal(
            peerHost, peerShortId, udpPort, maxHops, onLocalHopExceeded, onError, secureSession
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
        secureSession: EphemeralSecureSession?
    ) {
        if (maxHops !in 1..MeshProtocol.MAX_LIVE_VOICE_HOPS) {
            onLocalHopExceeded()
            return
        }
        require(peerHost.isNotBlank()) { "Peer host must not be blank" }
        require(udpPort in 1..65535) { "UDP port must be between 1 and 65535" }
        require(sampleRateHz in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) {
            "Unsupported sample rate: $sampleRateHz"
        }
        if (!running.compareAndSet(false, true)) return

        var recorder: AudioRecord? = null
        var player: AudioTrack? = null
        var rxSocket: DatagramSocket? = null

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

            // 20 ms of 16-bit mono PCM per frame.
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
                bind(InetSocketAddress(udpPort))
            }
            receiveSocket = rxSocket

            val targetAddress = InetAddress.getByName(peerHost)
            val activeRecorder = recorder
            val activePlayer = player
            val activeReceiveSocket = rxSocket
            val hopLimit = maxHops

            sendThread = Thread({
                try {
                    DatagramSocket().use { txSocket ->
                        val pcmBuffer = ByteArray(frameBytes)
                        activeRecorder.startRecording()

                        while (running.get() && !Thread.currentThread().isInterrupted) {
                            val read = activeRecorder.read(pcmBuffer, 0, pcmBuffer.size)
                            if (read < 0) {
                                throw IllegalStateException("AudioRecord read failed: $read")
                            }
                            if (read == 0) continue

                            val header = MeshHeader(
                                type = MeshProtocol.TYPE_VOICE_FRAME,
                                hopCount = 0,
                                maxHops = hopLimit.toByte(),
                                flags = 0,
                                senderShortId = senderShortId,
                                targetShortId = peerShortId,
                                payloadLength = read
                            ).toBytes()

                            val packetData = ByteArray(header.size + read)
                            System.arraycopy(header, 0, packetData, 0, header.size)
                            System.arraycopy(pcmBuffer, 0, packetData, header.size, read)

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
                    val rxBuffer = ByteArray(MeshHeader.HEADER_SIZE + frameBytes + SECURE_PACKET_OVERHEAD_BYTES)
                    activePlayer.play()

                    while (running.get() && !Thread.currentThread().isInterrupted) {
                        val datagram = DatagramPacket(rxBuffer, rxBuffer.size)
                        activeReceiveSocket.receive(datagram)

                        val packetBytes = if (secureSession != null) {
                            try {
                                secureSession.decryptDatagram(
                                    datagram.data.copyOfRange(datagram.offset, datagram.offset + datagram.length)
                                )
                            } catch (_: Exception) {
                                continue
                            }
                        } else {
                            datagram.data.copyOfRange(datagram.offset, datagram.offset + datagram.length)
                        }
                        if (packetBytes.size < MeshHeader.HEADER_SIZE) continue

                        val headerBytes = packetBytes.copyOfRange(0, MeshHeader.HEADER_SIZE)
                        val header = runCatching { MeshHeader.fromBytes(headerBytes) }
                            .getOrNull() ?: continue

                        val hopCount = header.hopCount.toInt() and 0xFF
                        val packetMaxHops = header.maxHops.toInt() and 0xFF
                        val expectedLength = MeshHeader.HEADER_SIZE + header.payloadLength

                        if (header.type != MeshProtocol.TYPE_VOICE_FRAME) continue
                        if (header.senderShortId != peerShortId) continue
                        if (header.targetShortId != senderShortId) continue
                        if (header.payloadLength !in 1..frameBytes) continue
                        if (packetBytes.size != expectedLength) continue
                        if (packetMaxHops !in 1..MeshProtocol.MAX_LIVE_VOICE_HOPS) continue
                        if (hopCount > packetMaxHops || hopCount > hopLimit) continue

                        val pcmOffset = MeshHeader.HEADER_SIZE
                        val written = activePlayer.write(
                            packetBytes,
                            pcmOffset,
                            header.payloadLength,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (written < 0) {
                            throw IllegalStateException("AudioTrack write failed: $written")
                        }
                    }
                } catch (error: SocketException) {
                    if (running.get()) failCall(error, onError)
                } catch (error: Exception) {
                    if (running.get()) failCall(error, onError)
                } finally {
                    runCatching { activePlayer.stop() }
                    activePlayer.release()
                }
            }, "pulsemesh-voice-rx").apply {
                isDaemon = true
            }

            sendThread?.start()
            receiveThread?.start()
        } catch (error: Exception) {
            running.set(false)
            runCatching { rxSocket?.close() }
            receiveSocket = null
            runCatching { recorder?.release() }
            runCatching { player?.release() }
            sendThread = null
            receiveThread = null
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
        sendThread = null
        receiveThread = null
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
        private const val SECURE_PACKET_OVERHEAD_BYTES: Int = 24
    }
}
