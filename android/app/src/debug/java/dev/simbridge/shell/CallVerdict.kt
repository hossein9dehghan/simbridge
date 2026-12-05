package dev.simbridge.shell

/** Turns measurements into short answers. No Android classes. */
internal enum class Answer { YES, NO, UNCLEAR }

internal class Verdict(val answer: Answer, val why: String) {
    override fun toString() = "$answer - $why"
}

/** Timing of a running capture or injection. */
internal class Flow(
    val seconds: Double,
    /** Samples per second that really passed, after the first block. */
    val rate: Double,
    val maxGapMs: Double,
    /** Underruns after the first second (injection) or long read gaps (capture). */
    val glitches: Int,
    val firstMs: Double,
    val error: String? = null,
)

internal class MicTrial(
    val method: String,
    val applied: Boolean,
    val beeps: Int,
    val heardBeeps: Int?,
    val heardVoice: Boolean?,
    val uplink: Levels?,
)

internal class EarTrial(val method: String, val applied: Boolean, val downlink: Levels?, val heardSilent: Boolean?)

internal object CallVerdict {
    /** 20 ms levels above this are speech; a silent line is well below. */
    const val SPEECH_DB = -50.0
    const val QUIET_DB = -62.0

    fun speaks(l: Levels?) = l != null && !l.empty && l.loud > SPEECH_DB

    fun duplex(capture: Flow, inject: Flow, during: Levels): Verdict {
        val problems = buildList {
            capture.error?.let { add("capture: $it") }
            inject.error?.let { add("injection: $it") }
            if (during.empty) add("the capture is empty while injecting")
            if (capture.rate !in 15_760.0..16_240.0) add("capture rate %.0f Hz".format(capture.rate))
            if (inject.rate !in 15_760.0..16_240.0) add("injection rate %.0f Hz".format(inject.rate))
            if (capture.glitches > 0) add("${capture.glitches} long capture gaps (max %.0f ms)".format(capture.maxGapMs))
            if (inject.glitches > 0) add("${inject.glitches} underruns")
        }
        if (problems.isNotEmpty()) return Verdict(Answer.NO, problems.joinToString(", "))
        if (!speaks(during)) return Verdict(Answer.UNCLEAR, "timing is fine, but no speech was captured (was the iPhone side talking?)")
        return Verdict(Answer.YES, "%.0f s at once, speech %.0f dBFS, no gaps, no underruns".format(inject.seconds, during.loud))
    }

    /** Is the sound at this phone's microphone inside VOICE_DOWNLINK? Measured while the iPhone was muted. */
    fun localMic(downlink: Levels?, uplink: Levels?, match: Match?): Verdict {
        if (downlink == null) return Verdict(Answer.UNCLEAR, "downlink could not be captured")
        if (match?.found == true) return Verdict(Answer.YES, "downlink matches uplink: %.2f (chance %.2f), delay %.0f ms".format(match.value, match.control, match.lagMs))
        if (!speaks(uplink)) return Verdict(Answer.UNCLEAR, "no speech seen on the microphone side (uplink or voice_call capture)")
        if (downlink.empty || downlink.loud < QUIET_DB) return Verdict(Answer.NO, "you spoke (%.0f dBFS) and downlink stayed at %.0f".format(uplink!!.loud, downlink.loud))
        if (match?.absent == true) return Verdict(Answer.NO, "downlink has sound (%.0f dBFS) but it does not match your voice".format(downlink.loud))
        return Verdict(Answer.UNCLEAR, "downlink has sound (%.0f dBFS); was the iPhone muted?".format(downlink.loud))
    }

    fun injectedIn(levels: Levels?, match: Match?): Verdict {
        if (levels == null) return Verdict(Answer.UNCLEAR, "could not be captured")
        if (levels.empty) return Verdict(Answer.UNCLEAR, "the capture is all zeros")
        if (match == null || match.blocks < Match.MIN_BLOCKS) return Verdict(Answer.UNCLEAR, "too little audio")
        val numbers = "match %.2f, chance %.2f".format(match.value, match.control)
        return when {
            match.found -> Verdict(Answer.YES, "$numbers, delay %.0f ms, gain %.0f dB".format(match.lagMs, match.gainDb))
            match.absent -> Verdict(Answer.NO, numbers)
            else -> Verdict(Answer.UNCLEAR, numbers)
        }
    }

    /** Can the microphone be silenced by [trial] while injection goes on? [base] is the same without it. */
    fun mic(base: MicTrial?, trial: MicTrial): Verdict = when {
        !trial.applied -> Verdict(Answer.NO, "the phone refused it")
        trial.heardBeeps == null || trial.heardVoice == null -> Verdict(Answer.UNCLEAR, "no answer from the listener")
        trial.heardVoice -> Verdict(Answer.NO, "the voice was still heard")
        trial.heardBeeps != trial.beeps -> Verdict(Answer.NO, "injection did not arrive: ${trial.beeps} beeps played, ${trial.heardBeeps} heard")
        base?.heardVoice == true -> Verdict(Answer.YES, "voice gone, all ${trial.beeps} beeps heard")
        base?.heardVoice == false -> Verdict(Answer.UNCLEAR, "the voice was not heard without it either: injection may already replace the microphone")
        else -> Verdict(Answer.UNCLEAR, "no answer for the comparison")
    }

    /** Can the earpiece be silenced by [trial] while downlink capture goes on? */
    fun ear(base: EarTrial?, trial: EarTrial): Verdict {
        if (!trial.applied) return Verdict(Answer.NO, "the phone refused it")
        if (base == null || !speaks(base.downlink)) return Verdict(Answer.UNCLEAR, "no speech in the comparison")
        val level = trial.downlink ?: return Verdict(Answer.NO, "downlink could not be captured")
        if (level.empty) return Verdict(Answer.NO, "downlink capture became empty")
        val drop = base.downlink!!.loud - level.loud
        if (drop > 10) return Verdict(Answer.NO, "downlink capture fell by %.0f dB (or you stopped talking)".format(drop))
        return when (trial.heardSilent) {
            true -> Verdict(Answer.YES, "earpiece silent, capture changed by %.0f dB".format(-drop))
            false -> Verdict(Answer.NO, "the earpiece was still heard")
            null -> Verdict(Answer.UNCLEAR, "capture survives (%.0f dB), but nobody said if the earpiece was silent".format(-drop))
        }
    }

    /** "3 n" -> 3 beeps, voice not heard. Either part may be missing. */
    fun parseMic(line: String): Pair<Int?, Boolean?> {
        val clean = line.trim().lowercase()
        val beeps = Regex("\\d").find(clean)?.value?.toInt()
        val voice = Regex("[yn]").find(clean)?.value?.let { it == "y" }
        return beeps to voice
    }

    /** "bc" -> B and C were silent; "0" -> none was; nothing -> no answer. */
    fun parseEar(line: String, count: Int): List<Boolean?> {
        val clean = line.trim().lowercase()
        val letters = (0 until count).map { 'a' + it }
        if (clean == "0") return letters.map { false }
        if (clean.isEmpty() || clean.any { it !in letters && it != ' ' && it != ',' }) return letters.map { null }
        return letters.map { it in clean }
    }
}
