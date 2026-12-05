package dev.simbridge.shell

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import kotlin.system.exitProcess

/**
 * Whether the volume of calls can be set for each device: `volume-probe` reads and changes nothing. With --yes each device's volume is
 * set to its lowest for a moment, one after the other, and put back (by the guard, whatever happens to this process); with --mute as
 * well, the call's sound is mute meanwhile, to see what the volumes read then. Works without a call.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi")
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object VolumeTool {
    private val context get() = FakeContext.instance
    private val audio by lazy { context.getSystemService(AudioManager::class.java) }

    private fun say(name: String, value: () -> Any?) = Log.i("$name: ${runCatching(value).getOrElse { rootCause(it).run { "(${javaClass.simpleName}: $message)" } }}")

    fun main(args: Array<String>): Nothing {
        val change = "--yes" in args
        Log.i("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), uid ${Process.myUid()}. ${if (change) "Volumes are changed and put back." else "Nothing is changed."}")
        for (p in listOf("MODIFY_AUDIO_SETTINGS", "MODIFY_AUDIO_SETTINGS_PRIVILEGED", "MODIFY_AUDIO_ROUTING", "MODIFY_PHONE_STATE", "QUERY_AUDIO_STATE")) {
            say("permission $p") { context.checkPermission("android.permission.$p", Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED }
        }
        say("AudioDeviceVolumeManager") {
            val type = Class.forName("android.media.AudioDeviceVolumeManager")
            type.constructors.map { c -> c.parameterTypes.joinToString(", ", "(", ")") { it.simpleName } } +
                type.methods.filter { it.name == "setDeviceVolume" || it.name == "getDeviceVolume" }.map { m -> m.name + m.parameterTypes.joinToString(", ", "(", ")") { it.simpleName } }
        }
        say("audio mode") { audio.mode }
        say("device of calls") { audio.callDevice }
        say("voice call stream") { "${audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}, lowest ${audio.getStreamMinVolume(AudioManager.STREAM_VOICE_CALL)}, mute ${audio.isStreamMute(AudioManager.STREAM_VOICE_CALL)}" }
        Setting.DEVICE_VOLUMES.forEach(::show)
        say("what the silence would hold") { DeviceVolumes.lowest() }
        if (change) trial("--mute" in args)
        System.out.flush()
        Runtime.getRuntime().halt(0)
        exitProcess(0)
    }

    private fun show(setting: Setting) = say("$setting") { DeviceVolumes.info(setting).run { "$index of $min..$max${if (muted) ", mute" else ""}" } }

    private fun trial(mute: Boolean) {
        val before = Setting.DEVICE_VOLUMES.associateWith { AudioSettings.read(it) } + (Setting.VOICE_MUTE to AudioSettings.read(Setting.VOICE_MUTE))
        val guard = GuardClient(AudioGuardMain.start(), AudioSettings::read, AudioSettings::write)
        try {
            for ((setting, lowest) in DeviceVolumes.lowest()) {
                val began = SystemClock.elapsedRealtime()
                guard.with(setting, lowest) { changed ->
                    Log.i("$setting=$lowest ${if (changed) "set" else "REFUSED"} in ${SystemClock.elapsedRealtime() - began} ms, stream mute ${audio.isStreamMute(AudioManager.STREAM_VOICE_CALL)}")
                    if (changed && mute) guard.with(Setting.VOICE_MUTE, 1) { muted ->
                        Log.i("  with VOICE_MUTE ${if (muted) "on" else "REFUSED"}: reads ${AudioSettings.read(setting)} (the same is good)")
                        SystemClock.sleep(500)
                    }
                    SystemClock.sleep(500)
                }
                Log.i("$setting reads ${AudioSettings.read(setting)} after, ${before[setting]} before")
            }
        } catch (t: Throwable) {
            Log.e("trial failed", t) // the guard puts things back
        } finally {
            val restored = guard.finish()
            val back = restored && before.all { (s, v) -> AudioSettings.read(s) == v }
            Log.i(if (back) "all as before" else "NOT AS BEFORE: ${before.keys.associateWith { AudioSettings.read(it) }}, before $before")
        }
    }
}
