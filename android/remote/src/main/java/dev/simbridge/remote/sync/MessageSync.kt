package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.MmsPage
import dev.simbridge.protocol.v1.MmsSyncRequest
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SmsHistoryPage
import dev.simbridge.protocol.v1.SmsHistoryRequest
import dev.simbridge.protocol.v1.SmsReceived
import dev.simbridge.protocol.v1.SmsStatus
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.PhoneMms
import dev.simbridge.remote.store.PhoneSms
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.store.CallRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the user is told. Set by the app; here it only happens at the right moment, and once. */
interface Announcer {
    suspend fun message(notice: Notice) {}
    suspend fun missed(calls: List<CallRow>) {}

    /** [unconfirmed]: it may have been sent. */
    suspend fun notSent(job: OutgoingJob, unconfirmed: Boolean) {}

    /** Read or gone: whatever is shown of them goes. Ids of messages or calls. */
    suspend fun clear(kind: RowKind, ids: List<Long>) {}

    /** Battery of the SIM phone is low. */
    suspend fun lowBattery(percent: Int) {}

    object None : Announcer
}

enum class SendOutcome {
    ACCEPTED, NOT_SENT,

    /** No answer: the phone may have it. */
    UNKNOWN,

    /** Nothing to do. */
    NONE,
}

/** SMS and MMS: history, live, and the outbox that never sends twice (client ids). On [scope]'s single thread; the public functions come from anywhere. */
class MessageSync(
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    private val db: PhoneDb,
    private val store: MessageStore,
    private val timing: Timing = Timing(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    class Timing(
        /** How long a message without an answer is offered to the phone again after a reconnect. */
        val resendWindowMs: Long = 600_000,
        /** After this it is shown as not confirmed. */
        val confirmationMs: Long = 60_000,
    )

    var announcer: Announcer = Announcer.None

    /** Whether the messages of this address are put aside (blocked). */
    var isAside: (String) -> Boolean = { false }

    /** Waits out a moment without a link. */
    var patience: suspend () -> Unit = {}

    /** One that was scheduled becomes a message with its first report. */
    var onReport: suspend (clientId: String) -> Unit = {}

    /** The user is looking at this conversation, and something came. */
    var onSeen: (Long) -> Unit = {}

    /** The conversation that the user is looking at. */
    @Volatile
    var reading: Long? = null

    private val inFlight = HashSet<Long>()
    private var catchingUp: Job? = null
    private var pullingMms: Job? = null
    private val loadingOlder = HashSet<Long>()

    /** On every new active session. */
    fun connected(session: Long) {
        scope.launch { resend() }
        if (catchingUp?.isActive != true) catchingUp = scope.launch { catchUp() }
        val before = pullingMms
        before?.cancel()
        pullingMms = scope.launch {
            before?.join()
            pullMms(session)
        }
    }

    fun reset() {
        catchingUp?.cancel()
        pullingMms?.cancel()
    }

    // ------------------------------------------------------------ live

    /** Throws when it could not be stored: then it must not be acknowledged. */
    suspend fun ingest(received: SmsReceived) {
        val sms = PhoneSms.of(received.message)
        val result = store.receive(sms, reading, isAside(sms.address))
        if (result is MessageStore.Received.Announce) {
            if (!store.isMuted(result.notice.thread)) announcer.message(result.notice)
            store.markAnnounced(result.notice.message)
        }
        seen((result as? MessageStore.Received.Announce)?.notice?.thread ?: (result as? MessageStore.Received.Known)?.thread)
    }

    private fun seen(thread: Long?) {
        if (thread != null && thread == reading) onSeen(thread)
    }

    suspend fun ingest(report: SmsStatus) {
        val status = when (report.state) {
            SmsStatus.State.QUEUED -> MessageStatus.SENDING
            SmsStatus.State.SENT -> MessageStatus.SENT
            SmsStatus.State.DELIVERED -> MessageStatus.DELIVERED
            SmsStatus.State.FAILED -> MessageStatus.FAILED
            else -> return
        }
        onReport(report.clientMessageId)
        if (store.applyStatus(report.clientMessageId, report.messageId, status) == null) return
        if (status == MessageStatus.FAILED) store.outgoing(report.clientMessageId)?.let { announcer.notSent(it, unconfirmed = false) }
    }

    suspend fun ingest(page: MmsPage) {
        val list = page.messagesList.take(200).mapNotNull(PhoneMms::of)
        val asides = list.filter { !it.group && !it.outgoing }.map { it.sender }.toSet().filterTo(HashSet()) { isAside(it) }
        apply(store.addMms(list, isNews = true, reading = reading, asides = asides))
    }

    private suspend fun apply(result: MessageStore.MmsResult) {
        for (notice in result.notices) {
            if (!store.isMuted(notice.thread)) announcer.message(notice)
            store.markAnnounced(notice.message)
        }
        result.changed.forEach(::seen)
    }

    // ------------------------------------------------------------ history

    /** The newest messages, until what was synced before. The first time only a part; conversations load more. */
    private suspend fun catchUp() {
        val through = db.number(THROUGH)
        var before = 0L
        var newest = 0L
        try {
            for (i in 0 until if (through == null) FIRST_PAGES else MOST_PAGES) {
                val page = history(0, before)
                val messages = page.messagesList.map(PhoneSms::of)
                store.addHistory(messages)
                val oldest = messages.minOfOrNull { it.dateMs } ?: break
                if (before != 0L && oldest >= before) break
                newest = maxOf(newest, messages.maxOf { it.dateMs })
                before = oldest
                if (!page.hasMore || oldest <= (through ?: 0)) break
            }
            db.setNumber(THROUGH, maxOf(newest, through ?: 0))
        } catch (_: LinkFailure) {
            // The next connection continues.
        }
    }

    /** Older messages of one conversation from the phone. True if there may be more. */
    suspend fun loadOlder(thread: Long): Boolean = scope.here {
        if (!loadingOlder.add(thread)) return@here true
        try {
            val (phoneThread, before) = store.historyPosition(thread) ?: return@here false
            val page = history(phoneThread, before)
            val result = store.addHistory(page.messagesList.map(PhoneSms::of))
            val more = page.hasMore && result.added > 0
            if (!more) store.markComplete(thread)
            more
        } catch (_: LinkFailure) {
            true
        } finally {
            loadingOlder -= thread
        }
    }

    private suspend fun history(thread: Long, beforeMs: Long): SmsHistoryPage {
        val reply = link.request(Envelope.newBuilder().setSmsHistoryRequest(SmsHistoryRequest.newBuilder().setThreadId(thread).setBeforeDateMs(beforeMs).setLimit(PAGE)))
        if (!reply.hasSmsHistoryPage()) throw LinkFailure(LinkFailure.Kind.REMOTE)
        return reply.smsHistoryPage
    }

    private suspend fun pullMms(session: Long) {
        val synced = db.number(MMS_THROUGH)
        val since = maxOf(0, (synced ?: 0) - OVERLAP_MS)
        var before = 0L
        var newest = synced ?: 0
        var count = 0
        try {
            for (i in 0 until MOST_MMS_PAGES) {
                val limit = if (synced == null) FIRST_MMS else MMS
                val reply = link.requestOn(session, Envelope.newBuilder().setMmsSyncRequest(MmsSyncRequest.newBuilder().setSinceDateMs(since).setBeforeDateMs(before).setLimit(limit)), 30_000)
                if (!reply.hasMmsPage()) return
                val list = reply.mmsPage.messagesList.mapNotNull(PhoneMms::of)
                apply(store.addMms(list, isNews = false, reading = null))
                count += list.size
                newest = maxOf(newest, list.maxOfOrNull { it.dateMs } ?: 0)
                val oldest = list.minOfOrNull { it.dateMs } ?: break
                if (!reply.mmsPage.hasMore || (before != 0L && oldest >= before)) break
                // The first time only the newest.
                if (synced == null && count >= FIRST_MMS) break
                before = oldest
            }
            db.setNumber(MMS_THROUGH, newest)
        } catch (_: LinkFailure) {
            // Not known there, not allowed, or the connection is gone: the next one asks.
        }
    }

    // ------------------------------------------------------------ sending

    /** Stores the message and hands it to the phone. */
    suspend fun send(text: String, thread: Long, subscription: Int): SendOutcome = scope.here {
        val id = store.addOutgoing(text, thread, subscription, now()) ?: return@here SendOutcome.NOT_SENT
        transmit(id)
    }

    /** One that failed, after the user's touch. */
    suspend fun retry(message: Long): SendOutcome = scope.here { transmit(store.copyForRetry(message, now()) ?: message) }

    /** A text that the phone was asked to send with something else (RejectCall): like any other from here on. Null: there is nobody to send it to. */
    suspend fun begin(text: String, thread: Long, subscription: Int): OutgoingJob? = scope.here {
        val id = store.addOutgoing(text, thread, subscription, now()) ?: return@here null
        if (inFlight.add(id)) store.beginAttempt(id, now()) else null
    }

    /** How that ended. ACCEPTED: if the phone says nothing of it, it is offered as an ordinary one; each id is sent once, so that is safe. */
    suspend fun end(job: OutgoingJob, outcome: SendOutcome) = scope.here {
        inFlight -= job.message
        when (outcome) {
            SendOutcome.NOT_SENT -> fail(job.message, job.clientId, unconfirmed = false)
            SendOutcome.UNKNOWN -> expectConfirmation(job.message, job.clientId)
            SendOutcome.ACCEPTED -> if (!store.isAccepted(job.message)) transmit(job.message)
            SendOutcome.NONE -> Unit
        }
    }

    private suspend fun transmit(id: Long): SendOutcome {
        if (!inFlight.add(id)) return SendOutcome.NONE
        try {
            val job = store.beginAttempt(id, now()) ?: return SendOutcome.NONE
            patience()
            val sms = SendSms.newBuilder().setAddress(job.address).setBody(job.text).setSubscriptionId(job.subscription).setClientMessageId(job.clientId)
            return try {
                link.request(Envelope.newBuilder().setSendSms(sms))
                store.markAccepted(id, job.clientId)
                SendOutcome.ACCEPTED
            } catch (e: LinkFailure) {
                if (e.mayHaveHappened) {
                    expectConfirmation(id, job.clientId)
                    SendOutcome.UNKNOWN
                } else {
                    // Refused before anything was sent, or not handed over at all.
                    fail(id, job.clientId, unconfirmed = false)
                    SendOutcome.NOT_SENT
                }
            }
        } finally {
            inFlight -= id
        }
    }

    private fun expectConfirmation(id: Long, clientId: String) {
        scope.launch {
            delay(timing.confirmationMs)
            if (id !in inFlight) fail(id, clientId, unconfirmed = true)
        }
    }

    private suspend fun fail(id: Long, clientId: String, unconfirmed: Boolean) {
        if (store.markFailed(id, clientId, unconfirmed) == null) return
        store.outgoing(clientId)?.let { announcer.notSent(it, unconfirmed) }
    }

    /** Offers messages without an answer again, with the same id: the phone sends each id at most once. */
    private suspend fun resend() {
        for (m in store.interrupted()) {
            if (m.id in inFlight) continue
            if (now() - m.attemptedMs > timing.resendWindowMs) fail(m.id, m.clientId, unconfirmed = true) else transmit(m.id)
        }
    }

    private companion object {
        const val THROUGH = "smsThrough"
        const val MMS_THROUGH = "mmsThrough"

        /** Small: a record over Bluetooth is limited to 64 KiB. */
        const val PAGE = 16
        const val FIRST_PAGES = 12

        /** A bound against a phone that never ends; 8000 messages while away. */
        const val MOST_PAGES = 500
        const val FIRST_MMS = 100
        const val MMS = 50
        const val MOST_MMS_PAGES = 400

        /** The row may have come later than its date. */
        const val OVERLAP_MS = 600_000L
    }
}
