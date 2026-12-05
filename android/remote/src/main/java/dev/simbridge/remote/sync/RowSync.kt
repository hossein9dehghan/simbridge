package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.DeleteRows
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.protocol.v1.PhoneAccessRequest
import dev.simbridge.protocol.v1.RowRef
import dev.simbridge.protocol.v1.RowsCheck
import dev.simbridge.protocol.v1.RowsChecked
import dev.simbridge.protocol.v1.RowsRequest
import dev.simbridge.protocol.v1.RowsState
import dev.simbridge.protocol.v1.RowKind as ProtoKind
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.CallStore
import dev.simbridge.remote.store.KnownRow
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.ReadBound
import dev.simbridge.remote.store.RowDeletion
import dev.simbridge.remote.store.RowId
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readMany
import dev.simbridge.remote.store.readText
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Reading and deleting on both phones (rows.md): what was read or deleted on the SIM phone is so here, and what the user reads or deletes here is so there, where
 * that is allowed. Nothing is deleted here for an answer that is not whole. On [scope]'s single thread.
 */
class RowSync(
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    private val db: PhoneDb,
    private val messages: MessageStore,
    private val calls: CallStore,
    private val timing: Timing = Timing(),
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    class Timing(
        /** Much at once is deleted only if the phone says it again after this time. */
        val doubtMs: Long = 60_000,
        val requestMs: Long = 30_000,
        /** After new rows came, until the phone is asked about them too. */
        val settleMs: Long = 2_000,
    )

    enum class Allowed {
        UNKNOWN, OFF,

        /** Switched on there, and Android's permission is missing. */
        NOT_YET, ON,
    }

    /** [needsUpdate]: the SIM phone's app does not know it yet. [contacts]: they may be edited; null: not known. */
    data class State(val messages: Allowed = Allowed.UNKNOWN, val calls: Allowed = Allowed.UNKNOWN, val contacts: Boolean? = null, val needsUpdate: Boolean = false)

    /** What a deletion on both phones came to. */
    sealed interface Outcome {
        data object Done : Outcome

        /** So many are still on the SIM phone, and here. */
        data class Kept(val count: Int) : Outcome

        /** The answer got lost with the connection: it is asked again. */
        data object Pending : Outcome
        data object NotConnected : Outcome
        data object NotAllowed : Outcome
        data object Changed : Outcome
        data object Busy : Outcome
        data object Failed : Outcome
    }

    var announcer: Announcer = Announcer.None
    var patience: suspend () -> Unit = {}

    /** Files of MMS that belong to nothing any more ([dev.simbridge.remote.store.MmsContent.key]). */
    var onFilesGone: (List<String>) -> Unit = {}

    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states

    /** What waits for the phone's word: ids of messages, and of calls. */
    private val waiting = MutableStateFlow(emptyList<RowDeletion>())
    val deleting: StateFlow<List<RowDeletion>> get() = waiting

    private class Doubt(val rows: Set<RowId>, val at: Long)

    private val tasks = HashMap<RowKind, Job>()
    private val again = HashSet<RowKind>()
    private val doubts = HashMap<RowKind, Doubt>()
    private val rechecks = HashMap<RowKind, Job>()
    private val arriving = HashMap<RowKind, Job>()
    private val marks = LinkedHashMap<Long, ReadBound>()
    private val told = HashMap<Long, ReadBound>()
    private var marking: Job? = null
    private var loaded = false
    private var resending = false
    private var session = 0L

    private fun load() {
        if (loaded) return
        loaded = true
        db.value(MARKS)?.let { unpack(it) { readMany { readLong() to readBound() } } }?.forEach { (thread, bound) -> marks.putIfAbsent(thread, bound) }
        db.value(DELETIONS)?.let { unpack(it) { readMany { readDeletion() } } }?.let { saved -> waiting.value = saved + waiting.value }
    }

    /** On every new active session. */
    fun connected() {
        // Asked for again whatever it was: the phone may have been told otherwise meanwhile.
        told.clear()
        scope.launch {
            load()
            ask()
            if (states.value.needsUpdate) return@launch
            flushMarks()
            resend()
            RowKind.entries.forEach(::check)
        }
    }

    fun reset() {
        tasks.values.forEach { it.cancel() }
        rechecks.values.forEach { it.cancel() }
        arriving.values.forEach { it.cancel() }
        tasks.clear()
        rechecks.clear()
        again.clear()
        doubts.clear()
        marks.clear()
        told.clear()
        waiting.value = emptyList()
        states.value = State()
        loaded = true
    }

    // ------------------------------------------------------------ whether it is allowed

    suspend fun ask() {
        try {
            val reply = link.request(Envelope.newBuilder().setPhoneAccessRequest(PhoneAccessRequest.getDefaultInstance()))
            if (reply.hasPhoneAccess()) apply(reply.phoneAccess)
        } catch (e: LinkFailure) {
            if (e.isRemote(ProtoError.Code.UNSUPPORTED)) states.value = states.value.copy(needsUpdate = true)
        }
    }

    fun receive(access: PhoneAccess, session: Long) {
        if (session < this.session) return
        this.session = session
        apply(access)
        flushMarks()
    }

    private fun apply(access: PhoneAccess) {
        fun of(state: PhoneAccess.State) = when (state) {
            PhoneAccess.State.ON -> Allowed.ON
            PhoneAccess.State.NOT_YET -> Allowed.NOT_YET
            else -> Allowed.OFF
        }
        states.value = State(of(access.messages), of(access.calls), access.contacts)
    }

    // ------------------------------------------------------------ read or deleted on the SIM phone

    /** The phone says that there is something to ask about. */
    fun receive(state: RowsState) {
        kind(state.kind)?.let(::check)
    }

    /**
     * New rows came. The phone hints only at what it was asked about last, so without a question it would never say that one of these was read or deleted
     * there, until the next session.
     */
    fun arrived(kind: RowKind) {
        if (states.value.needsUpdate || arriving[kind]?.isActive == true) return
        arriving[kind] = scope.launch {
            delay(timing.settleMs)
            check(kind)
        }
    }

    /** One at a time for each kind; what comes meanwhile leads to one more. */
    private fun check(kind: RowKind) {
        if (tasks[kind]?.isActive == true) {
            again += kind
            return
        }
        tasks[kind] = scope.launch {
            do {
                again -= kind
                checkNow(kind)
            } while (kind in again)
        }
    }

    private fun known(kind: RowKind) = if (kind == RowKind.CALL) calls.knownRows() else messages.knownRows(kind)

    private suspend fun checkNow(kind: RowKind) {
        val saved = db.value(PROGRESS + kind)?.let { unpack(it) { readLong() to readLong() } }
        val state = try {
            val reply = link.request(
                Envelope.newBuilder().setRowsRequest(RowsRequest.newBuilder().setKind(proto(kind)).setThroughId(saved?.first ?: 0).setStamp(saved?.second ?: 0)), timing.requestMs,
            )
            if (!reply.hasRowsState() || kind(reply.rowsState.kind) != kind) return
            reply.rowsState
        } catch (_: LinkFailure) {
            return
        }
        if (state.same || checkAll(kind)) db.setValue(PROGRESS + kind, pack {
            writeLong(state.throughId)
            writeLong(state.stamp)
        })
        checkUnread(kind)
    }

    /** True when the phone said of every row whether it is there, and what is gone went here. */
    private suspend fun checkAll(kind: RowKind): Boolean {
        val rows = known(kind)
        val gone = ArrayList<KnownRow>()
        for (part in rows.chunked(CHECK_PART)) {
            val answer = asked(kind, part) ?: return false
            answer.first.mapTo(gone) { part[it] }
        }
        if (gone.size > MANY && gone.size * 2 > rows.size) {
            val refs = gone.map { it.ref }.toSet()
            val before = doubts[kind]
            // Only what was gone both times.
            if (before == null || !before.rows.containsAll(refs) || nowMs() - before.at < timing.doubtMs) {
                doubt(kind, refs)
                return false
            }
        }
        doubts.remove(kind)
        if (gone.isNotEmpty()) remove(kind, gone.map { it.local })
        return true
    }

    private fun doubt(kind: RowKind, refs: Set<RowId>) {
        // The first time counts.
        if (doubts[kind]?.rows?.containsAll(refs) != true) doubts[kind] = Doubt(refs, nowMs())
        rechecks[kind]?.cancel()
        rechecks[kind] = scope.launch {
            delay(timing.doubtMs + 50)
            check(kind)
        }
    }

    private suspend fun checkUnread(kind: RowKind) {
        if (kind == RowKind.CALL) return
        val read = ArrayList<Long>()
        for (part in messages.unreadRows(kind).chunked(CHECK_PART)) {
            val answer = asked(kind, part) ?: break
            answer.second.mapTo(read) { part[it].local }
        }
        if (read.isEmpty()) return
        if (messages.markMessagesRead(read).isNotEmpty()) announcer.clear(kind, read)
    }

    /** The places of what is gone, and of what is read. Null when the answer cannot be used. */
    private suspend fun asked(kind: RowKind, rows: List<KnownRow>): Pair<List<Int>, List<Int>>? = try {
        val check = RowsCheck.newBuilder().setKind(proto(kind)).addAllIds(rows.map { it.ref.id }).addAllDatesMs(rows.map { it.ref.dateMs })
        link.request(Envelope.newBuilder().setRowsCheck(check), timing.requestMs).takeIf { it.hasRowsChecked() }?.let { places(it.rowsChecked, kind, rows.size) }
    } catch (_: LinkFailure) {
        null
    }

    private suspend fun remove(kind: RowKind, locals: List<Long>, whole: Long? = null) {
        if (kind == RowKind.CALL) calls.remove(locals) else onFilesGone(messages.remove(locals, whole).files)
        announcer.clear(kind, locals)
    }

    // ------------------------------------------------------------ read here

    /** The SIM phone tells the other devices what is read here, also when it may not mark it read itself (several.md). */
    @Volatile var relays = false

    /** The user has seen a conversation that far. The phone is told as soon as it can be. */
    suspend fun seen(thread: Long, bound: ReadBound?) = scope.here {
        val allowed = states.value.messages
        if ((allowed != Allowed.ON && allowed != Allowed.UNKNOWN && !relays) || states.value.needsUpdate || bound == null) return@here
        load()
        if (bound == told[thread] || bound == marks[thread]) return@here
        marks[thread] = bound
        saveMarks()
        flushMarks()
    }

    private fun saveMarks() = db.setValue(MARKS, pack {
        writeInt(marks.size)
        marks.forEach { (thread, bound) ->
            writeLong(thread)
            writeBound(bound)
        }
    })

    private fun flushMarks() {
        if (marking?.isActive == true || marks.isEmpty() || states.value.messages == Allowed.UNKNOWN) return
        marking = scope.launch { sendMarks() }
    }

    private suspend fun sendMarks() {
        if (states.value.messages != Allowed.ON && !relays) {
            // Read here stays here.
            marks.clear()
            return saveMarks()
        }
        patience()
        while (marks.isNotEmpty()) {
            val (thread, bound) = marks.entries.first()
            val mark = MarkThreadRead.newBuilder().setThreadId(bound.phoneThread)
            bound.sms?.let { mark.setSms(ref(it)) }
            bound.mms?.let { mark.setMms(ref(it)) }
            try {
                link.request(Envelope.newBuilder().setMarkThreadRead(mark))
            } catch (e: LinkFailure) {
                // Refused: the next look at it is another wish. Everything else: the next connection.
                if (e.kind != LinkFailure.Kind.REMOTE) return
            }
            told[thread] = bound
            if (marks[thread] == bound) marks.remove(thread)
            saveMarks()
        }
    }

    // ------------------------------------------------------------ deleted here

    /** Messages on both phones, after the user's yes. The phone first; here only what it has deleted. */
    suspend fun deleteMessages(ids: List<Long>): Outcome = scope.here { messages.deletions(ids).let { (there, here) -> delete(there, here, RowKind.SMS) } }

    suspend fun deleteConversation(thread: Long): Outcome = scope.here {
        val (there, here) = messages.deletionsOfConversation(thread)
        if (there.isEmpty()) {
            onFilesGone(messages.deleteConversation(thread).files)
            return@here Outcome.Done
        }
        delete(there, here, RowKind.SMS, thread)
    }

    /** Null: all of them. */
    suspend fun deleteCalls(ids: List<Long>?): Outcome = scope.here {
        val (there, here) = if (ids == null) calls.deletionOfAll() else calls.deletions(ids)
        delete(there, here, RowKind.CALL)
    }

    private suspend fun delete(wishes: List<RowDeletion>, here: List<Long>, kind: RowKind, whole: Long? = null): Outcome {
        load()
        patience()
        var kept = 0
        for (wish in wishes) {
            waiting.value += wish
            // Before it is sent: an answer that gets lost must not be forgotten.
            saveDeletions()
            when (val outcome = send(wish)) {
                Outcome.Done -> Unit
                is Outcome.Kept -> kept += outcome.count
                else -> return outcome
            }
        }
        if (here.isNotEmpty()) remove(kind, here, whole)
        return if (kept == 0) Outcome.Done else Outcome.Kept(kept)
    }

    private suspend fun send(wish: RowDeletion): Outcome {
        val request = DeleteRows.newBuilder().setClientId(wish.id).setKind(proto(wish.kind)).addAllRows(wish.rows.map(::ref)).setAndOlder(wish.andOlder).setThreadId(wish.phoneThread)
        val outcome = try {
            val reply = link.request(Envelope.newBuilder().setDeleteRows(request), timing.requestMs)
            if (!reply.hasRowsDeleted()) throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.UNSUPPORTED)
            val left = reply.rowsDeleted.keptList.toSet()
            val gone = when {
                left.isEmpty() -> wish.locals
                // Not all of what stays may be named: the check finds out.
                wish.andOlder -> emptyList<Long>().also { check(wish.kind) }
                else -> (if (wish.kind == RowKind.CALL) calls.withPhoneIds(wish.locals, left) else messages.withPhoneIds(wish.locals, wish.kind, left)).let { still -> wish.locals.filter { it !in still } }
            }
            if (gone.isNotEmpty()) remove(wish.kind, gone, wish.thread.takeIf { left.isEmpty() })
            if (left.isEmpty()) Outcome.Done else Outcome.Kept(left.size)
        } catch (e: LinkFailure) {
            when (e.kind) {
                // Kept, and sent again with the same id.
                LinkFailure.Kind.CONNECTION_LOST, LinkFailure.Kind.TIMED_OUT -> return Outcome.Pending
                LinkFailure.Kind.NOT_CONNECTED -> Outcome.NotConnected
                LinkFailure.Kind.REMOTE -> when (e.code) {
                    ProtoError.Code.PERMISSION_DENIED -> Outcome.NotAllowed
                    ProtoError.Code.NOT_FOUND -> Outcome.Changed.also { check(wish.kind) }
                    ProtoError.Code.BUSY -> Outcome.Busy
                    else -> Outcome.Failed
                }
                else -> Outcome.Failed
            }
        }
        waiting.value = waiting.value.filter { it.id != wish.id }
        saveDeletions()
        return outcome
    }

    /** Answers that got lost. */
    private suspend fun resend() {
        if (resending) return
        resending = true
        try {
            for (wish in waiting.value) if (send(wish) == Outcome.Pending) return
        } finally {
            resending = false
        }
    }

    private fun saveDeletions() = db.setValue(DELETIONS, pack {
        writeInt(waiting.value.size)
        waiting.value.forEach { writeDeletion(it) }
    })

    companion object {
        const val CHECK_PART = 400

        /** More than so many, and more than half, are much at once. */
        const val MANY = 20
        private const val MARKS = "readMarks"
        private const val DELETIONS = "rowDeletions"
        private const val PROGRESS = "rows."

        fun places(answer: RowsChecked, kind: RowKind, count: Int): Pair<List<Int>, List<Int>>? {
            fun whole(places: List<Int>) = places.all { it in 0 until count } && places.zipWithNext().all { (a, b) -> a < b }
            val gone = answer.goneList
            val read = answer.readList
            return if (kind(answer.kind) == kind && answer.count == count && whole(gone) && whole(read) && gone.intersect(read.toSet()).isEmpty()) gone to read else null
        }

        private fun proto(kind: RowKind) = when (kind) {
            RowKind.SMS -> ProtoKind.ROW_KIND_SMS
            RowKind.MMS -> ProtoKind.ROW_KIND_MMS
            RowKind.CALL -> ProtoKind.ROW_KIND_CALL
        }

        private fun kind(kind: ProtoKind): RowKind? = RowKind.entries.firstOrNull { proto(it) == kind }

        private fun ref(row: RowId): RowRef = RowRef.newBuilder().setId(row.id).setDateMs(row.dateMs).setAddress(row.address).build()

        private fun DataOutputStream.writeRow(row: RowId) {
            writeLong(row.id)
            writeLong(row.dateMs)
            writeText(row.address)
        }

        private fun DataInputStream.readRow() = RowId(readLong(), readLong(), readText())

        private fun DataOutputStream.writeBound(bound: ReadBound) {
            writeLong(bound.phoneThread)
            for (row in listOf(bound.sms, bound.mms)) {
                writeBoolean(row != null)
                row?.let { writeRow(it) }
            }
        }

        private fun DataInputStream.readBound() = ReadBound(readLong(), if (readBoolean()) readRow() else null, if (readBoolean()) readRow() else null)

        private fun DataOutputStream.writeDeletion(d: RowDeletion) {
            writeText(d.id)
            writeText(d.kind.name)
            writeInt(d.rows.size)
            d.rows.forEach { writeRow(it) }
            writeBoolean(d.andOlder)
            writeLong(d.phoneThread)
            writeInt(d.locals.size)
            d.locals.forEach(::writeLong)
            writeLong(d.thread ?: 0)
        }

        private fun DataInputStream.readDeletion() =
            RowDeletion(readText(), RowKind.valueOf(readText()), readMany { readRow() }, readBoolean(), readLong(), readMany { readLong() }, readLong().takeIf { it != 0L })
    }
}
