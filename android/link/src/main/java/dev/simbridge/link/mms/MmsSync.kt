package dev.simbridge.link.mms

import dev.simbridge.link.DatePager
import dev.simbridge.link.sms.WatermarkStore
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.MmsMessage
import dev.simbridge.protocol.v1.MmsPage
import dev.simbridge.protocol.v1.MmsSyncRequest
import java.util.TreeMap
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * Received MMS for the iPhones (`mms.md`): answers pulls, and pushes new ones to an iPhone that asked on that session. The messaging app's
 * store is the queue; of each iPhone only the highest confirmed id is kept. Not thread-safe: use from one thread.
 */
internal class MmsSync(
    private val store: MmsStore,
    private val marks: WatermarkStore,
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val onResend: () -> Unit = {},
) {
    private class Pushed(val requestId: Long, val session: ControlSession, var done: Boolean = false)

    private class Feed(val peer: String) {
        var active: ControlSession? = null
        val asked = HashSet<ControlSession>()

        /** By row id; one message each. */
        val pushed = TreeMap<Long, Pushed>()
        var lost = false
    }

    private val feeds = HashMap<String, Feed>()

    /** When an incomplete one was first seen. */
    private val incomplete = HashMap<Long, Long>()
    private var scheduled = false

    fun onRequest(request: LinkRequest) {
        try {
            val page = page(request.envelope.mmsSyncRequest, if (request.session.kind == TransportKind.GATT) GATT_BYTES else DatePager.MAX_BYTES)
            if (page == null) request.error(ProtoError.Code.INVALID_ARGUMENT) else request.reply(Envelope.newBuilder().setMmsPage(page))
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
        val peer = peerTag(request.session.peerStaticKey)
        feeds.getOrPut(peer) { Feed(peer) }.asked += request.session
        look()
    }

    private fun page(request: MmsSyncRequest, maxBytes: Int): MmsPage? {
        val since = request.sinceDateMs
        val before = request.beforeDateMs
        if (since < 0 || before < 0) return null
        val limit = if (request.limit == 0) DEFAULT_LIMIT else if (request.limit < 0) MAX_LIMIT else minOf(request.limit, MAX_LIMIT)
        val fits = { m: MmsMessage -> fitting(m, maxBytes) }
        val page = DatePager<MmsMessage>(maxBytes, { it.dateMs }, { it.serializedSize }).page(
            limit,
            newest = { store.rows(since, before, it).map(fits) },
            at = { store.rowsAt(it, MAX_LIMIT).map(fits) },
            older = { store.rows(since, it, 1).isNotEmpty() },
        )
        return MmsPage.newBuilder().addAllMessages(page.rows).setHasMore(page.hasMore).build()
    }

    private fun fitting(m: MmsMessage, maxBytes: Int) = if (m.serializedSize > maxBytes - 64) MmsRows.smaller(m) else m

    fun onPaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        marks.remove(peer)
        feeds[peer]?.pushed?.clear()
        try {
            start(peer)
        } catch (_: SecurityException) {
            // Set on the first look that may read.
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
        val lost = feed.pushed.entries.firstOrNull { it.value.session === session && !it.value.done }?.key ?: return
        feed.pushed.tailMap(lost, true).clear()
        feed.lost = true
        look()
    }

    /** An Ack or Error for one of ours. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return false
        val one = feed.pushed.values.firstOrNull { it.session === session && it.requestId == envelope.inReplyTo } ?: return false
        one.done = true
        var mark: Long? = null
        while (feed.pushed.isNotEmpty() && feed.pushed.firstEntry()!!.value.done) mark = feed.pushed.pollFirstEntry()!!.key
        if (mark != null) marks.set(feed.peer, mark)
        return true
    }

    /** The messaging app's store changed, or may have. */
    fun onChanged() {
        if (scheduled) return
        scheduled = true
        later(SETTLE_MS) {
            scheduled = false
            look()
        }
    }

    private fun look() {
        if (feeds.values.none { it.active != null }) return
        try {
            feeds.values.toList().forEach(::push)
        } catch (_: SecurityException) {
            // The iPhone learns it from its pull.
        }
    }

    private fun start(peer: String): Long = store.maxId().also { marks.set(peer, it) }

    private fun push(feed: Feed) {
        val newest = store.maxId()
        val known = marks.get(feed.peer)
        if (known != null && newest < known) marks.set(feed.peer, newest)
        feed.pushed.tailMap(newest, false).clear()
        val session = feed.active ?: return
        val mark = if (known == null) start(feed.peer) else minOf(known, newest)
        val from = maxOf(mark, if (feed.pushed.isEmpty()) 0 else feed.pushed.lastKey())
        if (newest <= from || session !in feed.asked) return
        for (message in store.after(from, MAX_WAITING)) {
            if (MmsRows.incomplete(message)) {
                val since = incomplete.getOrPut(message.id) { clock.nowMs() }
                if (clock.nowMs() - since < PATIENCE_MS) {
                    later(AGAIN_MS) { onChanged() }
                    return // those after it wait too: the mark must not go past it
                }
            }
            incomplete.remove(message.id)
            val fits = fitting(message, if (session.kind == TransportKind.GATT) GATT_BYTES else DatePager.MAX_BYTES)
            val id = session.send(Envelope.newBuilder().setMmsPage(MmsPage.newBuilder().addMessages(fits))) ?: return
            feed.pushed[message.id] = Pushed(id, session)
            if (feed.lost) onResend()
            feed.lost = false
            if (feed.pushed.size > MAX_WAITING) feed.pushed.pollFirstEntry()
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val GATT_BYTES = 12 * 1024
        const val MAX_WAITING = 50
        const val SETTLE_MS = 500L
        const val AGAIN_MS = 1_000L
        const val PATIENCE_MS = 10_000L
    }
}
