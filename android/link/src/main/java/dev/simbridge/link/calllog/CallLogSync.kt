package dev.simbridge.link.calllog

import dev.simbridge.link.DatePager
import dev.simbridge.link.sms.WatermarkStore
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogPage
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.Envelope
import java.util.TreeMap
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * The call log for the iPhones (`sync.md`): answers pulls, and pushes new rows on the active session.
 *
 * The call log is the queue: per phone only the highest confirmed row id is stored. Rows that were not confirmed go out
 * again on the next session, because a pull starts 10 minutes before the newest date the iPhone has, and the date of a
 * row is the beginning of its call: a long call that ends while the iPhone is away would never be asked for.
 *
 * A session is pushed to only after the iPhone asked on it. One that does not know the call log would never confirm, and
 * a GATT session is closed over that (`transport.md`), again and again.
 *
 * Not thread-safe: use from one thread. Keeps no rows.
 */
internal class CallLogSync(
    private val store: CallLogStore,
    private val marks: WatermarkStore,
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    maxBytes: Int = DatePager.MAX_BYTES,
    /** Rows went out again whose first sending was not confirmed. */
    private val onResend: () -> Unit = {},
) {
    private class Pushed(val requestId: Long, val session: ControlSession, var done: Boolean = false)

    private class Feed(val peer: String) {
        var active: ControlSession? = null

        /** Open sessions it asked on. */
        val asked = HashSet<ControlSession>()

        /** Pushed pages that are not yet below the watermark, by their highest row id. */
        val pushed = TreeMap<Long, Pushed>()

        /** Pages were lost with their session and not sent again yet. */
        var lost = false
    }

    private val pager = DatePager<CallLogEntry>(maxBytes, { it.dateMs }, { it.serializedSize })
    private val feeds = HashMap<String, Feed>()
    private var scheduled = false
    private var lastLookMs: Long? = null

    // ------------------------------------------------------------ pull

    fun onRequest(request: LinkRequest) {
        answer(request)
        val peer = peerTag(request.session.peerStaticKey)
        feeds.getOrPut(peer) { Feed(peer) }.asked += request.session
        look()
    }

    private fun answer(request: LinkRequest) {
        val page = try {
            page(request.envelope.callLogSyncRequest)
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
            return
        }
        if (page == null) request.error(ProtoError.Code.INVALID_ARGUMENT)
        else request.reply(Envelope.newBuilder().setCallLogPage(page))
    }

    /** Null if the request is invalid. */
    private fun page(request: CallLogSyncRequest): CallLogPage? {
        val since = request.sinceDateMs
        if (since < 0) return null // above 2^63
        val limit = when {
            request.limit == 0 -> DEFAULT_LIMIT
            request.limit < 0 -> MAX_LIMIT // uint32 above 2^31
            else -> minOf(request.limit, MAX_LIMIT)
        }
        val page = pager.page(
            limit,
            newest = { store.rows(since, 0, it) },
            at = { store.rowsAt(it, MAX_LIMIT) },
            older = { store.rows(since, it, 1).isNotEmpty() },
        )
        return CallLogPage.newBuilder().addAllEntries(page.rows).setHasMore(page.hasMore).build()
    }

    // ------------------------------------------------------------ push

    /** A phone was paired: it is told of calls from now on; older ones it pulls. */
    fun onPaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        marks.remove(peer)
        feeds[peer]?.pushed?.clear()
        try {
            start(peer)
        } catch (_: SecurityException) {
            // No READ_CALL_LOG: set on the first look that may read.
        }
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        feeds.remove(peer)
        marks.remove(peer)
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        feeds.getOrPut(peer) { Feed(peer) }.active = session
        look()
    }

    fun onClosed(session: ControlSession) {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return
        if (feed.active === session) feed.active = null
        feed.asked -= session
        // With everything above the first lost page, so that nothing in between is skipped. The iPhone knows repeated rows.
        val lost = feed.pushed.entries.firstOrNull { it.value.session === session && !it.value.done }?.key ?: return
        feed.pushed.tailMap(lost, true).clear()
        feed.lost = true
        look()
    }

    /** An Ack or Error for one of our pages. False if it belongs to something else. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return false
        // An Error counts as handled too (transport.md); the row can still be pulled.
        val page = feed.pushed.values.firstOrNull { it.session === session && it.requestId == envelope.inReplyTo } ?: return false
        page.done = true
        var mark: Long? = null
        while (feed.pushed.isNotEmpty() && feed.pushed.firstEntry()!!.value.done) mark = feed.pushed.pollFirstEntry()!!.key
        if (mark != null) marks.set(feed.peer, mark)
        return true
    }

    /** The call log may have changed. Android says so several times for one call, and for every row that is marked as seen. */
    fun onChanged() {
        if (scheduled) return
        scheduled = true
        val quiet = lastLookMs?.let { it + MIN_GAP_MS - clock.nowMs() } ?: 0
        later(maxOf(SETTLE_MS, quiet)) {
            scheduled = false
            look()
        }
    }

    /** A call ended: its row is written about now. Also works when Android's notification of it does not come. */
    fun onCallEnded() = LOOKS_MS.forEach { later(it, ::look) }

    private fun look() {
        if (feeds.isEmpty()) return
        lastLookMs = clock.nowMs()
        try {
            feeds.values.toList().forEach(::push)
        } catch (_: SecurityException) {
            // No READ_CALL_LOG: the iPhone learns it from its pull.
        }
    }

    private fun start(peer: String): Long = store.maxId().also { marks.set(peer, it) }

    private fun push(feed: Feed) {
        // Rows may have been deleted (or the log restored), and their ids may be used again.
        val newest = store.maxId()
        val known = marks.get(feed.peer)
        if (known != null && newest < known) marks.set(feed.peer, newest)
        feed.pushed.tailMap(newest, false).clear()
        val session = feed.active ?: return
        val mark = if (known == null) start(feed.peer) else minOf(known, newest)
        val from = maxOf(mark, if (feed.pushed.isEmpty()) 0 else feed.pushed.lastKey())
        if (newest <= from || session !in feed.asked) return
        for (rows in store.after(from, MAX_WAITING).sortedBy { it.id }.chunked(MAX_ROWS)) {
            val page = CallLogPage.newBuilder().addAllEntries(rows.sortedWith(NEWEST_FIRST))
            val id = session.send(Envelope.newBuilder().setCallLogPage(page)) ?: return
            feed.pushed[rows.last().id] = Pushed(id, session)
            if (feed.lost) onResend()
            feed.lost = false
            // An iPhone that never confirms: the oldest are not waited for any more.
            if (feed.pushed.size > MAX_UNCONFIRMED) feed.pushed.pollFirstEntry()
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 100

        /** A page cannot be continued, so the rest of a window is asked for with a larger limit. The size is bounded anyway. */
        const val MAX_LIMIT = 1_000

        /** Pushed after a long absence; older rows are left to the pull. */
        const val MAX_WAITING = 200
        const val MAX_ROWS = 50
        const val MAX_UNCONFIRMED = 64
        const val SETTLE_MS = 300L
        const val MIN_GAP_MS = 1_000L
        val LOOKS_MS = longArrayOf(1_000, 3_000, 6_000)
        private val NEWEST_FIRST = compareByDescending<CallLogEntry> { it.dateMs }.thenByDescending { it.id }
    }
}
