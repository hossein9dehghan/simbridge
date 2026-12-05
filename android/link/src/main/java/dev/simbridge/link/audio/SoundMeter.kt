package dev.simbridge.link.audio

/**
 * Numbers about call audio, one line every 5 s: counts, times and sizes, never sound and nothing about
 * people or calls. Thread-safe. Without a meter nothing is measured.
 */
class SoundMeter(
    private val label: String,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val everyMs: Long = EVERY_MS,
    private val out: (String) -> Unit,
) {
    private val counts = LinkedHashMap<String, Long>()
    private val worst = LinkedHashMap<String, Long>()
    private val shown = LinkedHashMap<String, String>()
    private val totals = HashMap<String, Long>()
    private val beats = HashMap<String, Long>()
    private var since = nowMs()

    /** Starts at 0 again with every line; 0 is shown too once it was counted. */
    @Synchronized
    fun count(name: String, n: Long = 1) {
        counts[name] = (counts[name] ?: 0) + n
    }

    /** Like [count], for something that counts by itself: adds what came since the last time. */
    @Synchronized
    fun total(name: String, value: Long) {
        val before = totals.put(name, value) ?: 0
        counts[name] = (counts[name] ?: 0) + maxOf(0, value - before)
    }

    /** The largest one of each line. */
    @Synchronized
    fun max(name: String, value: Long) {
        worst[name] = maxOf(worst[name] ?: value, value)
    }

    /** The longest time between two of these, also across lines. */
    @Synchronized
    fun beat(name: String) {
        val now = nowMs()
        beats.put(name, now)?.let { max(name, now - it) }
    }

    /** The last value, on every line. */
    @Synchronized
    fun show(name: String, value: Any) {
        shown[name] = value.toString()
    }

    /** Prints the line if it is time. */
    fun tick() {
        val line = synchronized(this) {
            val now = nowMs()
            if (now - since < everyMs) return
            val numbers = counts.map { "${it.key}=${it.value}" } + worst.map { "${it.key}=${it.value}" } + shown.map { "${it.key}=${it.value}" }
            val text = (listOf(label, "ms=${now - since}") + numbers).joinToString(" ")
            since = now
            counts.keys.forEach { counts[it] = 0 }
            worst.clear()
            text
        }
        out(line)
    }

    companion object {
        const val EVERY_MS = 5_000L
    }
}
