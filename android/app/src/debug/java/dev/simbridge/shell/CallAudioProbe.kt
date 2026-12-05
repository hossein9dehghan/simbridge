package dev.simbridge.shell

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Measures, inside one real call, what the live audio design depends on (protocol/audio.md, "Must be
 * proven"): capture and injection at the same time, what VOICE_DOWNLINK contains, and whether this
 * phone's own microphone and earpiece can be silenced.
 *
 * Runs only in a SIM call with the speaker off, and stops as soon as that changes. Every changed
 * setting is put back, also when this process is killed ([RestoreGuard]). Only numbers are stored.
 */
internal class CallAudioProbe private constructor(private val parts: Set<Part>, private val extra: Boolean, private val ask: Boolean, private val duplexS: Int) {
    enum class Part { MIX, MIC, DUPLEX, EAR }

    private class Abort(message: String) : Exception(message)

    private val audio = FakeContext.instance.getSystemService(AudioManager::class.java)
    private val json = JSONObject()
    private val lines = ArrayList<String>()
    private val todo = ArrayList<() -> Unit>() // the slow part of the numbers, done after the call parts
    private val began = SystemClock.elapsedRealtime()
    private val limitMs = (if (extra) 175_000L else 116_000L) + (duplexS - DUPLEX_S) * 1_000L
    private lateinit var guard: GuardClient

    // --- Rules ---

    private fun blocker(): String? = when {
        Build.VERSION.SDK_INT < 33 -> "this needs Android 13"
        audio.mode != AudioManager.MODE_IN_CALL -> "no SIM call is active (audio mode ${audio.mode})"
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn || audio.callDevice == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER in callRoute() -> "the speakerphone is on"
        else -> null
    }

    /** Where the call is heard. Hidden API; empty when it does not answer. */
    private fun callRoute(): List<Int> = runCatching {
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).build()
        val devices = AudioManager::class.java.getMethod("getDevicesForAttributes", AudioAttributes::class.java).invoke(audio, attributes) as List<*>
        devices.map { it!!.javaClass.getMethod("getType").invoke(it) as Int }
    }.getOrDefault(emptyList())

    private fun check() {
        blocker()?.let { throw Abort(it) }
        if (SystemClock.elapsedRealtime() - began > limitMs) throw Abort("out of time")
    }

    private fun hold(ms: Long) {
        val end = SystemClock.elapsedRealtime() + ms
        while (true) {
            check()
            val left = end - SystemClock.elapsedRealtime()
            if (left <= 0) return
            SystemClock.sleep(minOf(left, 100))
        }
    }

    private fun cue(text: String, seconds: Int = 3) {
        Log.i("\n>> $text")
        for (s in seconds downTo 1) {
            print("$s ")
            System.out.flush()
            hold(1_000)
        }
        Log.i("now")
    }

    /** Waits a limited time; an empty answer is fine. */
    private fun answer(question: String, seconds: Int): String {
        if (!ask) return ""
        while (System.`in`.available() > 0) System.`in`.read() // typed too early
        print("  ? $question ")
        System.out.flush()
        val text = StringBuilder()
        val end = SystemClock.elapsedRealtime() + seconds * 1_000
        while (SystemClock.elapsedRealtime() < end) {
            while (System.`in`.available() > 0) {
                val c = System.`in`.read()
                if (c < 0 || c == '\n'.code || c == '\r'.code) return text.toString()
                text.append(c.toChar())
            }
            hold(50)
        }
        Log.i("(no answer)")
        return text.toString()
    }

    private fun say(line: String) {
        lines += line
    }

    // --- Pieces ---

    private fun <T> capturing(vararg sources: Source, seconds: Double, body: (List<Capture>) -> T): T {
        val captures = sources.map { Capture(it, seconds + 2) }
        try {
            captures.forEach { it.start() }
            return body(captures)
        } finally {
            captures.forEach { it.stop() }
        }
    }

    private fun capture(ms: Long, vararg sources: Source): List<Capture> =
        capturing(*sources, seconds = ms / 1000.0) { hold(ms); it }

    private fun <T> injecting(signal: ShortArray, body: (Injection) -> T): T {
        val injection = Injection(signal)
        try {
            injection.start()
            injection.error()?.let { Log.i("  injection did not start: $it") }
            return body(injection)
        } finally {
            injection.stop()
        }
    }

    private fun matchInjected(injection: Injection, signal: ShortArray, c: Capture): Match? =
        if (c.count == 0 || injection.startNs == 0L) null else Match.of(signal, c.offsetIn(injection.startNs), c.samples, c.count)

    /** How much of [of] is in [inside], both captured at the same time; up to 0.2 s either way around. */
    private fun matchCaptured(of: Capture, inside: Capture): Match? {
        if (of.count == 0 || inside.count == 0) return null
        return Match.of(of.samples.copyOf(of.count), inside.offsetIn(of.startNs), inside.samples, inside.count, lead = SHIFT)
    }

    // --- (b) what the captures contain ---

    private fun mix() {
        val out = JSONObject()
        json.put("mix", out)
        cue("iPhone MUTED. TALK into the ANDROID phone without a break (9 s)", 4)
        val alone = capture(3_000, Source.DOWNLINK).single()
        val both = capture(3_500, Source.DOWNLINK, Source.UPLINK)
        val call = capture(2_500, Source.CALL).single()
        todo += {
            val (down, up) = both
            val levels = listOfNotNull(alone.levels(), down.levels()).maxByOrNull { it.loud }
            val match = matchCaptured(up, down)
            out.put("talk_android", JSONObject().put("downlink_alone", numbers(alone)).put("downlink", numbers(down)).put("uplink", numbers(up))
                .put("voice_call", numbers(call)).put("uplink_in_downlink", numbers(match)))
            say("b own microphone in downlink : ${CallVerdict.localMic(levels, up.levels().takeIf { CallVerdict.speaks(it) } ?: call.levels(), match)}")
            wipe(alone, down, up, call)
        }

        cue("SILENCE on both sides, a hiss is sent into the call (9 s)")
        val signal = CallSignal.noise(CallSignal.RATE * 12, SEED)
        val (injection, captures) = injecting(signal) { i ->
            hold(300)
            i to listOf(Source.DOWNLINK, Source.UPLINK, Source.CALL).map { capture(2_900, it).single() }
        }
        todo += {
            val part = JSONObject().put("injection", numbers(injection))
            for (c in captures) {
                val match = matchInjected(injection, signal, c)
                part.put(c.source.name.lowercase(), numbers(c).put("injected", numbers(match)))
                say("b injected sound in %-12s: %s".format(c.source.name.lowercase(), injection.error()?.let { "UNCLEAR - $it" } ?: CallVerdict.injectedIn(c.levels(), match)))
            }
            out.put("inject_quiet", part)
            wipe(*captures.toTypedArray())
        }
    }

    // --- (c) the phone's own microphone ---

    private fun mic() {
        val out = JSONArray()
        json.put("mic", out)
        // In random order and not announced: the listener must not know when it should be silent.
        val methods = (listOf(null, Setting.MIC_MUTE) + if (extra) listOf(Setting.MIC_PRIVACY, Setting.FAKE_HEADSET) else emptyList()).shuffled(SecureRandom())
        val trials = ArrayList<MicTrial>()
        for ((i, setting) in methods.withIndex()) {
            val beeps = 2 + SecureRandom().nextInt(4)
            val lead = ShortArray(TALK_MS / 1000 * CallSignal.RATE)
            val signal = lead + ProbeSound.countable(beeps)
            cue("Part ${i + 1} of ${methods.size}. iPhone still MUTED, its earphone in your ear. TALK into the ANDROID (3 s), then be quiet and COUNT BEEPS in the iPhone")
            // What the body of a trial returns: whether the setting took, and the uplink capture.
            fun trial(applied: Boolean): MicTrial {
                val up = injecting(signal) {
                    val c = capture((TALK_MS - 300).toLong(), Source.UPLINK).single()
                    Log.i("quiet, count")
                    hold(signal.size * 1000L / CallSignal.RATE - TALK_MS + 900)
                    c
                }
                val (heard, voice) = CallVerdict.parseMic(answer("beeps heard, and was your voice heard in the iPhone (like: 3 n)", 8))
                return MicTrial(setting?.name?.lowercase() ?: "nothing", applied, beeps, heard, voice, up.levels()).also { up.wipe() }
            }
            val t = if (setting == null) trial(true) else guard.with(setting, 1) { if (it) trial(true) else MicTrial(setting.name.lowercase(), false, beeps, null, null, null) }
            trials += t
            out.put(JSONObject().put("method", t.method).put("applied", t.applied).put("beeps", t.beeps)
                .put("heard_beeps", t.heardBeeps ?: JSONObject.NULL).put("heard_voice", t.heardVoice ?: JSONObject.NULL)
                .put("uplink", t.uplink?.let { numbers(it) } ?: JSONObject.NULL))
        }
        val base = trials.first { it.method == "nothing" }
        say("c with nothing silenced      : voice heard ${base.heardVoice ?: "?"}, beeps ${base.beeps} played / ${base.heardBeeps ?: "?"} heard, uplink ${level(base.uplink)}")
        for (t in trials) if (t !== base) say("c microphone off by %-10s: %s (uplink %s)".format(t.method, CallVerdict.mic(base, t), level(t.uplink)))
    }

    // --- (a) both directions at once ---

    private fun duplex() {
        val out = JSONObject()
        json.put("duplex", out)
        cue("iPhone UNMUTED. TALK into the IPHONE without a break (${duplexS + 7} s)", 4)
        val both = capture(3_000, Source.DOWNLINK, Source.UPLINK)
        val before = capture(3_000, Source.DOWNLINK).single()
        val signal = CallSignal.noise(CallSignal.RATE * (duplexS + 2), SEED + 1, dbfs = -32.0)
        val (injection, during) = capturing(Source.DOWNLINK, seconds = duplexS.toDouble()) { c ->
            injecting(signal) { i -> hold(duplexS * 1_000L); i to c.single() }
        }
        todo += {
            val (down, up) = both
            val levels = during.levels()
            val match = matchInjected(injection, signal, during)
            out.put("remote_talks", JSONObject().put("downlink", numbers(down)).put("uplink", numbers(up)).put("downlink_in_uplink", numbers(matchCaptured(down, up))))
            out.put("downlink_before", numbers(before)).put("downlink_during", numbers(during).put("injected", numbers(match))).put("injection", numbers(injection))
            say("a both directions at once    : ${if (levels == null) "NO - downlink capture gave nothing: ${during.flow().error}" else CallVerdict.duplex(during.flow(), injection.flow(), levels)}")
            say("a downlink level             : ${level(before.levels())} before, ${level(levels)} while injecting")
            say("a timing                     : capture %.0f Hz, longest gap %.0f ms, first after %.0f ms; injection %.0f Hz, buffer %.0f ms, queued up to %.0f ms, first after %.0f ms"
                .format(during.flow().rate, during.flow().maxGapMs, during.flow().firstMs, injection.flow().rate, injection.bufferMs, injection.maxQueuedMs, injection.flow().firstMs))
            say("b injected in downlink, loud : ${injection.error()?.let { "UNCLEAR - $it" } ?: CallVerdict.injectedIn(levels, match)}")
            say("b remote voice in uplink     : ${level(up.levels())} uplink while the iPhone talks, match ${matchCaptured(down, up)?.let { "%.2f (chance %.2f)".format(it.value, it.control) } ?: "?"}")
            wipe(down, up, before, during)
        }
    }

    // --- (d) the phone's earpiece ---

    private fun ear() {
        val methods = listOf(null to "normal", Setting.VOICE_VOLUME to "lowest volume", Setting.VOICE_MUTE to "volume mute") +
            if (extra) listOf(Setting.FAKE_HEADSET to "fake headset") else emptyList()
        cue("iPhone UNMUTED. Keep TALKING into the IPHONE (${methods.size * 3 + 1} s), the ANDROID at your ear")
        val captured = methods.mapIndexed { i, (setting, name) ->
            fun part(applied: Boolean): Pair<Boolean, Levels?> {
                Log.i("part ${'A' + i}")
                return applied to capture(2_900, Source.DOWNLINK).single().let { c -> c.levels().also { c.wipe() } }
            }
            val value = if (setting == Setting.VOICE_VOLUME) AudioSettings.minVoiceVolume() else 1
            name to if (setting == null) part(true) else guard.with(setting, value) { part(it) }
        }
        val silent = CallVerdict.parseEar(answer("in which parts was the ANDROID earpiece silent (like: bc, 0 = none)", 8), methods.size)
        val trials = captured.mapIndexed { i, (name, r) -> EarTrial(name, r.first, r.second, silent[i]) }
        json.put("ear", JSONArray(trials.map {
            JSONObject().put("method", it.method).put("applied", it.applied).put("heard_silent", it.heardSilent ?: JSONObject.NULL)
                .put("downlink", it.downlink?.let { l -> numbers(l) } ?: JSONObject.NULL)
        }))
        say("d with nothing silenced      : downlink ${level(trials[0].downlink)}, earpiece silent ${trials[0].heardSilent ?: "?"}")
        for (t in trials.drop(1)) say("d earpiece off by %-11s: %s".format(t.method, CallVerdict.ear(trials[0], t)))
    }

    // --- Numbers ---

    private fun level(l: Levels?) = if (l == null) "nothing" else if (l.empty) "all zeros" else "%.0f dBFS".format(l.loud)

    private fun numbers(l: Levels): JSONObject = JSONObject().put("samples", l.samples).put("rms_db", l.rms.r()).put("quiet_db", l.quiet.r())
        .put("loud_db", l.loud.r()).put("peak", l.peak).put("clipped", l.clipped).put("zero_share", l.zeroShare.r()).put("holes", l.holes)

    private fun numbers(f: Flow): JSONObject = JSONObject().put("seconds", f.seconds.r()).put("rate_hz", f.rate.r()).put("max_gap_ms", f.maxGapMs.r())
        .put("glitches", f.glitches).put("first_ms", f.firstMs.r()).put("error", f.error ?: JSONObject.NULL)

    private fun numbers(c: Capture): JSONObject = numbers(c.flow()).put("levels", c.levels()?.let { numbers(it) } ?: JSONObject.NULL)
        .put("silenced", c.silenced ?: JSONObject.NULL).put("device", c.device ?: JSONObject.NULL).put("behind_hardware", c.lostFrames() ?: JSONObject.NULL)

    private fun numbers(i: Injection): JSONObject = numbers(i.flow()).put("route", i.route ?: JSONObject.NULL).put("buffer_ms", i.bufferMs.r()).put("max_queued_ms", i.maxQueuedMs.r())

    private fun numbers(m: Match?): Any = m?.let {
        JSONObject().put("value", it.value.r()).put("chance", it.control.r()).put("lag_ms", it.lagMs.r()).put("gain_db", it.gainDb.r()).put("blocks", it.blocks)
    } ?: JSONObject.NULL

    private fun Double.r() = if (isFinite()) Math.round(this * 1000) / 1000.0 else -999.0

    private fun wipe(vararg captures: Capture) = captures.forEach { it.wipe() }

    // --- Run ---

    private fun snapshot() = JSONObject().put("mode", audio.mode).put("route", JSONArray(callRoute()))
        .put("communication_device", audio.callDevice ?: JSONObject.NULL)
        .also { o -> Setting.entries.forEach { o.put(it.name.lowercase(), AudioSettings.read(it) ?: JSONObject.NULL) } }

    private fun run(base: File, device: JSONObject): Int {
        blocker()?.let {
            Log.i("NOT STARTED: $it")
            return 3
        }
        guard = try {
            GuardClient(AudioGuardMain.start(), AudioSettings::read, AudioSettings::write)
        } catch (e: Exception) {
            Log.i("NOT STARTED: ${describe(e)}")
            return 4
        }
        val before = snapshot()
        json.put("device", device).put("parts", JSONArray(parts.map { it.name.lowercase() })).put("before", before)
        Log.i("route of the call: ${before.getJSONArray("route")} (1 = earpiece). Ctrl-C stops at any time.")
        var ended: String? = null
        try {
            for (part in Part.entries) {
                if (part !in parts) continue
                try {
                    when (part) {
                        Part.MIX -> mix()
                        Part.MIC -> mic()
                        Part.DUPLEX -> duplex()
                        Part.EAR -> ear()
                    }
                } catch (e: Abort) {
                    throw e
                } catch (e: Exception) {
                    say("$part failed: ${describe(e)}")
                }
            }
        } catch (e: Abort) {
            ended = e.message
        } finally {
            val restored = guard.finish()
            val after = runCatching { snapshot() }.getOrNull()
            json.put("after", after ?: JSONObject.NULL).put("ended_early", ended ?: JSONObject.NULL).put("restored", restored)
            Log.i("\nall parts done, computing (the call is not needed any more)")
            todo.forEach { step -> runCatching { step() }.onFailure { say("computing failed: ${describe(it)}") } }
            Log.i("\n=== RESULT ===")
            lines.sorted().forEach { Log.i(it) }
            ended?.let { Log.i("STOPPED EARLY: $it. Parts after that are missing.") }
            val changed = Setting.entries.map { it.name.lowercase() }.filter { after == null || before.opt(it)?.toString() != after.opt(it)?.toString() }
            Log.i(if (restored && changed.isEmpty()) "settings                     : all back as before" else "SETTINGS NOT AS BEFORE       : ${changed.ifEmpty { listOf("unknown") }}")
        }
        val dir = File(base, SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())).apply { mkdirs() }
        File(dir, "report.json").writeText(json.toString(1))
        Log.i("took ${(SystemClock.elapsedRealtime() - began) / 1000} s. Numbers: $dir/report.json")
        return if (ended == null) 0 else 6
    }

    companion object {
        const val DUPLEX_S = 12
        private const val SEED = 20261123L
        private const val TALK_MS = 3_000
        private const val SHIFT = CallSignal.RATE / 5

        @SuppressLint("DefaultLocale")
        fun main(mode: String, args: Array<String>, base: File, device: JSONObject): Nothing {
            val parts = if (mode == "audio-all") Part.entries.toSet() else Part.entries.filter { "audio-${it.name.lowercase()}" == mode }.toSet()
            if (parts.isEmpty()) {
                Log.i("unknown mode $mode: audio-all, audio-duplex, audio-mix, audio-mic, audio-ear")
                exitProcess(1)
            }
            Locale.setDefault(Locale.US) // digits, whatever the phone's language is
            val seconds = args.firstNotNullOfOrNull { it.removePrefix("--seconds=").toIntOrNull()?.takeIf { _ -> it.startsWith("--seconds=") } } ?: DUPLEX_S
            val code = try {
                CallAudioProbe(parts, "--extra" in args, "--no-ask" !in args, seconds.coerceIn(5, 60)).run(base, device)
            } catch (t: Throwable) {
                Log.e("probe failed", t) // the guard puts the settings back when this process ends
                9
            }
            System.out.flush()
            Runtime.getRuntime().halt(code)
            throw IllegalStateException()
        }
    }
}
