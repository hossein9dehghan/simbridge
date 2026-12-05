package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Plays a recognisable signal through several routing strategies during an active call and
 * asks the operator whether the *remote* party heard it. Variant N starts with N beeps.
 *
 * Optionally records VOICE_UPLINK while playing, which gives an objective answer on
 * devices where that source works.
 */
internal class InjectProbe(private val interactive: Boolean) {

    private val ctx = FakeContext.instance
    private val audioManager = ctx.getSystemService(AudioManager::class.java)

    private class Variant(
        val name: String,
        val note: String,
        val prompt: String? = null,
        val create: () -> AudioTrack,
    )

    private fun track(attrs: AudioAttributes) = AudioTrack.Builder()
        .setAudioAttributes(attrs)
        .setAudioFormat(Pcm.outFormat)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(Pcm.SAMPLE_RATE) // 0.5 s
        .build()

    private fun attrs(usage: Int) = AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** AudioAttributes.Builder#setSystemUsage is @SystemApi; reach it by reflection. */
    private fun systemUsageAttrs(systemUsage: Int): AudioAttributes {
        val b = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        AudioAttributes.Builder::class.java
            .getMethod("setSystemUsage", Int::class.javaPrimitiveType)
            .invoke(b, systemUsage)
        return b.build()
    }

    private val telephonyOut: AudioDeviceInfo? by lazy {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }

    private val variants = listOf(
        Variant("voice_comm_default", "USAGE_VOICE_COMMUNICATION, default routing") {
            track(attrs(AudioAttributes.USAGE_VOICE_COMMUNICATION))
        },
        Variant("voice_comm_telephony_device", "USAGE_VOICE_COMMUNICATION, preferred device TYPE_TELEPHONY") {
            val dev = checkNotNull(telephonyOut) { "no TYPE_TELEPHONY output device exposed" }
            track(attrs(AudioAttributes.USAGE_VOICE_COMMUNICATION)).also {
                check(it.setPreferredDevice(dev)) { "setPreferredDevice refused" }
            }
        },
        Variant("call_assistant_usage", "system usage USAGE_CALL_ASSISTANT (17), meant for in-call injection") {
            track(systemUsageAttrs(USAGE_CALL_ASSISTANT))
        },
        Variant("uplink_injection_api33", "AudioManager.getCallUplinkInjectionAudioTrack") {
            check(Build.VERSION.SDK_INT >= 33) { "needs Android 13" }
            AudioManager::class.java
                .getMethod("getCallUplinkInjectionAudioTrack", AudioFormat::class.java)
                .invoke(audioManager, Pcm.outFormat) as AudioTrack
        },
        Variant(
            "acoustic_speaker",
            "fallback: loudspeaker playback picked up by the mic",
            prompt = "Turn SPEAKERPHONE ON on the Android phone, then press Enter",
        ) {
            track(attrs(AudioAttributes.USAGE_MEDIA))
        },
    )

    fun outputDevices(): List<String> =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { "${it.type}:${it.productName}" }

    fun run(): List<JSONObject> = variants.mapIndexed { i, v ->
        val beeps = i + 1
        Log.i("")
        Log.i("inject #$beeps ${v.name} — ${v.note}")
        v.prompt?.let { ask(it) }
        val result = JSONObject().put("name", v.name).put("note", v.note).put("beeps", beeps)
        try {
            val uplinkDbfs = play(v, ProbeSound.signal(beeps))
            result.put("played", true)
            if (uplinkDbfs != null) result.put("uplink_rms_dbfs_while_playing", uplinkDbfs)
            result.put("heard", if (interactive) ask("Did the OTHER side hear $beeps beep(s) + tone? [y/n/p=partial]") else "unknown")
        } catch (t: Throwable) {
            val root = rootCause(t)
            result.put("played", false).put("error", "${root.javaClass.simpleName}: ${root.message}")
            Log.i("  → FAILED: ${result.getString("error")}")
        }
        result
    }

    /** Why a blind run would prove nothing right now, or null if it can start. */
    fun blindBlocker(): String? = when {
        audioManager.mode != AudioManager.MODE_IN_CALL -> "no SIM call is active (audio mode ${audioManager.mode})"
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn ||
            audioManager.callDevice == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "the speakerphone is on"
        else -> null
    }

    /**
     * Every in-call strategy once plus one silent control, in random order with random, distinct
     * beep counts. Nothing that gives the answer away is printed; it is only in the returned key.
     */
    fun runBlind(announce: (Int, Int) -> Unit): List<JSONObject> {
        val counts = (2..7).shuffled(SecureRandom())
        val trials = (variants.filter { it.prompt == null } + null).shuffled(SecureRandom())
        return trials.mapIndexed { i, v ->
            announce(i + 1, trials.size)
            val beeps = if (v == null) 0 else counts[i]
            val key = JSONObject().put("trial", i + 1).put("name", v?.name ?: "silent_control").put("beeps", beeps)
            val start = SystemClock.elapsedRealtime()
            try {
                if (v != null) key.put("route", playOnly(v, ProbeSound.countable(beeps)))
            } catch (t: Throwable) {
                key.put("error", "${rootCause(t).javaClass.simpleName}: ${rootCause(t).message}")
            }
            key.put("blocker_after", blindBlocker() ?: "none")
            // Every trial takes the same time, so its length says nothing.
            SystemClock.sleep((BLIND_TRIAL_MS - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(0))
            key
        }
    }

    private fun playOnly(v: Variant, pcm: ShortArray): Int {
        val track = v.create()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack not initialized" }
            track.play()
            var off = 0
            while (off < pcm.size) {
                val w = track.write(pcm, off, pcm.size - off)
                if (w <= 0) error("write() returned $w")
                off += w
            }
            val route = track.routedDevice?.type ?: -1
            track.stop()
            SystemClock.sleep(800) // let the last buffer drain
            return route
        } finally {
            track.release()
        }
    }

    /** Plays the signal; returns VOICE_UPLINK level measured meanwhile, if that source is readable. */
    private fun play(v: Variant, pcm: ShortArray): Double? {
        val track = v.create()
        val monitor = UplinkMonitor()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack not initialized" }
            monitor.start()
            track.play()
            Log.i("  playing… (${track.routedDevice?.let { "routed to type ${it.type}" } ?: "route unknown"})")
            var off = 0
            while (off < pcm.size) {
                val w = track.write(pcm, off, pcm.size - off)
                if (w < 0) error("write() returned $w")
                off += w
            }
            val deadline = SystemClock.elapsedRealtime() + 2_000
            while (track.playbackHeadPosition < pcm.size && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(50)
            }
            track.stop()
        } finally {
            track.release()
            monitor.stop()
        }
        return monitor.rmsDbfs
    }

    private fun ask(question: String): String {
        print("  ? $question ")
        System.out.flush()
        return readlnOrNull()?.trim()?.lowercase().orEmpty().ifEmpty { "unknown" }
    }

    companion object {
        private const val USAGE_CALL_ASSISTANT = 17
        private const val BLIND_TRIAL_MS = 9_000L
    }
}

/** Best-effort VOICE_UPLINK recording on a background thread. */
private class UplinkMonitor {
    @Volatile private var running = false
    private var thread: Thread? = null
    var rmsDbfs: Double? = null
        private set

    @SuppressLint("MissingPermission") // runs as the shell UID, which holds RECORD_AUDIO; the app does not ask for it
    fun start() {
        val rec = try {
            android.media.AudioRecord.Builder()
                .ofShell()
                .setAudioSource(android.media.MediaRecorder.AudioSource.VOICE_UPLINK)
                .setAudioFormat(Pcm.format)
                .setBufferSizeInBytes(Pcm.SAMPLE_RATE)
                .build()
                .takeIf { it.state == android.media.AudioRecord.STATE_INITIALIZED }
        } catch (_: Throwable) {
            null
        } ?: return

        running = true
        thread = Thread {
            val buf = ShortArray(Pcm.SAMPLE_RATE * 10)
            var n = 0
            try {
                rec.startRecording()
                while (running && n < buf.size) {
                    val r = rec.read(buf, n, minOf(1600, buf.size - n))
                    if (r <= 0) break
                    n += r
                }
                rec.stop()
                // Skip the beeps; measure the steady tone part only.
                val skip = minOf(n, Pcm.SAMPLE_RATE * 2)
                val tail = buf.copyOfRange(skip, n)
                val s = ProbeSound.stats(tail, tail.size)
                rmsDbfs = if (s.rmsDbfs.isInfinite()) -999.0 else s.rmsDbfs
            } catch (_: Throwable) {
            } finally {
                rec.release()
            }
        }.apply { start() }
    }

    fun stop() {
        running = false
        thread?.join(2_000)
    }
}
