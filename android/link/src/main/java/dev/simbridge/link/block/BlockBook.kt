package dev.simbridge.link.block

import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.protocol.v1.BlockState
import java.io.IOException

/**
 * The lists of all iPhones on disk, as one file that the call screening can read without anything else of the link. Every method reads or
 * writes the file; use from one thread for changes.
 */
internal class BlockBook(private val file: AtomicTextFile) {
    /** By the iPhone's tag. [pausedUntilMs]: wall clock. */
    class Content(val lists: Map<String, BlockState>, val pausedUntilMs: Long)

    fun read(): Content = try {
        parse(file.read().orEmpty())
    } catch (_: IOException) {
        Content(emptyMap(), 0)
    }

    @Throws(IOException::class)
    fun write(content: Content) = file.write(
        listOf(HEADER, content.pausedUntilMs.toString()) + content.lists.map { (peer, list) -> "$peer\t${base64Url(list.toByteArray())}" },
    )

    private fun parse(lines: List<String>): Content {
        if (lines.size < 2 || lines[0] != HEADER) return Content(emptyMap(), 0)
        val lists = lines.drop(2).mapNotNull { line ->
            val f = line.split('\t')
            val bytes = f.getOrNull(1)?.let(::fromBase64Url) ?: return@mapNotNull null
            try {
                f[0] to BlockState.parseFrom(bytes)
            } catch (_: IOException) {
                null
            }
        }
        return Content(lists.toMap(), lines[1].toLongOrNull() ?: 0)
    }

    companion object {
        private const val HEADER = "simbridge-blocks-1"

        /** Whether this phone itself should refuse a call that comes in. */
        fun rejects(content: Content, number: String, withheld: Boolean, isEmergency: (String) -> Boolean, nowMs: Long): Boolean {
            if (paused(content, nowMs) || (number.isNotEmpty() && isEmergency(BlockRules.plain(number)))) return false
            return content.lists.values.any { it.rejectOnPhone && BlockRules.blocksCall(it.rulesList, number, withheld) }
        }

        /** A clock that was set back does not stretch it. */
        fun paused(content: Content, nowMs: Long) = content.pausedUntilMs - nowMs in 1..BlockRules.PAUSE_MS
    }
}
