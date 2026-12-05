package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Reads and writes the settings of the probe. [write] answers true only when reading it back agrees. */
@SuppressLint("DiscouragedPrivateApi", "BlockedPrivateApi", "PrivateApi")
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object AudioSettings {
    private const val VOICE = AudioManager.STREAM_VOICE_CALL
    private const val MICROPHONE_SENSOR = 1

    private val ctx get() = FakeContext.instance
    private val audio by lazy { ctx.getSystemService(AudioManager::class.java) }

    /** Null: it cannot be read, so it must not be changed either. */
    fun read(setting: Setting): Int? = runCatching {
        when (setting) {
            Setting.MIC_MUTE -> audio.isMicrophoneMute.int
            Setting.VOICE_VOLUME -> audio.getStreamVolume(VOICE)
            Setting.VOICE_MUTE -> audio.isStreamMute(VOICE).int
            Setting.MIC_PRIVACY -> micPrivacy()
            in Setting.DEVICE_VOLUMES -> DeviceVolumes.read(setting)
            // With a real headset the sound is not ours to take.
            Setting.FAKE_HEADSET -> if (VirtualHeadset.hasReal(audio)) null else VirtualHeadset.isRouted()?.int
            else -> null
        }
    }.getOrNull()

    fun write(setting: Setting, value: Int): Boolean {
        when (setting) {
            Setting.MIC_MUTE -> audio.isMicrophoneMute = value != 0
            Setting.VOICE_VOLUME -> audio.setStreamVolume(VOICE, value, 0)
            Setting.VOICE_MUTE -> audio.adjustStreamVolume(VOICE, if (value != 0) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
            Setting.MIC_PRIVACY -> setMicPrivacy(value != 0)
            in Setting.DEVICE_VOLUMES -> if (!DeviceVolumes.write(setting, value)) return false
            Setting.FAKE_HEADSET -> if (value != 0) VirtualHeadset.on() else VirtualHeadset.off()
            else -> return false
        }
        for (pause in if (setting in Setting.DEVICE_VOLUMES) VOLUME_LOOKS else LOOKS) { // some of these take effect a little later
            val now = if (setting == Setting.FAKE_HEADSET) VirtualHeadset.isRouted()?.int else read(setting)
            if (now == value) return true
            SystemClock.sleep(pause)
        }
        return false
    }

    private val LOOKS = longArrayOf(2, 3, 5, 10, 20, 30, 30, 50, 50, 50, 50, 50, 50, 50, 50, 1)

    /** The audio service has a volume at once, or refuses it. */
    private val VOLUME_LOOKS = longArrayOf(5, 10, 20, 1)

    /**
     * Off and on again. The moment between is needed: both at once are one change to the audio service, and to the phone none. 60 ms are known to be enough; what is
     * repeated every 2 s takes the shorter one, which is not (debug.simbridge.renew_ms).
     */
    fun renew(setting: Setting, sure: Boolean, between: () -> Unit) {
        runCatching {
            when (setting) {
                Setting.VOICE_MUTE -> {
                    val end = SystemClock.uptimeMillis() + if (sure) RENEW_GAP_MS else DebugProps.int("renew_ms")?.toLong() ?: RENEW_SHORT_MS
                    audio.adjustStreamVolume(VOICE, AudioManager.ADJUST_UNMUTE, 0)
                    try {
                        between()
                        SystemClock.sleep(maxOf(0, end - SystemClock.uptimeMillis()))
                    } finally {
                        audio.adjustStreamVolume(VOICE, AudioManager.ADJUST_MUTE, 0)
                    }
                }
                Setting.MIC_MUTE -> audio.isMicrophoneMute = true
                else -> Unit
            }
        }
    }

    private const val RENEW_GAP_MS = 60L
    private const val RENEW_SHORT_MS = 30L

    fun minVoiceVolume() = audio.getStreamMinVolume(VOICE)

    private fun micPrivacy(): Int {
        val manager = ctx.getSystemService("sensor_privacy")!!
        return (manager.javaClass.getMethod("isSensorPrivacyEnabled", Int::class.java).invoke(manager, MICROPHONE_SENSOR) as Boolean).int
    }

    private fun setMicPrivacy(on: Boolean) {
        val p = ProcessBuilder("/system/bin/cmd", "sensor_privacy", if (on) "enable" else "disable", "0", "microphone")
            .redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
        p.outputStream.close()
        if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
    }

    private val Boolean.int get() = if (this) 1 else 0
}

/**
 * The second process, see [RestoreGuard]. In its own session, so that Ctrl-C and a lost adb do not reach it. setsid forks where it may not take the session itself (seen on
 * Android 11); -w keeps the parent until the guard ends, otherwise its pipes would be closed at once.
 */
@android.annotation.TargetApi(29) // only in the shell server, which ShellMain does not start before Android 10
internal object AudioGuardMain {
    private const val LOCK_FILE = "/data/local/tmp/simbridge-audio.lock"
    private const val LIFETIME_MS = 260_000L

    /** With [STAY] there is no life limit, but the other process must be heard of. Awake time. */
    private const val STAY = "--stay"
    private const val SILENT_MS = 15_000L
    private val keptFile = File("/data/local/tmp/simbridge-audio.kept")
    private lateinit var lock: FileChannel // kept until the process ends

    fun run(stay: Boolean): Nothing {
        try {
            // Held until everything is back, so a new probe never takes a changed value for the original.
            lock = lockOrNull() ?: run {
                println(RestoreGuard.BUSY)
                exitProcess(5)
            }
            Workarounds.apply()
            AudioSettings.read(Setting.MIC_MUTE)
        } catch (t: Throwable) {
            exitProcess(2)
        }
        val guard = RestoreGuard(AudioSettings::write, AudioSettings::read, ::record)
        runCatching { KeptFile.decode(keptFile.readText()) }.getOrNull()?.let { (left, boot) ->
            guard.recover(left, sameBoot = boot == bootId())
            keptFile.delete()
        }
        Thread { // the other process hangs: put things back under it
            if (stay) {
                var heard: Long
                do {
                    heard = guard.heard
                    SystemClock.sleep(SILENT_MS)
                } while (guard.heard != heard)
            } else {
                SystemClock.sleep(LIFETIME_MS)
            }
            val failed = guard.restore()
            report(failed)
            Runtime.getRuntime().halt(if (failed.isEmpty()) 7 else 8)
        }.apply { isDaemon = true }.start()
        val failed = guard.serve(BufferedReader(InputStreamReader(System.`in`)), OutputStreamWriter(System.out))
        report(failed)
        Runtime.getRuntime().halt(if (failed.isEmpty()) 0 else 8)
        throw IllegalStateException()
    }

    fun start(stay: Boolean = false): java.lang.Process =
        ProcessBuilder(
            listOf("/system/bin/setsid", "-w", "/system/bin/app_process", "/", "--nice-name=simbridge-guard", "dev.simbridge.shell.ShellMain", "audio-guard") +
                if (stay) listOf(STAY) else emptyList(),
        ).redirectError(File("/dev/null")).apply { environment()["CLASSPATH"] = ShellApk.path }.start()

    fun stays(args: Array<String>) = STAY in args

    /** Something was left changed. A guard that starts puts it back first. */
    fun leftBehind() = keptFile.exists()

    /** Throws when it cannot be written: then nothing may be changed. */
    private fun record(kept: Map<Setting, RestoreGuard.Kept>) {
        if (kept.isEmpty()) {
            keptFile.delete()
            return
        }
        val temp = File(keptFile.path + ".tmp")
        FileOutputStream(temp).use { // 0600: umask
            it.write(KeptFile.encode(kept, bootId()).toByteArray())
            it.fd.sync()
        }
        if (!temp.renameTo(keptFile)) throw IOException("cannot replace file")
    }

    /** The same until the phone restarts; "unknown" if this phone does not tell, which counts as the same. */
    fun bootId(): String =
        runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() && ' ' !in it } ?: "unknown"

    private fun report(failed: List<Setting>) {
        if (failed.isEmpty()) android.util.Log.i("SimBridge.probe", "audio settings are back")
        else android.util.Log.e("SimBridge.probe", "could not put back: $failed")
    }

    private fun lockOrNull(): FileChannel? {
        val fd = Os.open(LOCK_FILE, OsConstants.O_RDWR or OsConstants.O_CREAT or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0x180)
        val st = Os.fstat(fd)
        check(OsConstants.S_ISREG(st.st_mode) && st.st_uid == Process.myUid())
        return FileOutputStream(fd).channel.takeIf { it.tryLock() != null }
    }
}
