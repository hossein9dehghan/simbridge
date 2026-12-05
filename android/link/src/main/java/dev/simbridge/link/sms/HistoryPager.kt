package dev.simbridge.link.sms

import dev.simbridge.link.DatePager
import dev.simbridge.protocol.v1.SmsHistoryPage
import dev.simbridge.protocol.v1.SmsHistoryRequest
import dev.simbridge.protocol.v1.SmsMessage

/** Answers SmsHistoryRequest. The next page is asked for with `before_date_ms` = the oldest date received; see [DatePager]. */
internal class HistoryPager(private val store: SmsStore, maxBytes: Int = MAX_BYTES) {
    private val pager = DatePager<SmsMessage>(maxBytes, { it.dateMs }, { it.serializedSize })

    /** Null if the request is invalid. */
    fun page(request: SmsHistoryRequest): SmsHistoryPage? {
        val thread = request.threadId
        val before = request.beforeDateMs
        if (thread < 0 || before < 0) return null
        val limit = when {
            request.limit == 0 -> DEFAULT_LIMIT
            request.limit < 0 -> MAX_LIMIT // uint32 above 2^31
            else -> minOf(request.limit, MAX_LIMIT)
        }
        val page = pager.page(
            limit,
            newest = { store.history(thread, before, it) },
            at = { store.historyAt(thread, it, MAX_SAME_DATE) },
            older = { store.history(thread, it, 1).isNotEmpty() },
        )
        return SmsHistoryPage.newBuilder().addAllMessages(page.rows).setHasMore(page.hasMore).build()
    }

    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val MAX_BYTES = DatePager.MAX_BYTES
        private const val MAX_SAME_DATE = 500
    }
}
