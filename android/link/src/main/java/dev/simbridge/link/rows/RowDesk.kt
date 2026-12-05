package dev.simbridge.link.rows

import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.DeleteRows
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.protocol.v1.RowKind
import dev.simbridge.protocol.v1.RowRef
import dev.simbridge.protocol.v1.RowsCheck
import dev.simbridge.protocol.v1.RowsChecked
import dev.simbridge.protocol.v1.RowsDeleted
import dev.simbridge.protocol.v1.RowsRequest
import dev.simbridge.protocol.v1.RowsState
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * What was read or deleted on this phone, and reading and deleting from an iPhone (`rows.md`). Keeps no rows: the iPhone asks about those that it
 * has. Nothing here is logged. Not thread-safe: use from one thread, not the hub's, because looking through all messages can take long.
 */
internal class RowDesk(
    private val stores: Map<RowKind, RowStore>,
    private val port: () -> RowsPort?,
    private val mayEditContacts: () -> Boolean,
    file: AtomicTextFile,
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) {
    /** All rows up to [throughId]. */
    private class Look(val throughId: Long, val rows: Long, val unread: Long, val count: Int)

    private val memory = WishMemory(file)
    private val deletes = RateLimit(clock, DELETES, MINUTE_MS)
    private val active = HashMap<String, ControlSession>()

    /** What each session was told of each kind, and how the rows were then. */
    private val told = HashMap<ControlSession, HashMap<RowKind, Look>>()
    private val access = HashMap<ControlSession, PhoneAccess>()
    private val waiting = HashSet<RowKind>()
    private val hintedMs = HashMap<RowKind, Long>()

    fun onRequest(request: LinkRequest) {
        val envelope = request.envelope
        try {
            when (envelope.payloadCase) {
                Envelope.PayloadCase.PHONE_ACCESS_REQUEST -> answerAccess(request)
                Envelope.PayloadCase.ROWS_REQUEST -> state(request, envelope.rowsRequest)
                Envelope.PayloadCase.ROWS_CHECK -> check(request, envelope.rowsCheck)
                Envelope.PayloadCase.DELETE_ROWS -> delete(request, envelope.deleteRows)
                Envelope.PayloadCase.MARK_THREAD_READ -> markRead(request, envelope.markThreadRead)
                else -> request.error(ProtoError.Code.UNSUPPORTED)
            }
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
    }

    // ------------------------------------------------------------ whether it is allowed

    private fun access(): PhoneAccess {
        val port = port()
        return PhoneAccess.newBuilder().setMessages(port?.messages ?: PhoneAccess.State.OFF).setCalls(port?.calls ?: PhoneAccess.State.OFF)
            .setContacts(mayEditContacts()).build()
    }

    private fun answerAccess(request: LinkRequest) {
        val now = access()
        request.reply(Envelope.newBuilder().setPhoneAccess(now))
        if (request.session.isOpen) access[request.session] = now
    }

    /** A switch, the helper or a permission may be another one. */
    fun onAccessChanged() {
        if (access.isEmpty()) return
        val now = access()
        for (session in active.values) {
            if (access.getOrDefault(session, now) == now) continue
            access[session] = now
            session.send(Envelope.newBuilder().setPhoneAccess(now))
        }
    }

    private fun allowed(kind: RowKind): Boolean = (if (kind == RowKind.ROW_KIND_CALL) port()?.calls else port()?.messages) == PhoneAccess.State.ON

    // ------------------------------------------------------------ what was read or deleted here

    private fun look(store: RowStore, throughId: Long = Long.MAX_VALUE): Look {
        val rows = RowStamp()
        val unread = RowStamp()
        var last = 0L
        store.each { r ->
            if (r.id > throughId) return@each
            rows.add(r.id, r.dateMs)
            if (r.received && !r.read) unread.add(r.id, r.dateMs)
            last = maxOf(last, r.id)
        }
        return Look(last, rows.value, unread.value, rows.rows)
    }

    private fun state(request: LinkRequest, wish: RowsRequest) {
        val store = stores[wish.kind] ?: return no(request, ProtoError.Code.INVALID_ARGUMENT)
        val now = look(store)
        if (now.count == 0 && !store.mayBeEmpty) return no(request, ProtoError.Code.BUSY)
        val same = wish.stamp != 0L && wish.stamp == (if (wish.throughId == now.throughId) now else look(store, wish.throughId)).rows
        request.reply(Envelope.newBuilder().setRowsState(RowsState.newBuilder().setKind(wish.kind).setSame(same).setThroughId(now.throughId).setStamp(now.rows)))
        if (request.session.isOpen) told.getOrPut(request.session) { HashMap() }[wish.kind] = now
    }

    private fun check(request: LinkRequest, wish: RowsCheck) {
        val store = stores[wish.kind] ?: return no(request, ProtoError.Code.INVALID_ARGUMENT)
        val n = wish.idsCount
        if (n !in 1..MAX_CHECK || wish.datesMsCount != n || (1 until n).any { wish.getIds(it) < wish.getIds(it - 1) }) return no(request, ProtoError.Code.INVALID_ARGUMENT)
        val there = store.find(wish.idsList.distinct()).associateBy { it.id }
        if (there.isEmpty() && !store.mayBeEmpty && look(store).count == 0) return no(request, ProtoError.Code.BUSY)
        val oldestMs = oldest(store)
        val answer = RowsChecked.newBuilder().setKind(wish.kind).setCount(n)
        for (i in 0 until n) {
            val row = there[wish.getIds(i)]?.takeIf { RowRules.same(it, wish.getIds(i), wish.getDatesMs(i)) }
            if (row == null) {
                if (oldestMs == null || wish.getDatesMs(i) >= oldestMs) answer.addGone(i)
            } else if (row.received && row.read) {
                answer.addRead(i)
            }
        }
        request.reply(Envelope.newBuilder().setRowsChecked(answer))
    }

    /** What is older may have been dropped by Android itself. Null: nothing is. */
    private fun oldest(store: RowStore): Long? {
        if (store.dropsFrom == Int.MAX_VALUE) return null
        var count = 0
        var oldest = Long.MAX_VALUE
        store.each {
            count++
            oldest = minOf(oldest, it.dateMs)
        }
        return if (count >= store.dropsFrom) oldest else null
    }

    /** Rows of this kind may have changed. Android says so several times for one change. */
    fun onChanged(kind: RowKind) {
        if (told.values.none { kind in it } || !waiting.add(kind)) return
        val quiet = hintedMs[kind]?.let { it + GAP_MS - clock.nowMs() } ?: 0
        later(maxOf(SETTLE_MS, quiet)) {
            waiting -= kind
            hint(kind)
        }
    }

    private fun hint(kind: RowKind) {
        val store = stores[kind] ?: return
        val sessions = active.values.filter { told[it]?.containsKey(kind) == true }
        if (sessions.isEmpty()) return
        hintedMs[kind] = clock.nowMs()
        for ((throughId, some) in sessions.groupBy { told.getValue(it).getValue(kind).throughId }) {
            val now = try {
                look(store, throughId)
            } catch (_: SecurityException) {
                return // the iPhone learns it from its next question
            }
            for (session in some) {
                val before = told.getValue(session).getValue(kind)
                if (before.rows == now.rows && before.unread == now.unread) continue
                // Up to the same id, also when the last row went.
                told.getValue(session)[kind] = Look(throughId, now.rows, now.unread, now.count)
                session.send(Envelope.newBuilder().setRowsState(RowsState.newBuilder().setKind(kind)))
            }
        }
    }

    // ------------------------------------------------------------ from the iPhone

    private fun markRead(request: LinkRequest, wish: MarkThreadRead) {
        val bounds = buildList {
            if (wish.hasSms()) add(RowKind.ROW_KIND_SMS to wish.sms)
            if (wish.hasMms()) add(RowKind.ROW_KIND_MMS to wish.mms)
        }
        if (wish.threadId <= 0 || bounds.isEmpty() || !bounds.all { named(it.second) }) return no(request, ProtoError.Code.INVALID_ARGUMENT)
        if (!allowed(RowKind.ROW_KIND_SMS)) return no(request, ProtoError.Code.PERMISSION_DENIED)
        var refused = false
        for ((kind, ref) in bounds) {
            val store = stores[kind] ?: continue
            val bound = Bound(ref.id, ref.dateMs)
            if (store.unreadUpTo(wish.threadId, bound) == 0) continue
            store.markRead(wish.threadId, bound)
            if (store.unreadUpTo(wish.threadId, bound) > 0) refused = true
        }
        if (refused) no(request, ProtoError.Code.PERMISSION_DENIED) else request.reply(Envelope.newBuilder().setAck(Ack.getDefaultInstance()))
    }

    private fun named(ref: RowRef) = ref.id > 0 && ref.dateMs > 0

    private fun delete(request: LinkRequest, wish: DeleteRows) {
        val store = stores[wish.kind] ?: return no(request, ProtoError.Code.INVALID_ARGUMENT)
        val whole = wish.andOlder
        val valid = CLIENT_ID.matches(wish.clientId) && wish.rowsCount in 1..MAX_ROWS && wish.rowsList.all(::named) &&
            (!whole || (wish.rowsCount == 1 && (wish.kind == RowKind.ROW_KIND_CALL || wish.threadId > 0)))
        if (!valid) return no(request, ProtoError.Code.INVALID_ARGUMENT)
        if (!allowed(wish.kind)) return no(request, ProtoError.Code.PERMISSION_DENIED)
        val peer = peerTag(request.session.peerStaticKey)
        val known = memory.knows(peer, wish.clientId)
        if (!known && !deletes.take(peer)) return no(request, ProtoError.Code.BUSY)
        when (val kept = if (whole) deleteWhole(store, wish, peer, known) else deleteSome(store, wish, peer)) {
            null -> no(request, ProtoError.Code.NOT_FOUND)
            REFUSED -> no(request, ProtoError.Code.PERMISSION_DENIED)
            else -> request.reply(Envelope.newBuilder().setRowsDeleted(RowsDeleted.newBuilder().addAllKept(kept)))
        }
    }

    private fun isIt(store: RowStore, row: Row, ref: RowRef) =
        RowRules.same(row, ref.id, ref.dateMs) && (!store.hasAddress || RowRules.sameAddress(row.address.orEmpty(), ref.address))

    private fun deleteSome(store: RowStore, wish: DeleteRows, peer: String): List<Long> {
        val refs = wish.rowsList.associateBy { it.id }
        val (mine, others) = store.find(refs.keys.toList()).partition { isIt(store, it, refs.getValue(it.id)) }
        if (mine.isEmpty()) return others.map { it.id }
        memory.add(peer, wish.clientId)
        store.delete(mine)
        val left = store.find(mine.map { it.id }).filter { now -> mine.any { it.id == now.id && it.dateMs == now.dateMs } }
        return if (left.size == mine.size) REFUSED else (others + left).map { it.id }
    }

    /** Null: the newest row that the iPhone knows is not there. */
    private fun deleteWhole(store: RowStore, wish: DeleteRows, peer: String, known: Boolean): List<Long>? {
        val ref = wish.rowsList.single()
        val thread = if (wish.kind == RowKind.ROW_KIND_CALL) 0 else wish.threadId
        val newest = store.find(listOf(ref.id)).firstOrNull { isIt(store, it, ref) && (thread == 0L || it.threadId == thread) }
        if (newest == null && !known) return null
        // A sent message may have been dated again: its own date counts too.
        val bound = Bound(ref.id, maxOf(ref.dateMs, newest?.dateMs ?: 0))
        val before = store.upTo(thread, bound, MAX_ROWS)
        if (before.isEmpty()) return emptyList()
        memory.add(peer, wish.clientId)
        store.deleteUpTo(thread, bound)
        val left = store.upTo(thread, bound, MAX_ROWS)
        return if (left == before) REFUSED else left
    }

    private fun no(request: LinkRequest, code: ProtoError.Code) {
        request.error(code)
    }

    // ------------------------------------------------------------ iPhones

    /** Between two sessions nothing is lost: the iPhone asks on the new one. */
    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    fun onClosed(session: ControlSession) {
        active.values.remove(session)
        told.remove(session)
        access.remove(session)
    }

    /** The phone was paired again, or unpaired. */
    fun forget(peerStaticKey: ByteArray) = memory.forget(peerTag(peerStaticKey))

    companion object {
        const val MAX_CHECK = 400
        const val MAX_ROWS = 100
        const val DELETES = 60
        const val SETTLE_MS = 1_500L
        const val GAP_MS = 5_000L
        private const val MINUTE_MS = 60_000L
        private val CLIENT_ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Android changed nothing. No row has such an id. */
        private val REFUSED = listOf(-1L)
    }
}
