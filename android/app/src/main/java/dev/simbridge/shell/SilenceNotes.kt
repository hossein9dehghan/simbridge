package dev.simbridge.shell

/** A way to keep a phone silent, tried where nobody knows its model. */
internal enum class Way(val setting: Setting) {
    /** Its microphone is not the phone's. */
    HEADSET(Setting.FAKE_HEADSET),

    /** With the lowest volumes ([Silencer]). */
    MUTE(Setting.VOICE_MUTE),
    ;

    /** [mic]: the phone's microphone too, if the way needs that. */
    fun methods(mic: Boolean): SilenceMethods = when (this) {
        HEADSET -> SilenceMethods(mic = listOf(setting), ear = listOf(setting))
        MUTE -> SilenceMethods(mic = if (mic) listOf(Setting.MIC_MUTE) else emptyList(), ear = listOf(setting))
    }
}

/** What was wrong with a [Way]. [weight]: [WayNote.OUT] of it are enough. */
internal enum class Fault(val weight: Int) {
    /** The phone does not take it. */
    REFUSED(4),

    /** The other party was not heard any more, and was heard again without it. */
    NO_SOUND(4),

    /** The iPhone's voice went no further. */
    NO_VOICE(4),

    /** The phone undid it again and again. */
    FOUGHT(2),

    /** After the call this phone's own sound was not as it should be. */
    OUTPUT(4),

    /** Our process ended with it; that may have had other reasons. */
    DIED(2),

    /** Somebody heard the call from this phone. */
    AUDIBLE(4),
}

/** What is known of one [Way] on this phone. [faults]: the sum of the weights. [silent]: what the user heard, if asked. */
internal data class WayNote(val works: Boolean = false, val fault: Fault? = null, val faults: Int = 0, val silent: Boolean? = null) {
    val isOut get() = faults >= OUT

    fun worked() = copy(works = true, fault = null, faults = 0)

    /** It could not be told whose fault it was. */
    fun doubted() = copy(faults = minOf(OUT, faults + 1))

    /** What worked before is not given up for one bad call. */
    fun failed(why: Fault): WayNote {
        val sum = minOf(OUT, faults + if (works && why in ONCE) 2 else why.weight)
        return copy(works = works && sum < OUT, fault = why, faults = sum)
    }

    companion object {
        const val OUT = 4
        private val ONCE = setOf(Fault.NO_SOUND, Fault.NO_VOICE)
    }
}

/** The phone's own microphone in a call into which a voice is played. */
internal enum class MicNote {
    UNKNOWN,

    /** Measured: while it is mute, the iPhone's voice still reaches the call. */
    REACHES,

    /** Measured: the iPhone's voice ends with it. */
    STOPS,

    /** This phone does not show what goes into the call. */
    NOT_SEEN,

    /** Looking at that disturbs the call. */
    HARMFUL,
}

/**
 * What was found out about this phone with this version of its system: words about ways, nothing about calls. [open]: in use, or used and not looked after
 * yet; [after]: the second of these. No Android classes.
 */
internal data class SilenceNotes(
    val build: String,
    val ways: Map<Way, WayNote> = emptyMap(),
    val mic: MicNote = MicNote.UNKNOWN,
    val open: Way? = null,
    val after: Boolean = false,
) {
    fun of(way: Way) = ways[way] ?: WayNote()
    fun with(way: Way, note: WayNote) = copy(ways = ways + (way to note))

    fun encode(): String = buildString {
        append("$HEADER $build\n")
        for ((way, n) in ways) append("way ${way.name} ${n.works} ${n.fault ?: "-"} ${n.faults} ${n.silent ?: "-"}\n")
        append("mic ${mic.name}\n")
        if (open != null) append("open ${open.name} $after\n")
    }

    companion object {
        private const val HEADER = "simbridge-silence-1"

        /** Of another phone, or of another version of its system: nothing is known. A line that was cut off counts for nothing. */
        fun decode(text: String, build: String): SilenceNotes {
            val lines = text.substringBeforeLast('\n', "").lines()
            var notes = SilenceNotes(build)
            if (lines.first() != "$HEADER $build") return notes
            for (line in lines.drop(1)) {
                val p = line.split(' ')
                val way = p.getOrNull(1)?.let { name -> Way.entries.firstOrNull { it.name == name } }
                when {
                    p[0] == "way" && p.size == 6 && way != null -> notes = notes.with(
                        way,
                        WayNote(p[2] == "true", Fault.entries.firstOrNull { it.name == p[3] }, (p[4].toIntOrNull() ?: 0).coerceIn(0, WayNote.OUT), p[5].toBooleanStrictOrNull()),
                    )
                    p[0] == "mic" && p.size == 2 -> notes = notes.copy(mic = MicNote.entries.firstOrNull { it.name == p[1] } ?: MicNote.UNKNOWN)
                    p[0] == "open" && p.size == 3 && way != null -> notes = notes.copy(open = way, after = p[2] == "true")
                }
            }
            return notes
        }
    }
}

/** What kind of phone this is, for guesses only. [sco]: the sound of its calls can go to a Bluetooth headset; null: it does not say. */
internal class PhoneProfile(val model: String, val build: String, private val maker: String, private val sco: () -> Boolean?) {
    /** What is tried, in this order. Where it is not known whether there is such an output, the headset comes first only where one like it was heard to work. */
    val order: List<Way> by lazy {
        when (sco()) {
            true -> listOf(Way.HEADSET, Way.MUTE)
            false -> listOf(Way.MUTE)
            null -> if (maker.lowercase() in HEARD) listOf(Way.HEADSET, Way.MUTE) else listOf(Way.MUTE, Way.HEADSET)
        }
    }

    private companion object {
        val HEARD = setOf("samsung")
    }
}

/** What `dumpsys media.audio_policy` says. Its words differ between versions, so only a few are looked for. No Android classes. */
internal object AudioPolicyText {
    /** Until Android 13 the name is on a line of its own, from 14 on it is on the first one. */
    private val MODULE = Regex("""^\s*- HW Module \d+""")
    private val NAME = Regex("""^\s*- name: "?([^\s"]+)""")
    private val NAMED = Regex("""^\s*\d+\. Handle: \d+; "?([^";]+)""")

    /** The primary module has an output to a Bluetooth headset for calls. Null: not understood. */
    fun hasSco(dump: String): Boolean? {
        var module: String? = null
        var understood = false
        for (line in dump.lineSequence()) {
            if (MODULE.containsMatchIn(line)) module = ""
            if (module == "") NAME.find(line)?.let { module = it.groupValues[1] }
            NAMED.find(line)?.let { module = it.groupValues[1] }
            if (module != "primary") continue
            if ("AUDIO_DEVICE_OUT_BLUETOOTH_SCO" in line) return true
            if ("AUDIO_DEVICE_OUT_EARPIECE" in line) understood = true
        }
        return if (understood) false else null
    }
}
