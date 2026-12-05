package dev.simbridge.link.ussd

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeUssd
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.UssdRequest
import dev.simbridge.protocol.v1.UssdRequest.Action
import dev.simbridge.protocol.v1.UssdState
import dev.simbridge.protocol.v1.UssdState.Failure
import dev.simbridge.protocol.v1.UssdState.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UssdDeskTest {
    private val time = FakeTime()
    private val port = FakeUssd(time::later)
    private val desk = UssdDesk(port, { time.now }, time::later)
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    init {
        desk.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun send(id: String = "u-1", code: String = "*140#", sim: Int = 0, changes: Boolean = false, action: Action = Action.RUN, s: FakeSession = ip): Envelope {
        desk.onRequest(
            s.request(5) { ussdRequest = UssdRequest.newBuilder().setAction(action).setClientId(id).setCode(code).setSubscriptionId(sim).setChangesService(changes).build() },
        )
        return s.sent.last { it.inReplyTo == 5L }
    }

    private fun get(id: String = "u-1", s: FakeSession = ip) = send(id, "", action = Action.GET, s = s)

    private fun FakeSession.pushed(): List<UssdState> = sent.filter { it.hasUssdState() && it.inReplyTo == 0L }.map { it.ussdState }

    @Test
    fun `a code is run on the wanted SIM and its answer comes later`() {
        val first = send(sim = 2).ussdState
        assertEquals(State.RUNNING, first.state)
        assertEquals("u-1", first.clientId)
        assertEquals(listOf(2 to "*140#"), port.ran)
        assertTrue(ip.pushed().isEmpty())
        time.advance(2_000)
        with(ip.pushed().single()) {
            assertEquals(State.ANSWERED, state)
            assertEquals("u-1", clientId)
            assertEquals("Harness balance: 12 345", text)
        }
        assertEquals("SIM 0 is the default", State.RUNNING, send("u-2").ussdState.state)
        assertEquals(1, port.ran.last().first)
        time.advance(100_000)
        assertEquals("nothing runs on", 0, time.waiting)
    }

    @Test
    fun `the same id never runs twice`() {
        send()
        assertEquals(State.RUNNING, send().ussdState.state)
        time.advance(2_000)
        assertEquals(State.ANSWERED, send(code = "*999999#").ussdState.state)
        time.advance(500_000)
        assertEquals(State.ANSWERED, get().ussdState.state)
        assertEquals(1, port.ran.size)
        assertEquals("ids are each iPhone's own", State.RUNNING, send(s = FakeSession()).ussdState.state)
        assertEquals(2, port.ran.size)
    }

    @Test
    fun `GET never runs anything`() {
        assertEquals(Code.NOT_FOUND, send(action = Action.GET).error.code)
        assertTrue(port.ran.isEmpty())
        send()
        time.advance(700_000)
        assertEquals("forgotten", Code.NOT_FOUND, get().error.code)
    }

    @Test
    fun `a session that was lost meanwhile asks again`() {
        send()
        desk.onClosed(ip)
        time.advance(2_000)
        assertTrue(ip.pushed().isEmpty())
        desk.onActiveChanged(ble.peerStaticKey, ble)
        assertEquals("Harness balance: 12 345", get(s = ble).ussdState.text)
        assertEquals(1, port.ran.size)
    }

    @Test
    fun `only the active session that asked is told`() {
        val other = FakeSession()
        desk.onActiveChanged(other.peerStaticKey, other)
        send()
        desk.onActiveChanged(ip.peerStaticKey, ble)
        time.advance(2_000)
        assertTrue((ip.pushed() + ble.pushed()).isEmpty())
        assertTrue(other.sent.isEmpty())
        assertEquals(State.ANSWERED, get(s = ble).ussdState.state)
    }

    @Test
    fun `failures are states`() {
        port.next = "refused"
        send("u-1")
        time.advance(2_000)
        assertEquals(Failure.REFUSED, ip.pushed().last().failure)
        port.next = "no-service"
        send("u-2")
        time.advance(2_000)
        assertEquals(Failure.NO_SERVICE, ip.pushed().last().failure)
        assertEquals("", ip.pushed().last().text)
    }

    @Test
    fun `no answer in 60 seconds is final, and the line stays busy for a while`() {
        port.next = "never"
        send()
        time.advance(59_000)
        assertEquals(State.RUNNING, get().ussdState.state)
        time.advance(1_000)
        assertEquals(Failure.TIMEOUT, ip.pushed().single().failure)
        assertEquals("Android may still be at it", Code.BUSY, send("u-2").error.code)
        time.advance(60_000)
        assertEquals(State.RUNNING, send("u-2").ussdState.state)
        port.late()
        time.advance(2_000)
        assertEquals("too late for the first", Failure.TIMEOUT, get().ussdState.failure)
        assertEquals(1, ip.pushed().count { it.clientId == "u-1" })
    }

    @Test
    fun `a late answer frees the line`() {
        port.next = "never"
        send()
        time.advance(60_000)
        port.late()
        assertEquals(State.RUNNING, send("u-2").ussdState.state)
    }

    @Test
    fun `one at a time, and not during a call`() {
        send("u-1")
        assertEquals(Code.BUSY, send("u-2").error.code)
        assertEquals("also for another iPhone", Code.BUSY, send("u-3", s = FakeSession()).error.code)
        time.advance(2_000)
        desk.onCalls(true)
        assertEquals(Code.BUSY, send("u-2").error.code)
        assertEquals("asking is free", State.ANSWERED, get("u-1").ussdState.state)
        desk.onCalls(false)
        assertEquals("what was refused is not remembered", State.RUNNING, send("u-2").ussdState.state)
    }

    @Test
    fun `codes that change a service need the user's yes, told by a state`() {
        val refused = send(code = "**21*09120000000#").ussdState
        assertEquals(State.FAILED, refused.state)
        assertEquals(Failure.CHANGES_SERVICE, refused.failure)
        assertTrue(port.ran.isEmpty())
        assertEquals("nothing to ask about", Code.NOT_FOUND, get().error.code)
        assertEquals("the same id may run it", State.RUNNING, send(code = "**21*09120000000#", changes = true).ussdState.state)
        assertEquals(1, port.ran.size)
    }

    @Test
    fun `no flag lets an emergency number or a PIN pass`() {
        port.emergency = setOf("115")
        for (code in listOf("*112#", "*115#", "**04*1111*2222*2222#", "**05*1*2*2#", "*#06#")) {
            assertEquals(code, Code.INVALID_ARGUMENT, send(code = code, changes = true).error.code)
        }
        assertTrue(port.ran.isEmpty())
    }

    @Test
    fun `broken rules and missing things`() {
        for (id in listOf("", "x".repeat(65), "a b", "é")) assertEquals(Code.INVALID_ARGUMENT, send(id).error.code)
        assertEquals(Code.INVALID_ARGUMENT, send(action = Action.ACTION_UNSPECIFIED).error.code)
        assertEquals(Code.INVALID_ARGUMENT, send(code = "09120000000").error.code)
        assertEquals(Code.INVALID_ARGUMENT, send(sim = -1).error.code)
        assertEquals(Code.NOT_FOUND, send(sim = 7).error.code)
        port.denied = true
        assertEquals(Code.PERMISSION_DENIED, send().error.code)
        port.denied = false
        assertEquals("a refusal blocks nothing and is not remembered", State.RUNNING, send().ussdState.state)
        port.available = false
        assertEquals(Code.UNSUPPORTED, get().error.code)
    }

    @Test
    fun `ten in ten minutes`() {
        repeat(10) {
            assertEquals(State.RUNNING, send("u-$it").ussdState.state)
            time.advance(2_000)
        }
        assertEquals(Code.BUSY, send("u-x").error.code)
        time.advance(600_000)
        assertEquals(State.RUNNING, send("u-x").ussdState.state)
    }

    @Test
    fun `unpairing forgets, but the line stays busy until Android answered`() {
        send()
        desk.onUnpaired(ip.peerStaticKey)
        time.advance(1_000)
        val other = FakeSession()
        assertEquals(Code.BUSY, send("u-9", s = other).error.code)
        time.advance(1_000)
        assertEquals(State.RUNNING, send("u-9", s = other).ussdState.state)
        assertEquals(Code.NOT_FOUND, get().error.code)
        assertTrue(ip.pushed().isEmpty())
    }

    @Test
    fun `a long text is cut, never inside a character`() {
        port.text = "a".repeat(1_999) + "\uD83D\uDE42" + "b"
        send()
        time.advance(2_000)
        assertEquals("a".repeat(1_999), ip.pushed().single().text)
        port.text = "c".repeat(3_000)
        send("u-2")
        time.advance(2_000)
        assertEquals(2_000, ip.pushed().last().text.length)
        assertFalse(UssdPort.Outcome.Answer("secret").toString().contains("secret"))
    }
}
