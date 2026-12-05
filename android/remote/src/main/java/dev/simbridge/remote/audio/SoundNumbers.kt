package dev.simbridge.remote.audio

import dev.simbridge.protocol.link.TransportKind

/** Numbers about the sound of the last calls, for a problem report: in memory only, no sound, no call, nobody's number. Which call it was is not known: a new one begins where no sound ended for a while. Thread-safe. */
class SoundNumbers(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    /** The newest last. */
    private val calls = ArrayDeque<ArrayList<String>>()
    private var last: Long? = null

    /** A connection that carried sound has ended. */
    fun note(n: SoundNumbersOf) {
        val line = listOf(
            "sent" to n.sent, "dropped" to n.dropped, "slowest_ms" to n.slowestSendMs.toInt(), "received" to n.received, "played" to n.played, "empty" to n.underruns, "gaps" to n.gaps,
            "late" to n.late, "skipped" to n.skipped, "undecodable" to n.undecodable, "buffer_ms" to n.bufferMs,
        ).joinToString(" ", if (n.way == TransportKind.TCP) "wifi " else "bluetooth ") { "${it.first}=${it.second.coerceIn(0, 99_999)}" }
        synchronized(this) {
            val now = nowMs()
            if (last?.let { now - it < GAP_MS } != true || calls.isEmpty()) calls += ArrayList<String>()
            if (calls.size > CALLS) calls.removeFirst()
            calls.last().let {
                it += line
                if (it.size > LINES) it.removeAt(0)
            }
            last = now
        }
    }

    /** The newest call first. */
    val lines: List<String> get() = synchronized(this) { calls.reversed().flatMapIndexed { i, lines -> lines.map { "call${i + 1} $it" } } }

    private companion object {
        const val CALLS = 3
        const val LINES = 6
        const val GAP_MS = 20_000L
    }
}
