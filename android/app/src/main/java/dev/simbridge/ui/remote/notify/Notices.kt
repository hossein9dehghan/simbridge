package dev.simbridge.ui.remote.notify

import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.sync.Announcer
import dev.simbridge.remote.text.VerificationCode

/** What the user wants to be told, and where its content may be seen. */
internal data class NoticeSettings(
    val messages: Boolean = true,
    val missed: Boolean = true,
    val battery: Boolean = true,
    val content: Content = Content.ALWAYS,
) {
    enum class Content {
        ALWAYS,

        /** Not on the lock screen. */
        UNLOCKED,

        /** Nowhere: neither who nor what. */
        NEVER,
    }
}

/** A notification, before it has words and a look. */
internal sealed interface Shown {
    /** Posting the same again replaces it. An id, never a number. */
    val key: String

    /** The unread messages of a conversation. */
    data class Thread(
        val conversation: Conversation,
        /** The oldest first. */
        val lines: List<Line>,
        val canReply: Boolean,
        /** A one-time code in the newest. */
        val hasCode: Boolean,
        /** Something new: sound, and a look at it. */
        val alert: Boolean,
    ) : Shown {
        override val key get() = threadKey(conversation.id)

        /** [mine]: the answer that was just typed. */
        data class Line(val id: Long, val sender: String, val text: String, val mms: MmsKind?, val dateMs: Long, val mine: Boolean = false)
    }

    /** The newest first. */
    data class Missed(val calls: List<CallRow>, val alert: Boolean) : Shown {
        override val key get() = MISSED
    }

    data class NotSent(val message: Long, val thread: Long, val address: String, val unconfirmed: Boolean) : Shown {
        override val key get() = "failed-$thread"
    }

    data class Battery(val percent: Int) : Shown {
        override val key get() = "battery"
    }

    companion object {
        const val MISSED = "missed"
        private const val THREAD = "thread-"

        fun threadKey(id: Long) = "$THREAD$id"

        /** Null: not a conversation's. */
        fun thread(key: String): Long? = key.removePrefix(THREAD).takeIf { it != key }?.toLongOrNull()
    }
}

/** What the notices need of the stores. */
internal interface NoticeSource {
    /** The conversation on the screen. */
    val reading: Long?

    fun conversation(thread: Long): Conversation?

    /** Received and unread, the oldest first. */
    fun unread(thread: Long): List<Message>
    fun newMissed(): List<CallRow>
}

/** Android's side. */
internal interface NoticePort {
    fun post(shown: Shown)
    fun cancel(key: String)

    /** What is there now. The user may have wiped some away. */
    fun posted(): Set<String>
}

/**
 * Keeps the notifications of one SIM phone in step with its stores: each is made anew of what is unread, so that nothing is said twice and what was read on
 * any phone goes. On the thread of the engines.
 */
internal class NoticeBook(private val source: NoticeSource, private val port: NoticePort, private val settings: () -> NoticeSettings) : Announcer {
    override suspend fun message(notice: Notice) {
        if (!settings().messages || source.reading == notice.thread) return
        thread(notice.thread, alert = true)?.let(port::post)
    }

    override suspend fun missed(calls: List<CallRow>) {
        if (!settings().missed) return
        val all = (source.newMissed() + calls).distinctBy { it.id }.sortedByDescending { it.dateMs }
        port.post(Shown.Missed(all.take(MOST), alert = true))
    }

    override suspend fun notSent(job: OutgoingJob, unconfirmed: Boolean) {
        // It stands under the message.
        if (source.reading == job.thread) return
        port.post(Shown.NotSent(job.message, job.thread, job.address, unconfirmed))
    }

    override suspend fun lowBattery(percent: Int) {
        if (settings().battery) port.post(Shown.Battery(percent))
    }

    override suspend fun clear(kind: RowKind, ids: List<Long>) = refresh()

    /** Read, deleted, or seen, on whatever phone: what is said of it goes, and makes no sound. */
    fun refresh() {
        for (key in port.posted()) {
            if (key == Shown.MISSED) {
                val calls = source.newMissed()
                if (calls.isEmpty()) port.cancel(key)
                continue
            }
            val thread = Shown.thread(key) ?: continue
            val now = thread(thread, alert = false)
            if (now == null) port.cancel(key) else port.post(now)
        }
    }

    /** The user looks at it. */
    fun opened(thread: Long) {
        port.cancel(Shown.threadKey(thread))
        port.cancel("failed-$thread")
    }

    /** A reply from the notification, before it is sent. */
    fun replied(thread: Long, text: String, nowMs: Long) {
        val shown = thread(thread, alert = false) ?: return port.cancel(Shown.threadKey(thread))
        port.post(shown.copy(lines = shown.lines + Shown.Thread.Line(0, "", text, null, nowMs, mine = true), hasCode = false))
    }

    private fun thread(id: Long, alert: Boolean): Shown.Thread? {
        val conversation = source.conversation(id) ?: return null
        val unread = source.unread(id)
        val newest = unread.lastOrNull() ?: return null
        return Shown.Thread(
            conversation,
            unread.takeLast(MOST).map { Shown.Thread.Line(it.id, it.mms?.sender.orEmpty().ifEmpty { conversation.address }, it.text, it.mms?.let(MmsKind::of), it.dateMs) },
            canReply = conversation.members.isEmpty() && Addresses.canReply(conversation.address), hasCode = VerificationCode.find(newest.text) != null, alert = alert,
        )
    }

    companion object {
        private const val MOST = 8

        /** Who called, each once, the newest first. */
        fun callers(calls: List<CallRow>): List<String> = calls.filter { it.kind == CallKind.MISSED }.fold(emptyList()) { known, c ->
            if (known.any { if (it.isEmpty() || c.address.isEmpty()) it == c.address else Addresses.same(it, c.address) }) known else known + c.address
        }
    }
}
