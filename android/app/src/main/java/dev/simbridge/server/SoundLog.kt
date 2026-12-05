package dev.simbridge.server

import android.util.Log
import dev.simbridge.BuildConfig
import dev.simbridge.link.audio.CallNumbers
import dev.simbridge.link.audio.SoundMeter

/** Numbers of [SoundMeter], nothing else: those of the last calls are kept in memory for a problem report; debug builds also write them to logcat, tag "SimBridge.sound". */
internal object SoundLog {
    val numbers = CallNumbers()

    fun out(line: String) {
        numbers.add(line)
        if (BuildConfig.DEBUG) Log.i("SimBridge.sound", line)
    }

    fun meter(label: String) = SoundMeter(label, out = ::out)
}
