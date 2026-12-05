package dev.simbridge.shell

import android.media.AudioManager
import android.os.Build
import dev.simbridge.server.SilenceControl
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.SilenceWish
import dev.simbridge.server.SoundLog
import java.io.IOException

/** [Silencer] on the real phone. */
internal object ShellSilence : SilencePhone {
    private val audio by lazy { FakeContext.instance.getSystemService(AudioManager::class.java) }

    private val tried get() = DebugProps.text("silence")?.let(SilenceMethods::parse)
    private val finder = SilenceFinder(PhoneProfile(Build.MODEL, Build.FINGERPRINT.replace(' ', '_'), Build.MANUFACTURER, ShellFinderPhone::hasSco), ShellFinderPhone, NotesFile)

    /** What is tried by hand is nobody's to judge. */
    private val judge = object : SilenceJudge by finder {
        private var told = ""
        private var toldMs = 0L

        override fun look(seen: SilenceJudge.Seen) = finder.look(seen).takeIf { tried == null }.also {
            if (!seen.inCall) return@also
            val now = "finder in_call=${seen.inCall} sound=${seen.sound} held=${seen.held.joinToString(",")} gave_in=${seen.gaveIn} ${finder.stage}"
            val ms = System.nanoTime() / 1_000_000
            val key = now.substringBefore(" live=")
            if (key != told || ms - toldMs >= 5_000) {
                told = key
                toldMs = ms
                SoundLog.out(now)
            }
        }
    }

    val silencer = Silencer({ tried ?: finder.methods() }, this, ::guard, note = SoundLog::out, judge = judge)

    /** It is being found out what this phone does, or looked after. */
    val busy get() = finder.busy

    val control = object : SilenceControl {
        override fun report() = finder.report()

        override fun wish(wish: SilenceWish, step: SilenceReport.TestStep?, silent: Boolean) {
            when (wish) {
                SilenceWish.START_TEST -> if (!finder.startTest()) throw IOException("no call with sound")
                SilenceWish.STOP_TEST -> finder.stopTest()
                SilenceWish.FORGET -> finder.forget()
                SilenceWish.LISTENED -> finder.listened(step ?: throw IOException("no step"), silent)
            }
            silencer.look()
        }
    }

    override fun inCall() = audio.mode == AudioManager.MODE_IN_CALL && !EmergencyCall.now()
    override fun read(setting: Setting) = AudioSettings.read(setting)
    override fun write(setting: Setting, value: Int) = runCatching { AudioSettings.write(setting, value) }.getOrElse {
        // Which part of Android refused it; names only.
        var cause: Throwable = it
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        SoundLog.out("silence refused ${setting.name}=$value why=${cause.javaClass.simpleName}:${cause.message?.take(120)}")
        false
    }
    override fun minVoiceVolume() = AudioSettings.minVoiceVolume()
    override fun lowestVolumes() = runCatching { DeviceVolumes.lowest() }.getOrDefault(emptyMap())
    override fun warm() {
        Setting.entries.forEach { if (it != Setting.MIC_PRIVACY) AudioSettings.read(it) }
        lowestVolumes()
        route()
    }

    override fun renew(setting: Setting, sure: Boolean, between: () -> Unit) = AudioSettings.renew(setting, sure, between)
    override fun mode() = audio.mode
    override fun inUse() = DeviceVolumes.inUse()

    /** Not while another app speaks, which has the microphone then. */
    override fun mayTake() = audio.mode != AudioManager.MODE_IN_COMMUNICATION && !EmergencyCall.now()

    @Suppress("DEPRECATION")
    override fun route() = (runCatching { audio.callDevice }.getOrNull() ?: 0) * 2 + (if (audio.isSpeakerphoneOn) 1 else 0)

    private fun guard(): SilenceGuard = GuardClient(AudioGuardMain.start(stay = true), AudioSettings::read, AudioSettings::write)

    /** Both processes died, or the phone restarted: a guard that starts puts back what they left. */
    fun recover() {
        silencer.look()
        if (!AudioGuardMain.leftBehind()) return
        Thread({
            for (attempt in 1..5) {
                try {
                    guard().finish()
                    return@Thread
                } catch (_: IOException) {
                    Thread.sleep(2_000) // the old guard may be busy with just that
                }
            }
        }, "audio-recover").apply { isDaemon = true }.start()
    }
}
