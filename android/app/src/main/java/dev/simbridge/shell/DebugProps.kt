package dev.simbridge.shell

import android.annotation.SuppressLint
import dev.simbridge.BuildConfig

/**
 * Knobs for a measuring evening, `adb shell setprop debug.simbridge.<name> <value>`: only the shell can set them, they are
 * gone after a restart of the phone, and release builds do not look at them.
 *
 * track_ms: the size of the injection track's buffer, taken when audio starts.
 * silence: [SilenceMethods.parse], for example `MIC_MUTE/VOICE_MUTE`, taken when a call's audio starts.
 * uplink_db, downlink_db: louder or quieter, -12 to 18 dB, taken once a second (see [dev.simbridge.server.PumpKnobs]); read by the app.
 * source: downlink, extraction or call, or several with commas: what is captured, in this order of tries, instead of the app's choice; taken within a second, also in a call.
 * float: 0 = capture in 16 bit.
 * renew_ms: how long the mute is off when it is made again every 2 s.
 * level: 0 = the other party's voice as it is captured ([dev.simbridge.link.audio.Leveler]); read by the app, taken once a second.
 * pump_target: 1 or 2 frames that wait in the server, the same way.
 */
internal object DebugProps {
    fun int(name: String): Int? = text(name)?.toIntOrNull()?.takeIf { it > 0 }

    /** Also 0 and less. */
    fun number(name: String): Int? = text(name)?.toIntOrNull()

    @SuppressLint("PrivateApi")
    fun text(name: String): String? {
        if (!BuildConfig.DEBUG) return null
        return runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.simbridge.$name") as String
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }
}
