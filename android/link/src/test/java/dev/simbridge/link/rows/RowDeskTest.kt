package dev.simbridge.link.rows

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.DeleteRows
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.protocol.v1.PhoneAccessRequest
import dev.simbridge.protocol.v1.RowKind
import dev.simbridge.protocol.v1.RowRef
import dev.simbridge.protocol.v1.RowsCheck
import dev.simbridge.protocol.v1.RowsChecked
import dev.simbridge.protocol.v1.RowsRequest
import dev.simbridge.protocol.v1.RowsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

class RowDeskTest {
    private val time = FakeTime()
    private val sms = FakeRows()
    private val mms = FakeRows(hasAddress = false)
    private val calls = FakeRows(mayBeEmpty = true, dropsFrom = 450)

    private class Port : RowsPort {
        override var messages = PhoneAccess.State.ON
        override var calls = PhoneAccess.State.ON
    }

    private val port = Port()
    private var contacts = true
    private val path = File(tempDir(), "deleted")
    private fun desk() = RowDesk(
        mapOf(RowKind.ROW_KIND_SMS to sms, RowKind.ROW_KIND_MMS to mms, RowKind.ROW_KIND_CALL to calls), { port }, { contacts }, AtomicTextFile(path), { time.now }, time::later,
    )
    private var desk = desk()
    private val session = FakeSession()
    private val key = session.peerStaticKey

    init {
        desk.onActiveChanged(key, session)
    }

    private fun ask(s: FakeSession = session, build: Envelope.Builder.() -> Unit): Envelope {
        desk.onRequest(s.request(7, build))
        return s.sent.last().also { assertEquals(7, it.inReplyTo) }
    }

    private fun code(e: Envelope): Code = e.also { assertTrue(it.hasError()) }.error.also { assertEquals("", it.detail) }.code
    private fun ref(id: Long, date: Long, address: String = "+15550100") = RowRef.newBuilder().setId(id).setDateMs(date).setAddress(address).build()

    private fun state(kind: RowKind = RowKind.ROW_KIND_SMS, after: RowsState? = null, s: FakeSession = session): RowsState =
        ask(s) { rowsRequest = RowsRequest.newBuilder().setKind(kind).setThroughId(after?.throughId ?: 0).setStamp(after?.stamp ?: 0).build() }.also { assertTrue(it.hasRowsState()) }.rowsState

    private fun check(kind: RowKind, vararg refs: Pair<Long, Long>): RowsChecked =
        ask { rowsCheck = RowsCheck.newBuilder().setKind(kind).addAllIds(refs.map { it.first }).addAllDatesMs(refs.map { it.second }).build() }.also { assertTrue("${it.error.code}", it.hasRowsChecked()) }.rowsChecked

    private fun delete(vararg refs: RowRef, kind: RowKind = RowKind.ROW_KIND_SMS, id: String = "d-1", older: Boolean = false, thread: Long = 0) = ask {
        deleteRows = DeleteRows.newBuilder().setClientId(id).setKind(kind).addAllRows(refs.toList()).setAndOlder(older).setThreadId(thread).build()
    }

    private fun kept(e: Envelope): List<Long> = e.also { assertTrue("${it.error.code}", it.hasRowsDeleted()) }.rowsDeleted.keptList

    private fun read(thread: Long, sms: RowRef? = null, mms: RowRef? = null) = ask {
        markThreadRead = MarkThreadRead.newBuilder().setThreadId(thread).apply {
            sms?.let(::setSms)
            mms?.let(::setMms)
        }.build()
    }

    private fun hints() = session.sent.filter { it.hasRowsState() && it.inReplyTo == 0L }.map { it.rowsState.kind }

    // ------------------------------------------------------------ access

    @Test
    fun `access is told, and told again on a change to who asked`() {
        port.messages = PhoneAccess.State.OFF
        desk.onAccessChanged()
        assertEquals("nobody asked", 0, session.sent.size)
        val first = ask { phoneAccessRequest = PhoneAccessRequest.getDefaultInstance() }.phoneAccess
        assertEquals(listOf(PhoneAccess.State.OFF, PhoneAccess.State.ON), listOf(first.messages, first.calls))
        assertTrue(first.contacts)
        desk.onAccessChanged()
        assertEquals("nothing changed", 1, session.sent.size)
        port.messages = PhoneAccess.State.NOT_YET
        desk.onAccessChanged()
        assertEquals(PhoneAccess.State.NOT_YET, session.sent.last().also { assertEquals(0, it.inReplyTo) }.phoneAccess.messages)
        val ble = FakeSession(TransportKind.GATT, key)
        desk.onActiveChanged(key, ble)
        port.messages = PhoneAccess.State.ON
        desk.onAccessChanged()
        assertEquals("the new one did not ask", 0, ble.sent.size)
    }

    @Test
    fun `without the switches nothing is written`() {
        val id = sms.add(1_000)
        calls.add(1_000)
        for (state in listOf(PhoneAccess.State.OFF, PhoneAccess.State.NOT_YET)) {
            port.messages = state
            port.calls = state
            assertEquals(Code.PERMISSION_DENIED, code(delete(ref(id, 1_000))))
            assertEquals(Code.PERMISSION_DENIED, code(delete(ref(1, 1_000), kind = RowKind.ROW_KIND_CALL)))
            assertEquals(Code.PERMISSION_DENIED, code(read(1, ref(id, 1_000))))
        }
        assertEquals(0, sms.writes + calls.writes)
    }

    // ------------------------------------------------------------ read

    @Test
    fun `read up to what the iPhone has shown and no further`() {
        sms.add(1_000)
        sms.add(2_000)
        sms.add(3_000)
        sms.add(2_000, thread = 2)
        sms.add(500, thread = 1) // came later, with an older date
        assertTrue(read(1, ref(2, 2_000)).hasAck())
        assertEquals(listOf(1L, 2L), sms.rows.values.filter { it.read }.map { it.id })
        assertTrue("nothing unread is fine too", read(1, ref(2, 2_000)).hasAck())
        assertEquals(1, sms.writes)
        mms.add(1_000)
        assertTrue(read(1, mms = ref(1, 1_000)).hasAck())
        assertTrue(mms.rows.getValue(1).read)
    }

    @Test
    fun `a thread number that was given away marks nothing new`() {
        sms.add(9_000, thread = 1)
        assertTrue(read(1, ref(5, 2_000)).hasAck())
        assertFalse(sms.rows.getValue(1).read)
    }

    @Test
    fun `a write that Android ignores is not reported as done`() {
        sms.add(1_000)
        sms.deaf = true
        assertEquals(Code.PERMISSION_DENIED, code(read(1, ref(1, 1_000))))
        assertEquals(Code.PERMISSION_DENIED, code(delete(ref(1, 1_000))))
        assertEquals(Code.PERMISSION_DENIED, code(delete(ref(1, 1_000), id = "d-2", older = true, thread = 1)))
    }

    @Test
    fun `read without a bound or a thread is refused`() {
        sms.add(1_000)
        assertEquals(Code.INVALID_ARGUMENT, code(read(1)))
        assertEquals(Code.INVALID_ARGUMENT, code(read(0, ref(1, 1_000))))
        assertEquals(Code.INVALID_ARGUMENT, code(read(1, ref(0, 1_000))))
        assertEquals(Code.INVALID_ARGUMENT, code(read(1, ref(1, 0))))
        assertEquals(0, sms.writes)
    }

    // ------------------------------------------------------------ what is gone

    @Test
    fun `the same rows have the same stamp, and any deletion another one`() {
        repeat(20) { sms.add(1_000L + it) }
        val first = state()
        assertFalse("the first time there is nothing to compare with", first.same)
        assertEquals(20, first.throughId)
        assertTrue(state(after = first).same)
        sms.add(9_000)
        val later = state(after = first)
        assertTrue("a new one is no deletion", later.same)
        assertEquals(21, later.throughId)
        sms.rows.remove(7)
        assertFalse(state(after = later).same)
    }

    @Test
    fun `an id that is used again is a deletion`() {
        repeat(3) { sms.add(1_000L + it) }
        val first = state()
        sms.rows.remove(3)
        sms.add(5_000)
        assertEquals(3L, sms.rows.lastKey())
        assertFalse(state(after = first).same)
        assertEquals(listOf(2), check(RowKind.ROW_KIND_SMS, 1L to 1_000, 2L to 1_001, 3L to 1_002).goneList)
    }

    @Test
    fun `gone and read are told by their places`() {
        sms.add(1_000, read = true)
        sms.add(2_000)
        sms.add(3_000, received = false, read = true)
        val answer = check(RowKind.ROW_KIND_SMS, 1L to 1_000, 2L to 2_000, 3L to 3_000, 4L to 4_000)
        assertEquals(4, answer.count)
        assertEquals(listOf(3), answer.goneList)
        assertEquals("not those that were sent", listOf(0), answer.readList)
    }

    @Test
    fun `a sent message that was dated again is still there, a received one is not`() {
        sms.add(100_000, received = false)
        sms.add(100_000)
        assertEquals(listOf(1), check(RowKind.ROW_KIND_SMS, 1L to 99_000, 2L to 99_000).goneList)
        assertEquals(listOf(0), check(RowKind.ROW_KIND_SMS, 1L to 100_000 + 600_001).goneList)
    }

    @Test
    fun `a store that cannot be read or is empty says nothing is gone`() {
        val id = sms.add(1_000)
        sms.denied = true
        assertEquals(Code.PERMISSION_DENIED, code(ask { rowsCheck = RowsCheck.newBuilder().setKind(RowKind.ROW_KIND_SMS).addIds(id).addDatesMs(1_000).build() }))
        assertEquals(Code.PERMISSION_DENIED, code(ask { rowsRequest = RowsRequest.newBuilder().setKind(RowKind.ROW_KIND_SMS).build() }))
        sms.denied = false
        sms.rows.clear()
        assertEquals(Code.BUSY, code(ask { rowsCheck = RowsCheck.newBuilder().setKind(RowKind.ROW_KIND_SMS).addIds(id).addDatesMs(1_000).build() }))
        assertEquals(Code.BUSY, code(ask { rowsRequest = RowsRequest.newBuilder().setKind(RowKind.ROW_KIND_SMS).build() }))
        assertEquals("a call log may be empty", listOf(0), check(RowKind.ROW_KIND_CALL, 1L to 1_000).goneList)
    }

    @Test
    fun `what Android drops from a full call log is not gone`() {
        for (i in 1L..450) calls.add(10_000 + i, id = i + 10)
        assertEquals(listOf(1), check(RowKind.ROW_KIND_CALL, 1L to 10_000, 2L to 10_200).goneList)
        calls.rows.remove(11)
        assertEquals("not full any more", listOf(0, 1), check(RowKind.ROW_KIND_CALL, 1L to 10_000, 2L to 10_200).goneList)
    }

    @Test
    fun `a malformed check is refused`() {
        sms.add(1_000)
        fun code(build: RowsCheck.Builder.() -> Unit) = code(ask { rowsCheck = RowsCheck.newBuilder().setKind(RowKind.ROW_KIND_SMS).apply(build).build() })
        assertEquals(Code.INVALID_ARGUMENT, code {})
        assertEquals(Code.INVALID_ARGUMENT, code { addIds(1) })
        assertEquals(Code.INVALID_ARGUMENT, code { addAllIds(listOf(2, 1)).addAllDatesMs(listOf(1, 1)) })
        assertEquals(Code.INVALID_ARGUMENT, code { addAllIds(List(401) { it + 1L }).addAllDatesMs(List(401) { 1L }) })
        assertEquals(Code.INVALID_ARGUMENT, code { setKind(RowKind.ROW_KIND_UNSPECIFIED).addIds(1).addDatesMs(1_000) })
    }

    // ------------------------------------------------------------ hints

    @Test
    fun `a hint only to who asked, for a deletion or a reading and not for a new message`() {
        sms.add(1_000)
        sms.add(2_000)
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals("nobody asked", emptyList<RowKind>(), hints())
        state()
        sms.add(3_000)
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals(emptyList<RowKind>(), hints())
        sms.rows.getValue(2).read = true
        repeat(5) { desk.onChanged(RowKind.ROW_KIND_SMS) }
        time.advance(10_000)
        assertEquals("once for many notices", listOf(RowKind.ROW_KIND_SMS), hints())
        sms.rows.remove(1)
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals(2, hints().size)
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals("nothing new", 2, hints().size)
        sms.rows.remove(3)
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals("the iPhone was not told of it here: its next question finds it", 2, hints().size)
    }

    @Test
    fun `hints keep their distance and the last one is not lost`() {
        repeat(5) { sms.add(1_000L + it) }
        state()
        for (id in 1L..4) {
            sms.rows.remove(id)
            desk.onChanged(RowKind.ROW_KIND_SMS)
            time.advance(1_000)
        }
        val early = hints().size
        assertTrue("$early", early <= 2)
        time.advance(20_000)
        assertTrue(hints().size > early)
    }

    @Test
    fun `a closed session gets nothing`() {
        sms.add(1_000)
        state()
        session.isOpen = false
        desk.onClosed(session)
        desk.onActiveChanged(key, null)
        val before = session.sent.size
        sms.rows.clear()
        desk.onChanged(RowKind.ROW_KIND_SMS)
        time.advance(10_000)
        assertEquals(before, session.sent.size)
    }

    // ------------------------------------------------------------ deleting

    @Test
    fun `rows are deleted one by one, each looked at first`() {
        sms.add(1_000)
        sms.add(2_000, address = "+15550199")
        sms.add(3_000)
        assertEquals(emptyList<Long>(), kept(delete(ref(1, 1_000))))
        assertEquals("another date", listOf(3L), kept(delete(ref(3, 9_000), id = "d-2")))
        assertEquals("another number", listOf(2L), kept(delete(ref(2, 2_000), id = "d-3")))
        assertEquals("gone already", emptyList<Long>(), kept(delete(ref(1, 1_000), id = "d-4")))
        assertEquals(listOf(2L, 3L), sms.rows.keys.toList())
        assertEquals(listOf(2L), kept(delete(ref(2, 2_000), ref(3, 3_000), id = "d-5")))
        assertEquals(listOf(2L), sms.rows.keys.toList())
    }

    @Test
    fun `addresses are the same with and without a country code, and words in any case`() {
        assertTrue(RowRules.sameAddress("+98 912 345 6789", "09123456789"))
        assertTrue(RowRules.sameAddress("MyBank", "mybank"))
        assertTrue(RowRules.sameAddress("", ""))
        assertFalse(RowRules.sameAddress("", "+15550100"))
        assertFalse(RowRules.sameAddress("MyBank", "OurBank"))
        assertFalse(RowRules.sameAddress("+15550100", "+15550101"))
        assertFalse("letters are no number", RowRules.sameAddress("A5550100", "5550100"))
    }

    @Test
    fun `a repeat after a reused id deletes nothing new`() {
        sms.add(1_000)
        delete(ref(1, 1_000))
        sms.add(9_000)
        assertEquals(1L, sms.rows.lastKey())
        assertEquals(listOf(1L), kept(delete(ref(1, 1_000))))
        assertEquals(1, sms.rows.size)
    }

    @Test
    fun `a conversation goes up to what the iPhone knows`() {
        for (i in 1L..6) sms.add(i * 1_000, received = i % 2 == 0L, thread = if (i == 4L) 2 else 1)
        assertEquals(emptyList<Long>(), kept(delete(ref(5, 5_000), older = true, thread = 1)))
        assertEquals("the other conversation and the newer one stay", listOf(4L, 6L), sms.rows.keys.toList())
    }

    @Test
    fun `a conversation whose newest is not there is not touched`() {
        sms.add(1_000)
        sms.add(2_000)
        assertEquals("no such row", Code.NOT_FOUND, code(delete(ref(9, 9_000), older = true, thread = 1)))
        assertEquals("another date", Code.NOT_FOUND, code(delete(ref(2, 2_500), id = "d-2", older = true, thread = 1)))
        assertEquals("another conversation", Code.NOT_FOUND, code(delete(ref(2, 2_000), id = "d-3", older = true, thread = 5)))
        assertEquals("another number", Code.NOT_FOUND, code(delete(ref(2, 2_000, "+15550199"), id = "d-4", older = true, thread = 1)))
        assertEquals(2, sms.rows.size)
        assertEquals(0, sms.writes)
    }

    @Test
    fun `a repeat of a whole conversation is done, also after a restart`() {
        sms.add(1_000)
        sms.add(2_000)
        sms.add(3_000, thread = 2)
        kept(delete(ref(2, 2_000), older = true, thread = 1))
        desk = desk()
        desk.onActiveChanged(key, session)
        sms.add(9_000, thread = 1)
        assertEquals(emptyList<Long>(), kept(delete(ref(2, 2_000), older = true, thread = 1)))
        assertEquals(2, sms.rows.size)
        assertEquals("only ids are kept", 1, path.readLines().size)
        assertFalse(path.readText().contains("5550100"))
        desk.forget(key)
        assertEquals(Code.NOT_FOUND, code(delete(ref(2, 2_000), older = true, thread = 1)))
    }

    @Test
    fun `the whole call log up to the newest that the iPhone knows`() {
        for (i in 1L..4) calls.add(i * 1_000, address = "")
        assertEquals(emptyList<Long>(), kept(delete(ref(3, 3_000, ""), kind = RowKind.ROW_KIND_CALL, older = true)))
        assertEquals(listOf(4L), calls.rows.keys.toList())
    }

    @Test
    fun `an mms is known by its id and date`() {
        mms.add(1_000, address = "")
        assertEquals(emptyList<Long>(), kept(delete(ref(1, 1_000, "whatever"), kind = RowKind.ROW_KIND_MMS)))
        assertEquals(0, mms.rows.size)
    }

    @Test
    fun `rules and limits`() {
        sms.add(1_000)
        assertEquals(Code.INVALID_ARGUMENT, code(delete()))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 1_000), id = "a b")))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 1_000), id = "")))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(0, 1_000))))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 0))))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 1_000), older = true)))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 1_000), ref(2, 1_000), older = true, thread = 1)))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(ref(1, 1_000), kind = RowKind.ROW_KIND_UNSPECIFIED)))
        assertEquals(Code.INVALID_ARGUMENT, code(delete(*Array(101) { ref(it + 1L, 1_000) })))
        assertEquals(0, sms.writes)
        repeat(60) { kept(delete(ref(99, 1_000), id = "n-$it")) }
        assertEquals(Code.BUSY, code(delete(ref(1, 1_000), id = "n-60")))
        time.advance(60_000)
        assertEquals(emptyList<Long>(), kept(delete(ref(1, 1_000), id = "n-61")))
    }

    @Test
    fun `stamps do not depend on the order and differ for different rows`() {
        val random = Random(1)
        val seen = HashSet<Long>()
        repeat(200) {
            val rows = List(1 + random.nextInt(30)) { i -> i.toLong() to random.nextInt(1_000_000).toLong() }
            val a = RowStamp().apply { rows.forEach { add(it.first, it.second) } }.value
            assertEquals(a, RowStamp().apply { rows.shuffled(random).forEach { add(it.first, it.second) } }.value)
            assertNotEquals(0L, a)
            assertNotEquals(a, RowStamp().apply { rows.drop(1).forEach { add(it.first, it.second) } }.value)
            seen += a
        }
        assertTrue(seen.size == 200)
    }

    @Test
    fun `the memory keeps the newest of each iPhone`() {
        val memory = WishMemory(AtomicTextFile(path), remembered = 3)
        for (i in 1..5) memory.add("a", "$i")
        memory.add("b", "1")
        val again = WishMemory(AtomicTextFile(path), remembered = 3)
        assertEquals(listOf(false, false, true, true, true), (1..5).map { again.knows("a", "$it") })
        again.forget("a")
        assertEquals(listOf("b 1"), path.readLines())
    }
}
