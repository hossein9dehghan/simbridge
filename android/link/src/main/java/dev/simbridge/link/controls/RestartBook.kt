package dev.simbridge.link.controls

import dev.simbridge.link.store.AtomicTextFile
import java.io.IOException

/** The restarts that were asked for, on disk: none of them may happen twice, also not after the restart. Ids and times only. */
internal class RestartBook(private val store: AtomicTextFile, private val wallMs: () -> Long) {
    private val asked = ArrayDeque<Pair<String, Long>>()

    init {
        try {
            for (line in store.read().orEmpty()) {
                val parts = line.split(' ')
                val at = parts.getOrNull(1)?.toLongOrNull() ?: continue
                asked += parts[0] to at
            }
        } catch (_: IOException) {
        }
    }

    fun knows(id: String) = asked.any { it.first == id }

    /** Setting the clock back neither ends the limit nor makes it last for long. */
    fun tooMany(): Boolean {
        val now = wallMs()
        return asked.count { (_, at) -> now - at > -HOUR_MS && now - at < HOUR_MS } >= PER_HOUR
    }

    /** Before anything is done. Throws when it cannot be kept. */
    fun add(id: String) {
        asked += id to wallMs()
        while (asked.size > MOST) asked.removeFirst()
        store.write(asked.map { (known, at) -> "$known $at" })
    }

    private companion object {
        const val PER_HOUR = 2
        const val HOUR_MS = 3_600_000L
        const val MOST = 10
    }
}
