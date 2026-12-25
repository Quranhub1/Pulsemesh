package com.wavelink.pulsemesh

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer

/**
 * Plays the caller-only outgoing ringback locally and temporarily owns media audio focus.
 * Players that honor Android audio focus pause while the call is ringing and may resume
 * automatically when focus is abandoned.
 */
internal class OutgoingCallRingtone(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var player: MediaPlayer? = null
    private var focusRequest: AudioFocusRequest? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        synchronized(this) {
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    runCatching {
                        player?.let { current ->
                            if (!current.isPlaying) current.start()
                        }
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    runCatching {
                        player?.let { current ->
                            if (current.isPlaying) current.pause()
                        }
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> stopLocked()
            }
        }
    }

    @Synchronized
    fun start() {
        stopLocked()

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(audioAttributes)
            .setOnAudioFocusChangeListener(focusListener)
            .setWillPauseWhenDucked(true)
            .build()

        val result = audioManager.requestAudioFocus(request)
        check(result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            "Android did not grant audio focus for the outgoing call ringtone"
        }
        focusRequest = request

        try {
            val afd = appContext.resources.openRawResourceFd(R.raw.look_how_far_ive_come)
                ?: throw IllegalStateException("Outgoing call ringtone resource is missing")
            val mediaPlayer = MediaPlayer()
            try {
                mediaPlayer.setAudioAttributes(audioAttributes)
                afd.use {
                    mediaPlayer.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                }
                mediaPlayer.isLooping = true
                mediaPlayer.prepare()
                mediaPlayer.start()
                player = mediaPlayer
            } catch (error: Exception) {
                mediaPlayer.release()
                throw error
            }
        } catch (error: Exception) {
            abandonFocusLocked()
            throw error
        }
    }

    @Synchronized
    fun stop() = stopLocked()

    private fun stopLocked() {
        player?.let { current ->
            runCatching { if (current.isPlaying) current.stop() }
            runCatching { current.reset() }
            runCatching { current.release() }
        }
        player = null
        abandonFocusLocked()
    }

    private fun abandonFocusLocked() {
        focusRequest?.let { request ->
            runCatching { audioManager.abandonAudioFocusRequest(request) }
        }
        focusRequest = null
    }

    override fun close() = stop()

    companion object {
        // Keep this class independent of newer focus APIs; minSdk is 26.
    }
}
