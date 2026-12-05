package dev.simbridge.link.ring

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeRinger
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.RingDevice
import dev.simbridge.protocol.v1.RingDevice.Action
import dev.simbridge.protocol.v1.RingState
import dev.simbridge.protocol.v1.RingState.Ended
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingDeskTest {
    private val time = FakeTime()
    private val ringer = FakeRinger()
    private val desk = RingDesk(ringer, { time.now }, time::later)
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    init {
        desk.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun send(action: Action, s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(5) { ringDevice = RingDevice.newBuilder().setAction(action).build() })
        return s.sent.last().also { assertEquals(5L, it.inReplyTo) }
    }

    private fun FakeSession.pushed(): List<RingState> = sent.filter { it.hasRingState() && it.inReplyTo == 0L }.map { it.ringState }

    @Test
    fun `it rings for 60 seconds and not longer, and says so`() {
        val first = send(Action.START).ringState
        assertTrue(first.ringing)
        assertEquals(60, first.endsInS)
        assertTrue(ringer.rings)
        time.advance(40_000)
        assertEquals("a repeat does not make it longer", 20, send(Action.START).ringState.endsInS)
        assertEquals(1, ringer.starts)
        time.advance(19_999)
        assertTrue(ringer.rings)
        time.advance(RingDesk.TICK_MS)
        assertFalse(ringer.rings)
        assertEquals(Ended.TIME_UP, ip.pushed().single().ended)
        assertEquals(Ended.TIME_UP, send(Action.GET).ringState.ended)
        time.advance(RingDesk.REMEMBER_MS)
        assertEquals("long ago", Ended.ENDED_UNSPECIFIED, send(Action.GET).ringState.ended)
        assertEquals("nothing runs on", 0, time.waiting)
    }

    @Test
    fun `whoever has the phone stops it, by a volume key, the notification or opening the app`() {
        send(Action.START)
        ringer.key = true
        time.advance(RingDesk.TICK_MS)
        assertFalse(ringer.rings)
        assertEquals(Ended.ON_PHONE, ip.pushed().last().ended)
        send(Action.START)
        desk.onTouched()
        assertFalse(ringer.rings)
        assertEquals(Ended.ON_PHONE, ip.pushed().last().ended)
        desk.onTouched() // nothing to stop
        assertEquals(2, ip.pushed().size)
        send(Action.START)
        desk.onLinkOff()
        assertFalse(ringer.rings)
    }

    @Test
    fun `STOP from any iPhone, also one that did not start it`() {
        send(Action.START)
        val other = FakeSession()
        val answer = send(Action.STOP, other).ringState
        assertFalse(answer.ringing)
        assertEquals(Ended.BY_REMOTE, answer.ended)
        assertEquals(Ended.BY_REMOTE, ip.pushed().single().ended)
        assertEquals("safe to repeat", Ended.BY_REMOTE, send(Action.STOP).ringState.ended)
    }

    @Test
    fun `one that was stopped and begun again is watched once`() {
        send(Action.START)
        send(Action.STOP)
        send(Action.START)
        time.advance(RingDesk.TICK_MS * 3)
        assertEquals(1, time.waiting)
    }

    @Test
    fun `a call ends it, and none begins during one`() {
        send(Action.START)
        desk.onCalls(true)
        assertFalse(ringer.rings)
        assertEquals(Ended.CALL, ip.pushed().single().ended)
        assertEquals(Code.BUSY, send(Action.START).error.code)
        assertFalse(send(Action.GET).ringState.ringing)
        desk.onCalls(false)
        assertTrue(send(Action.START).ringState.ringing)
    }

    @Test
    fun `no sound is a state, not an error`() {
        ringer.fails = true
        val answer = send(Action.START).ringState
        assertFalse(answer.ringing)
        assertEquals(Ended.FAILED, answer.ended)
        ringer.fails = false
        send(Action.START)
        ringer.dead = true
        time.advance(RingDesk.TICK_MS)
        assertFalse(ringer.rings)
        assertEquals(Ended.FAILED, ip.pushed().last().ended)
    }

    @Test
    fun `it says when the phone might not be heard`() {
        ringer.silent = true
        assertTrue(send(Action.GET).ringState.mayBeSilent)
        ringer.silent = false
        assertFalse(send(Action.START).ringState.mayBeSilent)
        ringer.silent = true
        time.advance(RingDesk.TICK_MS)
        assertTrue(ip.pushed().single().mayBeSilent)
        time.advance(10_000)
        assertEquals("only the change", 1, ip.pushed().size)
    }

    @Test
    fun `six in ten minutes for one iPhone, and stopping is free`() {
        repeat(6) {
            assertTrue(send(Action.START).ringState.ringing)
            send(Action.STOP)
        }
        assertEquals(Code.BUSY, send(Action.START).error.code)
        assertFalse(ringer.rings)
        repeat(20) { send(Action.STOP) }
        assertTrue("another iPhone", send(Action.START, FakeSession()).ringState.ringing)
        send(Action.STOP)
        time.advance(600_000)
        assertTrue(send(Action.START).ringState.ringing)
    }

    @Test
    fun `only the active session that asked is told, and nothing needs an Ack`() {
        val silent = FakeSession()
        desk.onActiveChanged(silent.peerStaticKey, silent)
        send(Action.START)
        desk.onActiveChanged(ip.peerStaticKey, ble)
        desk.onTouched()
        assertEquals(emptyList<Envelope>(), silent.sent)
        assertEquals(emptyList<RingState>(), ip.pushed() + ble.pushed())
        assertEquals("it asks again", Ended.ON_PHONE, send(Action.GET, ble).ringState.ended)
        send(Action.START, ble)
        desk.onClosed(ble)
        desk.onTouched()
        assertEquals(emptyList<RingState>(), ble.pushed())
    }

    @Test
    fun `an unknown action is refused`() = assertEquals(Code.INVALID_ARGUMENT, send(Action.ACTION_UNSPECIFIED).error.code)

    @Test
    fun `the sound begins and ends without a click and is as loud as it can be`() {
        val sound = Siren.round()
        assertEquals(0, sound.first().toInt())
        assertEquals(0, sound.last().toInt())
        assertTrue(sound.maxOf { it.toInt() } in 30_000..32_767)
        for (i in 1 until sound.size) assertTrue(kotlin.math.abs(sound[i] - sound[i - 1]) < 15_000)
    }
}
