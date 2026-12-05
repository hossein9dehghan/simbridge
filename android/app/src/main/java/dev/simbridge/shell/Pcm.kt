package dev.simbridge.shell

import android.media.AudioFormat

/** 16 kHz mono PCM16, as call audio is moved. */
internal object Pcm {
    const val SAMPLE_RATE = 16_000

    val format: AudioFormat = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()

    /** Finer than 16 bit, for quiet sound. */
    val floatFormat: AudioFormat = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
        .build()

    val outFormat: AudioFormat = AudioFormat.Builder()
        .setSampleRate(SAMPLE_RATE)
        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .build()
}
