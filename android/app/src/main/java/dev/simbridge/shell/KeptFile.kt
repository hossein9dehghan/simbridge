package dev.simbridge.shell

import dev.simbridge.shell.RestoreGuard.Kept

/**
 * What the guard has to put back, on disk, for the case that both processes die at once (adbd takes its whole cgroup
 * with it) or the phone restarts. No Android classes here.
 */
internal object KeptFile {
    private const val HEADER = "simbridge-kept-1"

    fun encode(kept: Map<Setting, Kept>, boot: String): String =
        (listOf("$HEADER $boot") + kept.map { (s, k) -> "${s.name} ${k.original} ${k.value ?: "-"}" }).joinToString("") { "$it\n" }

    /** With the boot it was written in. Null: nothing usable. A line that was cut off counts for nothing. */
    fun decode(text: String): Pair<Map<Setting, Kept>, String>? {
        val lines = text.substringBeforeLast('\n', "").lines()
        val head = lines.firstOrNull()?.split(' ') ?: return null
        if (head.size != 2 || head[0] != HEADER) return null
        val kept = LinkedHashMap<Setting, Kept>()
        for (line in lines.drop(1)) {
            val parts = line.split(' ')
            val setting = Setting.entries.firstOrNull { it.name == parts[0] } ?: continue
            val original = parts.getOrNull(1)?.toIntOrNull() ?: continue
            if (parts.size == 3) kept[setting] = Kept(original, parts[2].toIntOrNull())
        }
        return kept to head[1]
    }
}
