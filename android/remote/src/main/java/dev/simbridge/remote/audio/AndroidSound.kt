package dev.simbridge.remote.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import java.util.concurrent.Executor

/**
 * The voice path of this phone, at 16 kHz mono whatever the hardware does: Android converts for the earpiece, a Bluetooth headset (8, 16 or 32 kHz) or a car, and goes on
 * with another device by itself. [onSilenced]: Android gives this app silence instead of the microphone, or not any more; on [callbacks].
 */
class AndroidSound(private val callbacks: Executor, private val onSilenced: (Boolean) -> Unit) : SoundHardware {
    override fun microphone(): SoundHardware.Microphone? {
        val record = try {
            open()
        } catch (_: RuntimeException) {
            null // no permission, or in use
        } ?: return null
        return Microphone(record)
    }

    @SuppressLint("MissingPermission") // asked before, and caught
    private fun open(): AudioRecord? {
        val least = AudioRecord.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (least <= 0) return null
        // Echo cancellation, noise suppression and gain control as the phone has them for calls.
        val record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(Pcm.RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(least * 2, Pcm.BYTES * 4)).build()
        if (record.state == AudioRecord.STATE_INITIALIZED) {
            record.startRecording()
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) return record
        }
        record.release()
        return null
    }

    private inner class Microphone(private val record: AudioRecord) : SoundHardware.Microphone {
        /** Where the voice path does not have them already. Gain is left to the phone and [VoiceGain]. */
        private val effects: List<AudioEffect> = listOfNotNull(
            effect { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(record.audioSessionId) else null },
            effect { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(record.audioSessionId) else null },
        )
        private val watch = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: List<AudioRecordingConfiguration>) {
                if (Build.VERSION.SDK_INT < 29) return
                configs.firstOrNull { it.clientAudioSessionId == record.audioSessionId }?.let { onSilenced(it.isClientSilenced) }
            }
        }
        private var isClosed = false

        init {
            // Android 8 and 9 do not say when another app takes the microphone away.
            if (Build.VERSION.SDK_INT >= 29) try {
                record.registerAudioRecordingCallback(callbacks, watch)
            } catch (_: RuntimeException) {
                // Then nobody says it.
            }
        }

        private fun effect(make: () -> AudioEffect?): AudioEffect? = try {
            make()?.also { if (!it.enabled) it.enabled = true }
        } catch (_: RuntimeException) {
            null
        }

        override fun read(frame: ShortArray): Boolean {
            var at = 0
            while (at < frame.size) {
                val n = record.read(frame, at, frame.size - at)
                if (n <= 0) return false
                at += n
            }
            return true
        }

        override fun close() {
            synchronized(this) {
                if (isClosed) return
                isClosed = true
            }
            if (Build.VERSION.SDK_INT >= 29) quietly { record.unregisterAudioRecordingCallback(watch) }
            effects.forEach { quietly { it.release() } }
            quietly { record.stop() }
            quietly { record.release() }
        }
    }

    override fun speaker(): SoundHardware.Speaker? {
        val track = try {
            play()
        } catch (_: RuntimeException) {
            null
        } ?: return null
        return object : SoundHardware.Speaker {
            private var isClosed = false

            override fun write(frame: ShortArray): Boolean {
                var at = 0
                while (at < frame.size) {
                    val n = track.write(frame, at, frame.size - at)
                    if (n <= 0) return false
                    at += n
                }
                return true
            }

            override fun close() {
                synchronized(this) {
                    if (isClosed) return
                    isClosed = true
                }
                quietly { track.pause() }
                quietly { track.flush() }
                quietly { track.release() }
            }
        }
    }

    private fun play(): AudioTrack? {
        val least = AudioTrack.getMinBufferSize(Pcm.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (least <= 0) return null
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(Pcm.RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(least, Pcm.BYTES * 2)).setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
        if (track.state == AudioTrack.STATE_INITIALIZED) {
            track.play()
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) return track
        }
        track.release()
        return null
    }

    private inline fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
        }
    }
}
