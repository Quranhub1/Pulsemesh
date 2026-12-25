package com.wavelink.pulsemesh

import android.content.Context
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioDeviceInfo
import android.os.Build
import com.wavelink.voice.UdpVoiceEngine
import com.wavelink.voice.VoiceCallHandle
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Owns Android's communication audio focus and mode for exactly one voice session.
 * Voice calls request long-lived focus; transient focus interruptions do not tear down
 * an otherwise healthy call.
 */
internal class CallAudioSession(
    context: Context,
    private val onFocusLost: (Exception) -> Unit
) : AutoCloseable {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val closed = AtomicBoolean(false)
    private val previousMode = audioManager.mode
    private val previousSpeakerState = audioManager.isSpeakerphoneOn
    private val previousCommunicationDevice: AudioDeviceInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audioManager.communicationDevice else null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        // Only permanent loss invalidates the call. A transient loss (navigation prompts,
        // assistant overlays, etc.) must not be reported as a network/media failure.
        if (change == AudioManager.AUDIOFOCUS_LOSS && !closed.get()) {
            onFocusLost(IllegalStateException("Voice audio focus was permanently lost"))
        }
    }
    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setOnAudioFocusChangeListener(focusListener)
        .setWillPauseWhenDucked(true)
        .build()
    private var focusGranted = false

    @Synchronized
    fun start() {
        check(!closed.get()) { "Audio session is already closed" }
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val result = audioManager.requestAudioFocus(focusRequest)
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            close()
            throw IllegalStateException("Android did not grant voice-call audio focus")
        }
        focusGranted = true
        // Keep the system-selected earpiece/Bluetooth route; do not force loudspeaker.
    }

    @Synchronized
    fun setSpeakerphone(enabled: Boolean) {
        check(!closed.get()) { "Call audio session is not active" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (enabled) {
                val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } ?: throw IllegalStateException("Built-in speaker is not available for this call")
                check(audioManager.setCommunicationDevice(speaker)) {
                    "Android could not route call audio to the loudspeaker"
                }
            } else {
                val preferred = previousCommunicationDevice?.let { previous ->
                    audioManager.availableCommunicationDevices.firstOrNull { it.id == previous.id }
                }
                if (preferred != null) audioManager.setCommunicationDevice(preferred)
                else audioManager.clearCommunicationDevice()
            }
        } else {
            audioManager.isSpeakerphoneOn = enabled
        }
    }

    @Synchronized
    fun isSpeakerphoneEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else audioManager.isSpeakerphoneOn

    @Synchronized
    fun setCallVolumePercent(percent: Int) {
        check(!closed.get()) { "Call audio session is not active" }
        val maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        val target = (maximum * percent.coerceIn(0, 100) / 100f).roundToInt().coerceIn(0, maximum)
        audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
    }

    @Synchronized
    fun callVolumePercent(): Int {
        val maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        if (maximum <= 0) return 0
        return (audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) * 100f / maximum)
            .roundToInt().coerceIn(0, 100)
    }

    fun bind(engine: UdpVoiceEngine): VoiceCallHandle = object : VoiceCallHandle {
        override fun stop() {
            try {
                engine.stopCall()
            } finally {
                close()
            }
        }
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (focusGranted) {
            runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
            focusGranted = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val previous = previousCommunicationDevice?.let { saved ->
                    audioManager.availableCommunicationDevices.firstOrNull { it.id == saved.id }
                }
                if (previous != null) audioManager.setCommunicationDevice(previous)
                else audioManager.clearCommunicationDevice()
            }
        } else {
            runCatching { audioManager.isSpeakerphoneOn = previousSpeakerState }
        }
        runCatching { audioManager.mode = previousMode }
    }
}
