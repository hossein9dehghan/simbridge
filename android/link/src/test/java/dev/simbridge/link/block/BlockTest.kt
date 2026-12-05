package dev.simbridge.link.block

import dev.simbridge.link.FakeSession
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.BlockRequest
import dev.simbridge.protocol.v1.BlockRequest.Action
import dev.simbridge.protocol.v1.BlockRule
import dev.simbridge.protocol.v1.BlockRule.Kind
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.BlockState.Screening
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BlockTest {
    private val file = File(tempDir(), "blocks")
    private val book = BlockBook(AtomicTextFile(file))
    private var now = 1_800_000_000_000
    private var screening = Screening.NOT_ALLOWED
    private val withheld = HashSet<String>()
    private val emergency = setOf("112", "911", "115", "+98115")
    private var desk = fresh()
    private val ip = FakeSession()

    private fun fresh() = BlockDesk(book, { screening }, { it in emergency }, { it in withheld }, { now })

    init {
        desk.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun rule(kind: Kind, value: String = "", calls: Boolean = true): BlockRule = BlockRule.newBuilder().setKind(kind).setValue(value).setCalls(calls).build()

    private fun ask(action: Action, revision: Long = 0, rules: List<BlockRule> = emptyList(), reject: Boolean = false, s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(5) { blockRequest = BlockRequest.newBuilder().setAction(action).setRevision(revision).addAllRules(rules).setRejectOnPhone(reject).build() })
        return s.sent.last { it.inReplyTo == 5L }
    }

    private fun call(number: String, id: String = number.ifEmpty { "w" }, incoming: Boolean = true, state: CallState.State = CallState.State.RINGING, onPhone: Boolean = false): CallState =
        CallState.newBuilder().setCallId(id).setAddress(number).setIncoming(incoming).setState(state).setOnPhone(onPhone).build()

    private fun hides(number: String, id: String = number.ifEmpty { "w" }, s: FakeSession = ip) = desk.hides(s.peerStaticKey, call(number, id))

    @Test
    fun `the list is replaced as a whole, by the one who knows it`() {
        assertEquals(0, ask(Action.GET).blockState.revision)
        val first = ask(Action.SET, 0, listOf(rule(Kind.NUMBER, "+15550100123"))).blockState
        assertEquals(1L, first.revision)
        assertEquals("the same again", 1L, ask(Action.SET, 1, first.rulesList).blockState.revision)
        assertEquals("an old one changes nothing", first.rulesList, ask(Action.SET, 0, emptyList()).blockState.rulesList)
        desk = fresh()
        assertEquals(first.rulesList, ask(Action.GET).blockState.rulesList)
        assertEquals(2L, ask(Action.SET, 1, emptyList()).blockState.revision)
        val other = FakeSession()
        assertEquals("each iPhone its own", 0L, ask(Action.GET, s = other).blockState.revision)
        assertEquals(Code.INVALID_ARGUMENT, ask(Action.ACTION_UNSPECIFIED).error.code)
    }

    @Test
    fun `what a rule may be`() {
        val good = listOf(rule(Kind.NUMBER, "+1 (555) 010-0123"), rule(Kind.PREFIX, "0900"), rule(Kind.PREFIX, "+98900"), rule(Kind.SENDER, "SHOP"), rule(Kind.WITHHELD), rule(Kind.NUMBER, "123"))
        val bad = listOf(
            rule(Kind.NUMBER, "12"), rule(Kind.NUMBER, "abc"), rule(Kind.NUMBER, "112"), rule(Kind.NUMBER, "115"), rule(Kind.PREFIX, "11"), rule(Kind.PREFIX, "911"), rule(Kind.PREFIX, "+"),
            rule(Kind.SENDER, ""), rule(Kind.SENDER, "12345"), rule(Kind.SENDER, "twelve chars"), rule(Kind.WITHHELD, "x"), rule(Kind.KIND_UNSPECIFIED), rule(Kind.NUMBER, "1".repeat(41)),
        )
        assertEquals(1L, ask(Action.SET, 0, good).blockState.revision)
        for (b in bad) assertEquals(b.value, Code.INVALID_ARGUMENT, ask(Action.SET, 1, listOf(b)).error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(Action.SET, 1, List(501) { rule(Kind.NUMBER, "555${1000 + it}") }).error.code)
        assertEquals(6, ask(Action.GET).blockState.rulesCount)
    }

    @Test
    fun matching() {
        fun m(rule: BlockRule, number: String, withheld: Boolean = false) = BlockRules.blocksCall(listOf(rule), number, withheld)
        val number = rule(Kind.NUMBER, "+98 912 123 4567")
        for (same in listOf("+989121234567", "09121234567", "00989121234567", "9121234567")) assertTrue(same, m(number, same))
        for (other in listOf("+989121234568", "1234567", "", "4567")) assertFalse(other, m(number, other))
        assertFalse("short ones only as a whole", m(rule(Kind.NUMBER, "12345"), "9912345"))
        assertTrue(m(rule(Kind.NUMBER, "12345"), "12345"))
        assertTrue(m(rule(Kind.PREFIX, "+98900"), "00989001112233"))
        assertFalse(m(rule(Kind.PREFIX, "+98900"), "+989121112233"))
        assertFalse("messages only", m(rule(Kind.NUMBER, "12345", calls = false), "12345"))
        assertTrue(m(rule(Kind.WITHHELD), "", withheld = true))
        assertFalse(m(rule(Kind.WITHHELD), ""))
        assertFalse(m(rule(Kind.SENDER, "SHOP"), "SHOP"))
    }

    @Test
    fun `a blocked call is not told, from its first moment to its last`() {
        ask(Action.SET, 0, listOf(rule(Kind.NUMBER, "+15550100123"), rule(Kind.WITHHELD)))
        assertTrue(hides("+15550100123"))
        assertTrue(desk.hides(ip.peerStaticKey, call("+15550100123", state = CallState.State.ACTIVE, onPhone = true)))
        assertTrue(desk.hides(ip.peerStaticKey, call("+15550100123", state = CallState.State.ENDED)))
        assertFalse(hides("+15550100124"))
        assertFalse("not known yet", hides("", "later"))
        assertFalse("told once, told always", hides("+15550100123", "later"))
        withheld += "w"
        assertTrue(hides(""))
        assertFalse("outgoing", desk.hides(ip.peerStaticKey, call("+15550100123", "out", incoming = false)))
        assertFalse("another iPhone", hides("+15550100123", s = FakeSession()))
    }

    @Test
    fun `help is never blocked`() {
        ask(Action.SET, 0, listOf(rule(Kind.PREFIX, "+981")))
        assertFalse(hides("+98115"))
        assertTrue(hides("+981234567"))
        desk.onEmergency()
        assertFalse("nor who calls back", hides("+981234567", "back"))
        with(ip.sent.last { it.hasBlockState() && it.inReplyTo == 0L }.blockState) { assertEquals(now + BlockRules.PAUSE_MS, pausedUntilMs) }
        desk = fresh()
        assertFalse("also after a new process", hides("+981234567", "back2"))
        now += BlockRules.PAUSE_MS
        assertTrue(hides("+981234567", "back3"))
        now -= 40 * BlockRules.PAUSE_MS
        assertTrue("a clock that was set back does not stretch it", hides("+981234567", "back4"))
    }

    @Test
    fun `what this phone itself refuses`() {
        fun rejects(number: String, withheld: Boolean = false) = BlockBook.rejects(book.read(), number, withheld, { it in emergency }, now)
        ask(Action.SET, 0, listOf(rule(Kind.NUMBER, "+15550100123")))
        assertFalse("not wished", rejects("+15550100123"))
        ask(Action.SET, 1, listOf(rule(Kind.NUMBER, "+15550100123"), rule(Kind.PREFIX, "+981")), reject = true)
        assertTrue(rejects("+15550100123"))
        assertFalse(rejects("+15550100124"))
        assertFalse(rejects("+98115"))
        assertFalse(rejects(""))
        desk.onEmergency()
        assertFalse(rejects("+15550100123"))
        file.writeText("broken")
        assertFalse("with any doubt it rings", rejects("+15550100123"))
    }

    @Test
    fun `changes are told only where it was asked`() {
        desk.onChanged()
        assertTrue(ip.sent.isEmpty())
        ask(Action.GET)
        desk.onChanged()
        assertEquals("nothing new", 1, ip.sent.size)
        screening = Screening.ACTIVE
        desk.onChanged()
        assertEquals(Screening.ACTIVE, ip.sent.last().blockState.screening)
        val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
        desk.onActiveChanged(ip.peerStaticKey, ble)
        screening = Screening.NOT_ALLOWED
        desk.onChanged()
        assertTrue(ble.sent.isEmpty())
    }

    @Test
    fun `unpairing deletes it`() {
        ask(Action.SET, 0, listOf(rule(Kind.NUMBER, "+15550100123")), reject = true)
        assertEquals(1, desk.summary().rules)
        desk.onUnpaired(ip.peerStaticKey)
        assertFalse(peerTag(ip.peerStaticKey) in file.readText())
        assertFalse(hides("+15550100123", "x"))
    }
}
