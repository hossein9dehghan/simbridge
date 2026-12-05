package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogPage
import dev.simbridge.protocol.v1.Contact
import dev.simbridge.protocol.v1.ContactSaved
import dev.simbridge.protocol.v1.ContactsPage
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.RowsChecked
import dev.simbridge.protocol.v1.RowsDeleted
import dev.simbridge.protocol.v1.RowsState
import dev.simbridge.protocol.v1.ScheduledList
import dev.simbridge.protocol.v1.ScheduledSms
import dev.simbridge.protocol.v1.Sim
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SmsHistoryPage
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.protocol.v1.SmsReceived
import dev.simbridge.protocol.v1.SmsStatus
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.JdbcSql
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.memoryDb
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.RowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The engines against a phone that answers what a test says, in virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineTest {
    private class FakeLink : PhoneLink {
        override val state = MutableStateFlow(RemoteState())
        val asked = ArrayList<Envelope>()

        /** Null: UNSUPPORTED. May throw a [LinkFailure]. */
        var answer: suspend (Envelope) -> Envelope.Builder? = { null }

        override suspend fun request(envelope: Envelope.Builder, timeoutMs: Long): Envelope {
            val e = envelope.build()
            asked += e
            val reply = answer(e) ?: throw remote(ProtoError.Code.UNSUPPORTED)
            return reply.build()
        }

        override suspend fun requestOn(session: Long, envelope: Envelope.Builder, timeoutMs: Long) = request(envelope, timeoutMs)
    }

    private class World(val test: TestScope, val sql: JdbcSql = JdbcSql()) {
        val link = FakeLink()
        val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())
        val notices = ArrayList<Notice>()
        val missed = ArrayList<CallRow>()
        val failed = ArrayList<Pair<OutgoingJob, Boolean>>()
        val cleared = ArrayList<Pair<RowKind, List<Long>>>()
        val low = ArrayList<Int>()
        val acks = ArrayList<Long>()
        val refused = ArrayList<ProtoError.Code>()
        val phone = RemotePhone("p", scope, link, memoryDb(sql), now = { NOW + test.currentTime }, elapsedMs = { test.currentTime }, timing = RemotePhone.Timing(rows = RowSync.Timing(doubtMs = 60_000), gapMs = 5_000))

        init {
            phone.announcer = object : Announcer {
                override suspend fun message(notice: Notice) {
                    notices += notice
                }

                override suspend fun missed(calls: List<CallRow>) {
                    missed += calls
                }

                override suspend fun notSent(job: OutgoingJob, unconfirmed: Boolean) {
                    failed += job to unconfirmed
                }

                override suspend fun clear(kind: RowKind, ids: List<Long>) {
                    cleared += kind to ids
                }

                override suspend fun lowBattery(percent: Int) {
                    low += percent
                }
            }
            test.runCurrent()
        }

        fun connect(session: Long = 1) {
            phone.sessionChanged(session)
            test.runCurrent()
        }

        fun receive(id: Long = 1, build: Envelope.Builder.() -> Unit) {
            val e = Envelope.newBuilder().setRequestId(id).apply(build).build()
            scope.async { phone.receive(Incoming(e, 1, TransportKind.GATT, "p", { acks += id }, { refused += it })) }
            test.runCurrent()
        }

        fun sms(id: Long, text: String = "t$id", date: Long = NOW - 1000 + id) = receive(id) { smsReceived = SmsReceived.newBuilder().setMessage(message(id, text, date)).build() }
        fun count(kind: Envelope.PayloadCase) = link.asked.count { it.payloadCase == kind }
    }

    private fun world(body: suspend TestScope.(World) -> Unit) = runTest {
        val w = World(this)
        try {
            body(w)
        } finally {
            w.scope.cancel()
        }
    }

    private val ack get() = Envelope.newBuilder().setAck(Ack.getDefaultInstance())

    // ------------------------------------------------------------ messages

    @Test
    fun storedFirstAndAcknowledgedThen() = world { w ->
        w.sql.broken = true
        w.sms(1)
        assertTrue(w.acks.isEmpty())
        w.sql.broken = false
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(1L), w.acks)
        assertEquals(1, w.notices.size)
        // The phone sends it again after a restart of this app.
        w.sms(1)
        assertEquals(listOf(1L, 1L), w.acks)
        assertEquals(1, w.notices.size)
    }

    @Test
    fun theFirstSyncIsAPartAndTheNextContinues() = world { w ->
        val asked = ArrayList<Long>()
        w.link.answer = { e ->
            if (!e.hasSmsHistoryRequest()) null
            else {
                val before = e.smsHistoryRequest.beforeDateMs
                asked += before
                val top = if (before == 0L) 1000L else before - 1
                Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().setHasMore(true).addAllMessages((0 until 16).map { message(top - it, "m", top - it) }))
            }
        }
        w.connect()
        assertEquals(12, asked.size)
        assertEquals(192, w.phone.messages.knownRows(RowKind.SMS).size)
        // Later only until what is known.
        asked.clear()
        w.connect(2)
        assertEquals(1, asked.size)
    }

    @Test
    fun aHistoryThatBreaksOffIsAskedAgain() = world { w ->
        var n = 0
        w.link.answer = { e -> if (!e.hasSmsHistoryRequest()) null else if (++n == 2) throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) else Envelope.newBuilder().setSmsHistoryPage(SmsHistoryPage.newBuilder().setHasMore(true).addMessages(message(900L - n, "m", 900L - n))) }
        w.connect()
        assertNull(w.phone.db.number("smsThrough"))
        w.connect(2)
        assertTrue(n > 3)
    }

    private fun World.send(): Long {
        val thread = phone.messages.open("+15550100")
        scope.async { phone.messageSync.send("hello", thread, 0) }
        test.runCurrent()
        return thread
    }

    private val World.message get() = phone.messages.conversations().flatMap { phone.messages.latest(it.id, 10).messages }.single()

    @Test
    fun withoutAnAnswerItIsNotSentAgainUntilTheNextSessionAndThenWithTheSameId() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) else null }
        w.send()
        val first = w.link.asked.single { it.hasSendSms() }.sendSms.clientMessageId
        assertEquals(MessageStatus.SENDING, w.message.status)
        w.link.answer = { e -> if (e.hasSendSms()) ack else null }
        w.connect()
        assertEquals(listOf(first, first), w.link.asked.filter { it.hasSendSms() }.map { it.sendSms.clientMessageId })
        advanceTimeBy(100_000)
        assertEquals(MessageStatus.SENDING, w.message.status) // accepted; the report tells the rest
        w.receive { smsStatus = SmsStatus.newBuilder().setClientMessageId(first).setState(SmsStatus.State.SENT).setMessageId(5).build() }
        assertEquals(MessageStatus.SENT, w.message.status)
        assertTrue(w.failed.isEmpty())
    }

    @Test
    fun nobodySaysAnything() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) throw LinkFailure(LinkFailure.Kind.TIMED_OUT) else null }
        w.send()
        advanceTimeBy(60_001)
        runCurrent()
        assertEquals(MessageStatus.FAILED, w.message.status)
        assertTrue(w.message.unconfirmed)
        assertEquals(true, w.failed.single().second)
        // Failed by our own guess: a late report counts.
        val id = w.link.asked.first { it.hasSendSms() }.sendSms.clientMessageId
        w.receive { smsStatus = SmsStatus.newBuilder().setClientMessageId(id).setState(SmsStatus.State.DELIVERED).build() }
        assertEquals(MessageStatus.DELIVERED, w.message.status)
    }

    @Test
    fun oneThatIsTooOldIsNotOfferedAgain() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) kotlinx.coroutines.awaitCancellation() else null }
        val thread = w.phone.messages.open("+15550100")
        val id = w.phone.messages.addOutgoing("old", thread, 0, NOW - 2_000_000)!!
        w.phone.messages.beginAttempt(id, NOW - 2_000_000)
        w.connect()
        assertEquals(0, w.count(Envelope.PayloadCase.SEND_SMS))
        assertEquals(MessageStatus.FAILED, w.message.status)
    }

    @Test
    fun whatTheUserAsksForWaitsOutAGap() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) ack else null }
        w.connect()
        w.phone.sessionChanged(null)
        w.send()
        assertEquals(0, w.count(Envelope.PayloadCase.SEND_SMS))
        advanceTimeBy(1_000)
        w.connect(2)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(1, w.count(Envelope.PayloadCase.SEND_SMS))
    }

    @Test
    fun refusedAtOnce() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) throw remote(ProtoError.Code.INVALID_ARGUMENT) else null }
        w.send()
        assertEquals(MessageStatus.FAILED, w.message.status)
        assertFalse(w.message.unconfirmed)
    }

    @Test
    fun mutedIsStoredAndNotTold() = world { w ->
        w.sms(1)
        val thread = w.notices.single().thread
        w.phone.messages.setMuted(thread, true)
        w.sms(2)
        assertEquals(1, w.notices.size)
        assertEquals(2, w.phone.messages.unreadCount())
        assertEquals(listOf(1L, 2L), w.acks)
    }

    @Test
    fun whatNobodyKnowsIsRefused() = world { w ->
        w.receive { problemReport = dev.simbridge.protocol.v1.ProblemReport.getDefaultInstance() }
        assertEquals(listOf(ProtoError.Code.UNSUPPORTED), w.refused)
        w.phone.extend({ it.envelope.hasProblemReport() })
        runCurrent()
        w.receive { problemReport = dev.simbridge.protocol.v1.ProblemReport.getDefaultInstance() }
        assertEquals(1, w.refused.size)
    }

    // ------------------------------------------------------------ calls and contacts

    private fun call(id: Long, date: Long, type: CallLogEntry.Type = CallLogEntry.Type.MISSED) = CallLogEntry.newBuilder().setId(id).setDateMs(date).setType(type).setAddress("+15550100").build()

    @Test
    fun missedCallsAreNewsOnlyWhenTheyAre() = world { w ->
        w.link.answer = { e -> if (e.hasCallLogSyncRequest()) Envelope.newBuilder().setCallLogPage(CallLogPage.newBuilder().addEntries(call(1, NOW - 5_000))) else null }
        w.connect()
        assertTrue(w.missed.isEmpty()) // history
        assertEquals(Access.ALLOWED, w.phone.people.callAccess.value)
        w.receive { callLogPage = CallLogPage.newBuilder().addEntries(call(2, NOW - 100)).build() }
        assertEquals(1, w.missed.size)
        // Seen in the list: those before are no news, also when they come late.
        advanceTimeBy(1_000)
        w.scope.async { w.phone.people.markSeen() }
        runCurrent()
        w.receive { callLogPage = CallLogPage.newBuilder().addEntries(call(3, NOW + 500)).addEntries(call(4, NOW - 48 * 3600_000L)).build() }
        assertEquals(1, w.missed.size)
        assertEquals(0, w.phone.calls.newMissedCount())
    }

    @Test
    fun aLongAbsenceAsksForALargerPage() = world { w ->
        w.phone.calls.add(listOf(dev.simbridge.remote.store.PhoneCall(1, "", NOW - 10_000_000, 0, dev.simbridge.remote.store.CallKind.INCOMING, 1)), null)
        val limits = ArrayList<Int>()
        w.link.answer = { e ->
            if (!e.hasCallLogSyncRequest()) null
            else {
                limits += e.callLogSyncRequest.limit
                assertEquals(NOW - 10_600_000, e.callLogSyncRequest.sinceDateMs)
                Envelope.newBuilder().setCallLogPage(CallLogPage.newBuilder().addEntries(call(2, NOW - 100)).setHasMore(true))
            }
        }
        w.connect()
        assertEquals(listOf(100, 300, 900, 1000), limits)
    }

    @Test
    fun noPermission() = world { w ->
        w.link.answer = { throw remote(ProtoError.Code.PERMISSION_DENIED) }
        w.connect()
        assertEquals(Access.DENIED, w.phone.people.callAccess.value)
        assertEquals(Access.DENIED, w.phone.people.contactAccess.value)
    }

    private fun contact(key: String) = Contact.newBuilder().setLookupKey(key).setDisplayName(key).addNumbers(PhoneNumber.newBuilder().setNumber("+1555010$key")).build()

    @Test
    fun contactsFromWhereTheSyncBrokeOff() = world { w ->
        val tokens = ArrayList<String>()
        var broken = true
        w.link.answer = { e ->
            if (!e.hasContactsSyncRequest()) null
            else {
                val token = e.contactsSyncRequest.sinceToken
                tokens += token
                when (token) {
                    "" -> Envelope.newBuilder().setContactsPage(ContactsPage.newBuilder().addContacts(contact("1")).setHasMore(true).setNextToken("a"))
                    "a" -> if (broken) throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) else Envelope.newBuilder().setContactsPage(ContactsPage.newBuilder().addContacts(contact("2")).setNextToken("b"))
                    else -> Envelope.newBuilder().setContactsPage(ContactsPage.newBuilder().setNextToken("c"))
                }
            }
        }
        w.connect()
        broken = false
        w.connect(2)
        assertEquals(listOf("", "a", "a"), tokens)
        assertEquals(2, w.phone.contacts.list().size)
        // Once a day is enough, as long as the phone pushes.
        w.connect(3)
        assertEquals(3, tokens.size)
        advanceTimeBy(25 * 3600_000L)
        w.connect(4)
        assertEquals("b", tokens.last())
    }

    @Test
    fun aTokenThatThePhoneForgot() = world { w ->
        w.phone.contacts.apply(listOf(contact("9")), w.phone.contacts.progress().copy(token = "old"), false)
        w.link.answer = { e ->
            if (!e.hasContactsSyncRequest()) null
            else if (e.contactsSyncRequest.sinceToken == "old") throw remote(ProtoError.Code.INVALID_ARGUMENT)
            else Envelope.newBuilder().setContactsPage(ContactsPage.newBuilder().addContacts(contact("1")).setNextToken("new"))
        }
        w.connect()
        assertEquals(listOf("1"), w.phone.contacts.list().map { it.key })
    }

    @Test
    fun pushesWithoutATokenAreRefused() = world { w ->
        w.receive { contactsPage = ContactsPage.newBuilder().addContacts(contact("1")).build() }
        assertEquals(listOf(ProtoError.Code.UNSUPPORTED), w.refused)
        assertTrue(w.acks.isEmpty())
    }

    @Test
    fun theContactOutbox() = world { w ->
        val codes = ArrayDeque(listOf<ProtoError.Code?>(ProtoError.Code.BUSY, null, ProtoError.Code.CONFLICT, ProtoError.Code.PERMISSION_DENIED))
        w.link.answer = { e ->
            if (e.hasSaveContact() || e.hasEditContact()) codes.removeFirst().let { if (it == null) Envelope.newBuilder().setContactSaved(ContactSaved.newBuilder().setLookupKey("k")) else throw remote(it) } else null
        }
        fun add(wish: ContactDraft.Wish) = w.scope.async { w.phone.contactOutbox.add(wish) }.also { runCurrent() }
        val numbers = listOf(ContactNumber("+15550100"))
        assertEquals(false, add(ContactDraft.New("", numbers)).await())
        assertEquals(false, add(ContactDraft.New("x", listOf(ContactNumber("abc")))).await())
        add(ContactDraft.New("New", numbers))
        assertEquals(ContactDraft.State.WAITING, w.phone.contactOutbox.drafts.value.single().state)
        val id = w.link.asked.last().saveContact.clientId
        advanceTimeBy(65_001)
        runCurrent()
        assertEquals(id, w.link.asked.last().saveContact.clientId)
        assertEquals(ContactDraft.State.SAVED, w.phone.contactOutbox.drafts.value.single().state)
        add(ContactDraft.Edit("k", "v", "Name", numbers, emptyList()))
        assertEquals(ContactDraft.State.CONFLICT, w.phone.contactOutbox.drafts.value.last().state)
        // A later wish for the same takes its place.
        add(ContactDraft.Edit("k", "v2", "Name", numbers, emptyList()))
        assertEquals(listOf("v2"), w.phone.contactOutbox.drafts.value.mapNotNull { (it.wish as? ContactDraft.Edit)?.version })
        assertEquals(ContactDraft.State.NEEDS_PERMISSION, w.phone.contactOutbox.drafts.value.last().state)
        // It is kept over a restart of the app, and tried again with the next session.
        val again = ContactOutbox(w.scope, w.link, w.phone.db)
        codes += null
        again.connected()
        runCurrent()
        assertEquals(listOf(ContactDraft.State.SAVED), again.drafts.value.map { it.state })
    }

    // ------------------------------------------------------------ rows

    private class Rows(val w: World) {
        var gone: (List<Long>) -> List<Int> = { emptyList() }
        var read: (List<Long>) -> List<Int> = { emptyList() }
        var same = false
        var access = PhoneAccess.State.ON
        var wrong = false

        init {
            w.link.answer = { e ->
                when {
                    e.hasPhoneAccessRequest() -> Envelope.newBuilder().setPhoneAccess(PhoneAccess.newBuilder().setMessages(access).setCalls(access))
                    e.hasRowsRequest() -> Envelope.newBuilder().setRowsState(RowsState.newBuilder().setKind(e.rowsRequest.kind).setSame(same).setThroughId(99).setStamp(7))
                    e.hasRowsCheck() -> Envelope.newBuilder().setRowsChecked(
                        RowsChecked.newBuilder().setKind(e.rowsCheck.kind).setCount(e.rowsCheck.idsCount - if (wrong) 1 else 0).addAllGone(gone(e.rowsCheck.idsList)).addAllRead(read(e.rowsCheck.idsList)),
                    )
                    e.hasMarkThreadRead() -> Envelope.newBuilder().setAck(Ack.getDefaultInstance())
                    e.hasDeleteRows() -> Envelope.newBuilder().setRowsDeleted(RowsDeleted.getDefaultInstance())
                    else -> null
                }
            }
        }
    }

    @Test
    fun goneAndReadOnThePhone() = world { w ->
        val rows = Rows(w)
        for (i in 1L..5L) w.sms(i)
        rows.gone = { ids -> ids.indices.filter { ids[it] == 2L } }
        rows.read = { ids -> ids.indices.filter { ids[it] == 3L } }
        w.connect()
        assertEquals(4, w.phone.messages.knownRows(RowKind.SMS).size)
        assertEquals(3, w.phone.messages.unreadCount())
        assertEquals(setOf(RowKind.SMS), w.cleared.map { it.first }.toSet())
        // The next question carries the stamp of what was finished with.
        rows.same = true
        w.connect(2)
        val last = w.link.asked.last { it.hasRowsRequest() && it.rowsRequest.kind.number == 1 }.rowsRequest
        assertEquals(99L to 7L, last.throughId to last.stamp)
    }

    @Test
    fun anAnswerThatIsNotWholeDeletesNothing() = world { w ->
        val rows = Rows(w)
        for (i in 1L..5L) w.sms(i)
        rows.wrong = true
        rows.gone = { listOf(0) }
        w.connect()
        assertEquals(5, w.phone.messages.knownRows(RowKind.SMS).size)
        // And it is not finished with.
        w.connect(2)
        assertEquals(0L, w.link.asked.last { it.hasRowsRequest() && it.rowsRequest.kind.number == 1 }.rowsRequest.stamp)
    }

    @Test
    fun muchAtOnceIsDeletedOnlyWhenThePhoneSaysItAgain() = world { w ->
        val rows = Rows(w)
        for (i in 1L..30L) w.sms(i)
        rows.gone = { ids -> ids.indices.filter { ids[it] <= 25 } }
        w.connect()
        assertEquals(30, w.phone.messages.knownRows(RowKind.SMS).size)
        // Fewer the second time: not the same thing.
        rows.gone = { ids -> ids.indices.filter { ids[it] in 2L..27L } }
        advanceTimeBy(60_100)
        runCurrent()
        assertEquals(30, w.phone.messages.knownRows(RowKind.SMS).size)
        advanceTimeBy(60_100)
        runCurrent()
        assertEquals(4, w.phone.messages.knownRows(RowKind.SMS).size)
    }

    @Test
    fun readHereIsToldOnceAndAfterALostSessionAgain() = world { w ->
        val rows = Rows(w)
        w.connect()
        w.sms(1)
        val thread = w.notices.single().thread
        w.scope.async { w.phone.markRead(thread) }
        runCurrent()
        assertEquals(1, w.count(Envelope.PayloadCase.MARK_THREAD_READ))
        w.scope.async { w.phone.markRead(thread) }
        runCurrent()
        assertEquals(1, w.count(Envelope.PayloadCase.MARK_THREAD_READ))
        val before = w.link.answer
        w.link.answer = { e -> if (e.hasMarkThreadRead()) throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) else before(e) }
        w.sms(2)
        w.scope.async { w.phone.markRead(thread) }
        runCurrent()
        w.link.answer = before
        w.connect(2)
        assertEquals(2L, w.link.asked.last { it.hasMarkThreadRead() }.markThreadRead.sms.id)
        // Not allowed any more: read here stays here.
        rows.access = PhoneAccess.State.OFF
        w.connect(3)
        w.sms(3)
        w.scope.async { w.phone.markRead(thread) }
        runCurrent()
        assertEquals(3, w.count(Envelope.PayloadCase.MARK_THREAD_READ))
    }

    @Test
    fun newRowsAreAskedAboutToo() = world { w ->
        Rows(w).same = true
        w.connect()
        val before = w.count(Envelope.PayloadCase.ROWS_REQUEST)
        w.sms(1)
        w.sms(2)
        advanceTimeBy(2_001)
        runCurrent()
        assertEquals(before + 1, w.count(Envelope.PayloadCase.ROWS_REQUEST))
    }

    @Test
    fun aDeletionWhoseAnswerGotLost() = world { w ->
        Rows(w).same = true
        w.connect()
        for (i in 1L..3L) w.sms(i)
        val before = w.link.answer
        w.link.answer = { e -> if (e.hasDeleteRows()) throw LinkFailure(LinkFailure.Kind.CONNECTION_LOST) else before(e) }
        val outcome = w.scope.async { w.phone.rows.deleteMessages(w.phone.messages.latest(1, 10).messages.map { it.id }) }
        runCurrent()
        assertEquals(RowSync.Outcome.Pending, outcome.await())
        assertEquals(1, w.phone.rows.deleting.value.size)
        assertEquals(3, w.phone.messages.latest(1, 10).messages.size)
        w.link.answer = before
        w.connect(2)
        val asked = w.link.asked.filter { it.hasDeleteRows() }.map { it.deleteRows.clientId }
        assertEquals(2, asked.size)
        assertEquals(1, asked.toSet().size)
        assertTrue(w.phone.messages.conversations().isEmpty())
        assertTrue(w.phone.rows.deleting.value.isEmpty())
    }

    @Test
    fun whatThePhoneKeepsStaysHere() = world { w ->
        Rows(w).same = true
        w.connect()
        for (i in 1L..3L) w.sms(i)
        val before = w.link.answer
        w.link.answer = { e -> if (e.hasDeleteRows()) Envelope.newBuilder().setRowsDeleted(RowsDeleted.newBuilder().addKept(2)) else before(e) }
        val outcome = w.scope.async { w.phone.rows.deleteMessages(w.phone.messages.latest(1, 10).messages.map { it.id }) }
        runCurrent()
        assertEquals(RowSync.Outcome.Kept(1), outcome.await())
        assertEquals(listOf("t2"), w.phone.messages.latest(1, 10).messages.map { it.text })
    }

    @Test
    fun aPhoneOfAnOlderVersion() = world { w ->
        w.connect()
        assertTrue(w.phone.rows.state.value.needsUpdate)
        assertTrue(w.phone.blocks.state.value.needsUpdate)
        assertTrue(w.phone.scheduled.needsUpdate.value)
        assertEquals(0, w.count(Envelope.PayloadCase.ROWS_REQUEST))
    }

    // ------------------------------------------------------------ the rest

    private fun rules(vararg numbers: String) = numbers.map { Rule.of(it, calls = true, messages = true) }

    @Test
    fun theBlockList() = world { w ->
        var theirs = BlockState.newBuilder().setRevision(0).build()
        w.link.answer = { e ->
            if (!e.hasBlockRequest()) null
            else {
                val r = e.blockRequest
                if (r.actionValue == 2 && r.revision == theirs.revision) theirs = BlockState.newBuilder().setRevision(theirs.revision + 1).addAllRules(r.rulesList).setRejectOnPhone(r.rejectOnPhone).build()
                Envelope.newBuilder().setBlockState(theirs)
            }
        }
        w.connect()
        fun add(vararg numbers: String) = w.scope.async { w.phone.blocks.add(rules(*numbers)) }.also { runCurrent() }
        assertNull(add("+15550100").await())
        assertTrue(w.phone.blocks.state.value.onPhone)
        assertTrue(w.phone.blocks.blocksCall("00 1 555 0100".replace("00 1", "+1")))
        assertEquals(BlockList.Problem.INVALID, add("112").await())
        // Another list came onto the phone meanwhile.
        theirs = theirs.toBuilder().setRevision(9).clearRules().addRules(Rule.of("+15550199", true, true).message()).build()
        add("+15550101")
        val conflict = w.phone.blocks.state.value.conflict!!
        assertEquals("+15550199", conflict.rules.single().value)
        w.scope.async { w.phone.blocks.settle(keepMine = true) }
        runCurrent()
        assertEquals(2, theirs.rulesCount)
        assertTrue(w.phone.blocks.state.value.onPhone)
        // Over a restart of the app; and paused after an emergency call.
        assertEquals(2, BlockList(w.scope, w.link, w.phone.db).state.value.rules.size)
        w.receive { blockState = theirs.toBuilder().setPausedUntilMs(NOW + 1_000_000).build() }
        assertFalse(w.phone.blocks.blocksCall("+15550100"))
        assertFalse(w.phone.blocks.blocksCall("112"))
    }

    @Test
    fun rulesMatch() {
        assertTrue(Rule.of("09125550132", true, true).matches("+989125550132"))
        assertFalse(Rule.of("12345", true, true).matches("912345"))
        assertTrue(Rule(Rule.Kind.PREFIX, "+98912", true, true).matches("0098912555"))
        assertTrue(Rule(Rule.Kind.SENDER, "Spam", false, true).matches("SPAM "))
        assertTrue(Rule.of("", true, false).matches(""))
        assertFalse(Rule(Rule.Kind.PREFIX, "11", true, true).isValid)
        assertFalse(Rule(Rule.Kind.PREFIX, "9", true, true).isValid)
        // A rule for exactly this one counts more.
        val exact = Rule.of("+989125550132", true, true)
        assertEquals(exact, Rule.text("+989125550132", listOf(Rule(Rule.Kind.PREFIX, "+98", true, true), exact)))
    }

    @Test
    fun aBlockedPrefixHidesNobodyToWhomTheUserWrote() = world { w ->
        w.link.answer = { e -> if (e.hasSendSms()) ack else if (e.hasBlockRequest()) Envelope.newBuilder().setBlockState(BlockState.newBuilder().setRevision(1).addAllRules(e.blockRequest.rulesList)) else null }
        w.scope.async { w.phone.blocks.add(listOf(Rule(Rule.Kind.PREFIX, "+1555", true, true))) }
        runCurrent()
        w.sms(1)
        assertTrue(w.notices.isEmpty())
        w.send()
        w.sms(2)
        assertEquals(1, w.notices.size)
    }

    @Test
    fun scheduledTexts() = world { w ->
        val states = HashMap<String, ScheduledSms.State>()
        w.link.answer = { e ->
            when {
                e.hasScheduleSms() -> {
                    val id = e.scheduleSms.sms.clientMessageId
                    states[id] = ScheduledSms.State.WAITING
                    Envelope.newBuilder().setScheduledList(ScheduledList.newBuilder().addMessages(ScheduledSms.newBuilder().setClientMessageId(id).setState(ScheduledSms.State.WAITING).setSendAtMs(e.scheduleSms.sendAtMs)))
                }
                e.hasScheduledRequest() -> Envelope.newBuilder().setScheduledList(ScheduledList.newBuilder().addAllMessages(states.map { (id, s) -> ScheduledSms.newBuilder().setClientMessageId(id).setState(s).setSendAtMs(NOW + 1000).build() }))
                else -> null
            }
        }
        val thread = w.phone.messages.open("+15550100")
        fun add(text: String) = w.scope.async { w.phone.scheduled.add(text, "+15550100", thread, 0, NOW + 1000) }.also { runCurrent() }
        assertNull(add("one").await())
        assertEquals(ScheduledText.State.WAITING, w.phone.scheduled.texts.value.single().state)
        val id = states.keys.single()
        // Sent there while this phone was away.
        states[id] = ScheduledSms.State.HANDED_OVER
        w.connect()
        assertTrue(w.phone.scheduled.texts.value.isEmpty())
        assertEquals("one", w.message.text)
        w.receive { smsStatus = SmsStatus.newBuilder().setClientMessageId(id).setState(SmsStatus.State.SENT).build() }
        assertEquals(MessageStatus.SENT, w.message.status)
        // No answer: kept, and offered again under the same id.
        val before = w.link.answer
        w.link.answer = { e -> if (e.hasScheduleSms()) throw LinkFailure(LinkFailure.Kind.TIMED_OUT) else before(e) }
        assertNull(add("two").await())
        assertEquals(ScheduledText.State.UNCONFIRMED, w.phone.scheduled.texts.value.single().state)
        val two = w.phone.scheduled.texts.value.single().id
        w.link.answer = before
        w.connect(2)
        assertEquals(ScheduledText.State.WAITING, w.phone.scheduled.texts.value.single().state)
        // The phone does not know it any more.
        states.remove(two)
        w.connect(3)
        assertEquals(ScheduledText.State.LOST, w.phone.scheduled.texts.value.single().state)
        // Refused: nothing of it stays.
        w.link.answer = { e -> if (e.hasScheduleSms()) throw remote(ProtoError.Code.BUSY) else before(e) }
        assertEquals(ScheduledTexts.Problem.TOO_MANY, add("three").await())
        assertEquals(1, w.phone.scheduled.texts.value.size)
        assertEquals(1, ScheduledTexts(w.scope, w.link, w.phone.db, w.phone.messages).texts.value.size)
    }

    @Test
    fun whatThePhoneSaysOfItself() = world { w ->
        w.receive { simList = SimList.newBuilder().addSims(Sim.newBuilder().setSubscriptionId(7).setSlotIndex(1).setDisplayName("B")).addSims(Sim.newBuilder().setSubscriptionId(3).setSlotIndex(0).setDisplayName("A")).setDefaultSmsSubscriptionId(3).build() }
        w.receive { deviceStatus = DeviceStatus.newBuilder().setBatteryPercent(15).setCallAudioUnavailableReason("other_wifi").build() }
        val s = w.phone.info.state.value
        assertEquals(1 to 2, s.slot(3) to s.slot(7))
        assertEquals(7, s.subscription(2))
        assertEquals(SoundProblem.OTHER_WIFI, s.soundProblem)
        assertEquals(listOf(15), w.low)
        w.receive { deviceStatus = DeviceStatus.newBuilder().setBatteryPercent(14).setCallAudioUnavailableReason("something new").build() }
        assertEquals(SoundProblem.NOT_CONNECTED, w.phone.info.state.value.soundProblem)
        assertEquals(1, w.low.size)
        // Kept for the next start, without what is true for a connection only.
        val again = PhoneInfo(w.scope, w.phone.db).state.value
        assertEquals(2, again.sims.size)
        assertNull(again.soundProblem)
    }

    private companion object {
        const val NOW = 1_800_000_000_000L

        fun message(id: Long, text: String, date: Long): SmsMessage =
            SmsMessage.newBuilder().setId(id).setThreadId(1).setAddress("+15550100").setBody(text).setDateMs(date).setBox(SmsMessage.Box.INBOX).build()

        fun remote(code: ProtoError.Code) = LinkFailure(LinkFailure.Kind.REMOTE, code)
    }
}
