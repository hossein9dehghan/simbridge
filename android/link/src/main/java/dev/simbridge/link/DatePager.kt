package dev.simbridge.link

/**
 * Pages of dated rows, newest first, that never end between two rows of the same millisecond: whoever goes on from the
 * oldest date would miss the rest of them. Pages fit in one GATT message (64 KiB), except when the rows of one
 * millisecond alone are larger than that.
 */
internal class DatePager<T>(
    private val maxBytes: Int,
    private val dateMs: (T) -> Long,
    private val bytes: (T) -> Int,
) {
    class Page<T>(val rows: List<T>, val hasMore: Boolean)

    /**
     * [newest] gives the newest rows, at most so many; [at] all rows of one date; [older] whether the window has rows
     * before a date.
     */
    fun page(limit: Int, newest: (limit: Int) -> List<T>, at: (dateMs: Long) -> List<T>, older: (dateMs: Long) -> Boolean): Page<T> {
        val rows = newest(limit + 1)
        var more = rows.size > limit
        var page = rows.take(limit)
        if (more && dateMs(rows[limit]) == dateMs(page.last())) {
            val edge = dateMs(page.last())
            val whole = page.filter { dateMs(it) != edge }
            page = whole.ifEmpty { at(edge) }
            if (whole.isEmpty()) more = older(edge)
        }
        val fitting = cut(page)
        return Page(fitting, more || fitting.size < page.size)
    }

    /** The longest prefix of whole same-date groups within [maxBytes], but always at least one group. */
    private fun cut(page: List<T>): List<T> {
        val out = ArrayList<T>()
        var total = 0
        var i = 0
        while (i < page.size) {
            var end = i
            var size = 0
            while (end < page.size && dateMs(page[end]) == dateMs(page[i])) size += bytes(page[end++]) + FIELD_OVERHEAD
            if (out.isNotEmpty() && total + size > maxBytes) break
            out.addAll(page.subList(i, end))
            total += size
            i = end
        }
        return out
    }

    companion object {
        /** Below the 64 KiB of GATT by enough for the Envelope and the record around it. */
        const val MAX_BYTES = 48 * 1024
        const val FIELD_OVERHEAD = 6
    }
}
