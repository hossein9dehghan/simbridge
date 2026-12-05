package dev.simbridge.shell

import android.media.AudioManager
import android.os.SystemClock
import kotlin.system.exitProcess

/**
 * Keeps some settings changed for a while inside a call that the iPhone is in, so that people can tell what each does
 * to the sound: `audio-hold --set=MIC_MUTE,VOICE_MUTE --seconds=15`. Put back like the probe's ([RestoreGuard]).
 */
internal object SilenceTrial {
    private val audio by lazy { FakeContext.instance.getSystemService(AudioManager::class.java) }

    private fun inCall() = audio.mode == AudioManager.MODE_IN_CALL

    fun main(args: Array<String>): Nothing {
        fun option(name: String) = args.firstOrNull { it.startsWith("--$name=") }?.substringAfter('=')
        val settings = option("set").orEmpty().split(',').filter { it.isNotEmpty() }.map { name ->
            Setting.entries.firstOrNull { it.name == name } ?: run {
                Log.i("unknown setting $name: ${Setting.entries}")
                exitProcess(1)
            }
        }
        val seconds = (option("seconds")?.toIntOrNull() ?: 15).coerceIn(3, 60)
        val code = try {
            if (!inCall()) 3.also { Log.i("NOT STARTED: no SIM call is active (audio mode ${audio.mode})") }
            else run(settings, seconds)
        } catch (t: Throwable) {
            Log.e("trial failed", t) // the guard puts the settings back when this process ends
            9
        }
        System.out.flush()
        Runtime.getRuntime().halt(code)
        throw IllegalStateException()
    }

    private fun run(settings: List<Setting>, seconds: Int): Int {
        val before = settings.associateWith { AudioSettings.read(it) }
        val guard = GuardClient(AudioGuardMain.start(), AudioSettings::read, AudioSettings::write)
        try {
            hold(guard, settings, seconds)
        } finally {
            val restored = guard.finish()
            val back = restored && settings.all { AudioSettings.read(it) == before[it] }
            Log.i(if (back) "settings back as before" else "SETTINGS NOT AS BEFORE")
        }
        return 0
    }

    private fun hold(guard: GuardClient, settings: List<Setting>, seconds: Int) {
        val setting = settings.firstOrNull() ?: return pause(seconds)
        val value = when (setting) {
            Setting.VOICE_VOLUME -> AudioSettings.minVoiceVolume()
            in Setting.DEVICE_VOLUMES -> DeviceVolumes.lowest()[setting] ?: 1
            else -> 1
        }
        guard.with(setting, value) { changed ->
            Log.i("$setting=$value ${if (changed) "on" else "REFUSED"}")
            hold(guard, settings.drop(1), seconds)
        }
    }

    private fun pause(seconds: Int) {
        Log.i("holding for $seconds s")
        val end = SystemClock.elapsedRealtime() + seconds * 1_000L
        while (inCall() && SystemClock.elapsedRealtime() < end) SystemClock.sleep(100)
        Log.i(if (inCall()) "done" else "the call ended")
    }
}
