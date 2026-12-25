package com.wavelink.pulsemesh

import android.content.Context
import android.media.AudioManager
import com.wavelink.voice.UdpVoiceEngine
import com.wavelink.voice.VoiceCallHandle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns Android's communication audio focus and mode for exactly one voice session.
 * Uses the API-26-compatible focus overload so Android 8.1 devices remain supported.
 */
internal class CallAudioSession(
    context: Context,
    private val onFocusLost: (Exception) -> Unit
) : AutoCloseable {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val closed = AtomicBoolean(false)
    private val previousMode = audioManager.mode
    private val previousSpeakerState = audioManager.isSpeakerphoneOn
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change <= AudioManager.AUDIOFOCUS_LOSS && !closed.get()) {
            onFocusLost(IllegalStateException("Voice audio focus was lost (change=$change)"))
        }
    }
    private var focusGranted = false

    @Synchronized
    fun start() {
        check(!closed.get()) { "Audio session is already closed" }
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        val result = audioManager.requestAudioFocus(
            focusListener,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
        )
        if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            close()
            throw IllegalStateException("Android did not grant voice-call audio focus")
        }
        focusGranted = true
        // Keep the system-selected earpiece/Bluetooth route; do not force loudspeaker.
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
            runCatching { audioManager.abandonAudioFocus(focusListener) }
            focusGranted = false
        }
        runCatching { audioManager.isSpeakerphoneOn = previousSpeakerState }
        runCatching { audioManager.mode = previousMode }
    }
}
