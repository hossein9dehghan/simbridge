package dev.simbridge.link.sms

import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SmsReceived

/**
 * Pushes new inbox messages to the paired iPhones, each until the iPhone confirms it with an Ack.
 *
 * The message provider is the queue: only the last confirmed row id is stored per phone. Message text is never kept,
 * on disk or in memory, beyond the moment it is sent. Messages that arrive while the iPhone is away (or while our
 * process is dead) go out on the next connection. A message may be sent twice (session lost before the Ack); the
 * iPhone recognises it by `SmsMessage.id` and `date_ms`.
 *
 * Not thread-safe: use from one thread.
 */
internal class IncomingSms(
    private val store: SmsStore,
    private val watermarks: WatermarkStore,
    private val window: Int = 16,
    /** Messages went out again whose first sending was not confirmed. */
    private val onResend: () -> Unit = {},
) {
    private class Pushed(val dateMs: Long, val requestId: Long, val session: ControlSession, var done: Boolean = false)

    private class Feed(val peer: String) {
        var active: ControlSession? = null

        /** Pushed and not yet below the watermark, by row id. */
        val pushed = java.util.TreeMap<Long, Pushed>()

        /** Row ids whose session ended before they were confirmed. */
        val lost = HashSet<Long>()
    }

    private val feeds = HashMap<String, Feed>()

    /** A phone was paired: it starts with messages that arrive from now on; older ones are history. */
    fun onPaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        watermarks.remove(peer)
        feeds[peer]?.let {
            it.pushed.clear()
            it.lost.clear()
        }
        try {
            start(peer)
        } catch (_: SecurityException) {
            // No READ_SMS: set on the first sync that may read.
        }
    }

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        feeds.remove(peer)
        watermarks.remove(peer)
    }

    /** New messages go to [session] from now on; null while the phone is not connected. */
    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        feeds.getOrPut(peer) { Feed(peer) }.active = session
        sync()
    }

    /** What [session] left unconfirmed is sent again on the active session. */
    fun onClosed(session: ControlSession) {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return
        val lost = feed.pushed.filterValues { it.session === session && !it.done }.keys
        feed.lost += lost
        feed.pushed.keys.removeAll(lost)
        if (feed.active === session) feed.active = null
        sync()
    }

    /** Sends what is new. Call whenever the inbox may have changed. Returns false without READ_SMS. */
    fun sync(): Boolean = try {
        feeds.values.toList().forEach(::push)
        true
    } catch (_: SecurityException) {
        false
    }

    /** An Ack or Error for one of our pushes. False if it belongs to something else. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return false
        // A refused push counts as handled too: retrying for ever would block everything behind it, and the
        // message stays available through history.
        val confirmed = feed.pushed.values.firstOrNull { it.session === session && it.requestId == envelope.inReplyTo } ?: return false
        confirmed.done = true
        var mark: Long? = null
        while (feed.pushed.isNotEmpty() && feed.pushed.firstEntry()!!.value.done) mark = feed.pushed.pollFirstEntry()!!.key
        if (mark != null) {
            watermarks.set(feed.peer, mark)
            sync()
        }
        return true
    }

    private fun start(peer: String): Long = store.maxInboxId().also { watermarks.set(peer, it) }

    private fun push(feed: Feed) {
        // Rows may have been deleted (or the database restored) and their ids may be used again. Noticed also while the
        // phone is away: afterwards a new row can have the id of the deleted one.
        val newest = store.maxInboxId()
        val known = watermarks.get(feed.peer)
        if (known != null && newest < known) watermarks.set(feed.peer, newest)
        feed.pushed.tailMap(newest, false).clear()
        feed.lost.removeAll { it > newest }
        val session = feed.active ?: return
        val mark = if (known == null) start(feed.peer) else minOf(known, newest)
        // Read again from the watermark: that is how messages lost with a closed session come back.
        var again = false
        for (message in store.inboxAfter(mark, window)) {
            val earlier = feed.pushed[message.id]
            if (earlier != null && earlier.dateMs == message.dateMs) continue
            if (earlier == null && feed.pushed.size >= window) continue
            val id = session.send(Envelope.newBuilder().setSmsReceived(SmsReceived.newBuilder().setMessage(message))) ?: break
            feed.pushed[message.id] = Pushed(message.dateMs, id, session)
            if (feed.lost.remove(message.id)) again = true
        }
        if (again) onResend()
    }
}
