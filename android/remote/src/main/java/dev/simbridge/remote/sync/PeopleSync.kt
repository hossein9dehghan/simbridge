package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.CallLogPage
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.ContactsPage
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.CallStore
import dev.simbridge.remote.store.ContactStore
import dev.simbridge.remote.store.PhoneCall
import dev.simbridge.remote.store.PhoneDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** What the phone lets this one see. */
enum class Access { UNKNOWN, ALLOWED, DENIED }

/** The call log and the contacts of the phone (sync.md). On [scope]'s single thread. */
class PeopleSync(
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    private val db: PhoneDb,
    private val calls: CallStore,
    private val contacts: ContactStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    var announcer: Announcer = Announcer.None

    /** Calls from them are no news. */
    var isBlocked: (String) -> Boolean = { false }
    private val callState = MutableStateFlow(Access.UNKNOWN)
    private val contactState = MutableStateFlow(Access.UNKNOWN)
    val callAccess: StateFlow<Access> get() = callState
    val contactAccess: StateFlow<Access> get() = contactState

    private var task: Job? = null
    private var session: Long? = null
    private var pulling = false

    /** On every new active session: what was missed; the phone then sends what is new by itself. */
    fun connected(session: Long) {
        if (session == this.session) return
        this.session = session
        val before = task
        before?.cancel()
        task = scope.launch {
            before?.join()
            pullCalls()
            pullContacts(wanted = false)
        }
    }

    fun reset() {
        task?.cancel()
        session = null
        callState.value = Access.UNKNOWN
        contactState.value = Access.UNKNOWN
    }

    // ------------------------------------------------------------ calls

    /** Calls up to here are seen. */
    suspend fun markSeen() = scope.here {
        db.setNumber(SEEN, now())
        calls.markSeen()
    }

    /** The app was looked at until now: calls before are no news. */
    suspend fun opened() = scope.here { db.setNumber(OPENED, now()) }

    private suspend fun pullCalls() {
        val newest = calls.newestMs()
        val since = newest?.let { maxOf(0, it - OVERLAP_MS) } ?: 0
        var limit = if (newest == null) FIRST_LIMIT else LIMIT
        while (true) {
            val page = try {
                val reply = link.request(Envelope.newBuilder().setCallLogSyncRequest(CallLogSyncRequest.newBuilder().setSinceDateMs(since).setLimit(limit)))
                if (!reply.hasCallLogPage()) return
                reply.callLogPage
            } catch (e: LinkFailure) {
                if (e.isRemote(ProtoError.Code.PERMISSION_DENIED)) callState.value = Access.DENIED
                return
            }
            callState.value = Access.ALLOWED
            // History is not news.
            store(page, if (newest == null) null else db.number(SEEN) ?: 0)
            // Older ones are in the window, and a page cannot be continued: a larger one.
            if (newest == null || !page.hasMore || limit >= LARGEST_LIMIT || page.entriesCount == 0) return
            limit = minOf(limit * 3, LARGEST_LIMIT)
        }
    }

    /** Rows that the phone pushes after a call. Throws when they could not be stored. */
    suspend fun ingest(page: CallLogPage) = store(page, db.number(SEEN) ?: 0)

    private suspend fun store(page: CallLogPage, newSince: Long?) {
        val result = calls.add(page.entriesList.take(LARGEST_LIMIT).mapNotNull(PhoneCall::of), newSince)
        val (blocked, missed) = result.newMissed.partition { isBlocked(it.address) }
        if (blocked.isNotEmpty()) calls.markSeen(blocked.map { it.id })
        // sync.md: newer than a day, and newer than the last time the app was looked at.
        val opened = db.number(OPENED) ?: 0
        val due = missed.filter { it.dateMs > opened && now() - it.dateMs < DAY_MS }
        if (due.isNotEmpty()) announcer.missed(due)
    }

    // ------------------------------------------------------------ contacts

    /** What changed, now: somebody waits for it. */
    suspend fun refreshContacts() = scope.here { pullContacts(wanted = true) }

    private suspend fun pullContacts(wanted: Boolean) {
        var progress = contacts.progress()
        val due = wanted || progress.token.isEmpty() || progress.full || progress.finishedAtMs?.let { Math.abs(now() - it) >= DAY_MS } ?: true
        if (!due || pulling) return
        pulling = true
        try {
            var restarted = false
            if (progress.token.isEmpty() && !progress.full) progress = progress.startOver()
            for (i in 0 until MOST_PAGES) {
                val page = try {
                    val reply = link.request(Envelope.newBuilder().setContactsSyncRequest(ContactsSyncRequest.newBuilder().setSinceToken(progress.token)))
                    if (!reply.hasContactsPage()) return
                    reply.contactsPage
                } catch (e: LinkFailure) {
                    if (e.isRemote(ProtoError.Code.INVALID_ARGUMENT) && progress.token.isNotEmpty() && !restarted) {
                        // The phone has forgotten what this token covers.
                        restarted = true
                        progress = progress.startOver()
                        contacts.setProgress(progress)
                        continue
                    }
                    if (e.isRemote(ProtoError.Code.PERMISSION_DENIED)) contactState.value = Access.DENIED
                    return
                }
                contactState.value = Access.ALLOWED
                val last = !page.hasMore
                val before = progress.token
                if (page.nextToken.isNotEmpty()) progress = progress.copy(token = page.nextToken)
                val drops = last && progress.full
                if (last) progress = progress.copy(full = false, finishedAtMs = now())
                contacts.apply(page.contactsList.take(MOST_IN_PAGE), progress, drops)
                // Without a new token the same page would come again.
                if (last || progress.token == before) return
            }
        } finally {
            pulling = false
        }
    }

    /** Changes that the phone pushes. False: there is no token, so they cannot be used, and the phone should wait until it is asked. */
    suspend fun ingest(page: ContactsPage): Boolean {
        var progress = contacts.progress()
        if (progress.token.isEmpty()) return false
        // While a sync runs its own token must not be passed over: what is still to come would be missed.
        val moves = !pulling && !progress.full
        if (moves && page.nextToken.isNotEmpty()) progress = progress.copy(token = page.nextToken)
        if (moves && page.hasMore) progress = progress.copy(finishedAtMs = null)
        contacts.apply(page.contactsList.take(MOST_IN_PAGE), progress, dropsOthers = false)
        if (moves && page.hasMore) scope.launch { pullContacts(wanted = false) }
        return true
    }

    private companion object {
        const val SEEN = "callsSeen"
        const val OPENED = "appOpened"
        const val FIRST_LIMIT = 200
        const val LIMIT = 100
        const val LARGEST_LIMIT = 1000

        /** The date is a call's beginning, so a call may have come into the log after a newer one. */
        const val OVERLAP_MS = 600_000L
        const val DAY_MS = 24 * 3600_000L

        /** A bound against a phone that never ends: 60 contacts in each. */
        const val MOST_PAGES = 2000
        const val MOST_IN_PAGE = 500
    }
}
