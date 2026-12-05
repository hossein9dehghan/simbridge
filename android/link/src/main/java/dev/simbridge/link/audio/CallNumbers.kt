package dev.simbridge.link.audio

/**
 * What [SoundMeter] said about the last [CALLS] calls, for a problem report: of every number the smallest and the largest of its lines. In memory only, and nothing but known names with numbers or
 * known words, whatever is put in. A new call begins where nothing was said for [GAP_MS]; which call it was is not known. Thread-safe.
 */
class CallNumbers(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private class Range(var least: Long, var most: Long)

    private class Label {
        var lines = 0
        var ms = 0L
        val numbers = LinkedHashMap<String, Range>()
        val words = LinkedHashMap<String, String>()
    }

    /** The newest last. */
    private val calls = ArrayDeque<LinkedHashMap<String, Label>>()
    private var lastMs = 0L

    /** One line of a meter. */
    @Synchronized
    fun add(line: String) {
        val parts = line.split(' ')
        val name = parts.first()
        if (name !in LABELS || parts.size < 2) return
        val now = nowMs()
        if (calls.isEmpty() || now - lastMs >= GAP_MS) calls.addLast(LinkedHashMap())
        while (calls.size > CALLS) calls.removeFirst()
        lastMs = now
        val label = calls.last().getOrPut(name, ::Label)
        label.lines++
        for (part in parts.drop(1)) {
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            val number = value.takeIf { NUMBER.matches(it) }?.toLong()
            when {
                key == "ms" -> label.ms += number ?: 0
                number != null && key in NUMBERS -> label.numbers[key]?.let {
                    it.least = minOf(it.least, number)
                    it.most = maxOf(it.most, number)
                } ?: label.numbers.put(key, Range(number, number))
                key in WORDS && WORDS.getValue(key).matches(value) -> label.words[key] = value
            }
        }
    }

    /** The newest call first; "" when there was none. */
    @Synchronized
    fun text(): String = calls.reversed().mapIndexed { i, call ->
        call.entries.joinToString("") { (name, label) ->
            val numbers = label.numbers.map { (key, r) -> if (r.least == r.most) "$key=${r.least}" else "$key=${r.least}..${r.most}" }
            (listOf("call${i + 1} $name seconds=${label.ms / 1_000}") + numbers + label.words.map { (key, word) -> "$key=$word" }).joinToString(" ", postfix = "\n")
        }
    }.joinToString("")

    companion object {
        /** Every name that can be in it. */
        val NAMES: Set<String> get() = NUMBERS + WORDS.keys + "seconds"

        const val CALLS = 3
        const val GAP_MS = 20_000L
        private val NUMBER = Regex("-?\\d{1,5}")
        private val LABELS = setOf("app", "link", "server", "silence")

        /** Every number that a meter has, and the silence of the phone. */
        private val NUMBERS = setOf(
            "io", "io_ms", "io_gap_ms", "up", "down", "down_at_once", "up_db", "up_out_db", "down_db", "down_out_db", "echo", "level_db", "voice_db",
            "cap", "cap_db", "cap_gap_ms", "cap_dropped", "inj", "inj_dropped", "inj_dry", "inj_queue_ms", "inj_write_ms", "track_queue_ms", "track_underruns", "method", "rec_buf_ms",
            "track_buf_ms", "flows", "write_ms", "played", "concealed", "in_late", "in_dropped", "in_twice", "stretched", "undecodable", "held_ms", "target_ms", "sent", "dropped", "queued",
            "late", "waited_ms", "unsent", "cmd_ms", "low_ms", "mic_ms", "ear_ms", "over_ms", "renews", "resends", "resend",
        )
        private val WORDS = mapOf(
            "source" to Regex("(downlink|call|uplink|extraction)/(float|16)"),
            "silent" to Regex("(mic|-)/(ear|-)(/taken)?"),
            "knobs" to Regex("-?\\d{1,2}/-?\\d{1,2}/\\d"),
            "open_ms" to Regex("\\d{1,5}/\\d{1,5}/\\d{1,5}"),
            "echo_way" to Regex("-|\\d{1,4}ms/-\\d{1,3}"),
            "via" to Regex("TCP|L2CAP|GATT"),
        )
    }
}
