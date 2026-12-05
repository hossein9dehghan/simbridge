package dev.simbridge.server

import dev.simbridge.server.ShareDevice.Ap
import dev.simbridge.server.ShareReport.Failure
import dev.simbridge.server.ShareReport.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

internal class FakeHotspot : ShareDevice {
    var ap = Ap.OFF
    var supportedNow: Boolean? = true
    var networkNow: ShareNetwork? = ShareNetwork("my ; net", "pass=word\n", 1)
    val queued = ArrayList<() -> Unit>()

    /** Ways that throw. */
    val missing = HashSet<Int>()
    val starts = ArrayList<Pair<Int, Boolean>>()
    var stops = 0
    lateinit var result: (Int) -> Unit

    override fun ap() = ap
    override fun supported() = supportedNow
    override fun network() = networkNow
    override fun clients(): Int? = 2
    override fun frequencyMhz() = 2437
    override val ways = 2

    override fun start(way: Int, ui: Boolean, result: (Int) -> Unit) {
        starts += way to ui
        if (way in missing) throw NoSuchMethodException("startTethering")
        this.result = result
    }

    override fun stop(way: Int) {
        if (way in missing) throw NoSuchMethodException("stopTethering")
        stops++
    }
}

class ShareEngineTest {
    private class Due(val at: Long, val action: () -> Unit)

    private var now = 1_000L
    private val due = ArrayList<Due>()
    private val phone = FakeHotspot()
    private val engine = ShareEngine(phone, { ms, action -> due += Due(now + ms, action) }, { now })

    private fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
            due.remove(next)
            now = maxOf(now, next.at)
            next.action()
        }
        now = end
    }

    /** As the app asks: the first answer may be old. */
    private fun state(): State {
        engine.report()
        advance(600)
        return engine.report().state
    }

    @Test fun nothingIsDoneUntilAsked() {
        assertEquals(State.UNKNOWN, engine.report().state)
        assertEquals(State.OFF, state())
        assertEquals(0, phone.starts.size + phone.stops)
    }

    @Test fun onAndOff() {
        assertEquals(State.STARTING, engine.on(ui = true).state)
        assertEquals("the answer comes before anything is touched", 0, phone.starts.size)
        advance(1)
        assertEquals(listOf(0 to true), phone.starts)
        phone.result(0)
        phone.ap = Ap.STARTING
        advance(2_000)
        assertEquals(State.STARTING, engine.report().state)
        phone.ap = Ap.ON
        advance(2_000)
        val on = engine.report()
        assertEquals(State.ON, on.state)
        assertEquals(2 to 2437, on.clients to on.frequencyMhz)
        assertEquals(State.STOPPING, engine.off().state)
        advance(1)
        assertEquals(1, phone.stops)
        phone.ap = Ap.OFF
        advance(1_000)
        val off = engine.report()
        assertEquals(State.OFF, off.state)
        assertNull(off.clients)
        assertEquals(0, off.frequencyMhz)
        advance(60_000)
        assertEquals("what runs later finds nothing to do", State.OFF, engine.report().state)
        assertEquals(1, phone.starts.size)
    }

    @Test fun repeatsChangeNothing() {
        engine.on(false)
        engine.on(false)
        advance(1_000)
        phone.result(0)
        phone.ap = Ap.ON
        advance(1_000)
        engine.on(false)
        advance(1_000)
        assertEquals(1, phone.starts.size)
        engine.off()
        engine.off()
        advance(100)
        assertEquals(1, phone.stops)
        phone.ap = Ap.OFF
        advance(1_000)
        engine.off()
        advance(1_000)
        assertEquals(1, phone.stops)
    }

    @Test fun failuresHaveTheirReason() {
        for ((code, why) in listOf(11 to Failure.CARRIER, 13 to Failure.CARRIER, 3 to Failure.NOT_ALLOWED, 5 to Failure.WIFI, 10 to Failure.WIFI, 99 to Failure.OTHER)) {
            engine.on(false)
            advance(10)
            phone.result(code)
            advance(10)
            val r = engine.report()
            assertEquals(Triple(State.FAILED, why, code), Triple(r.state, r.failure, r.code))
            assertEquals("it stays until something new", State.FAILED, state())
        }
        phone.ap = Ap.ON // by the user
        assertEquals(State.ON, state())
        phone.ap = Ap.OFF
        assertEquals(State.OFF, state())
    }

    @Test fun aMissingOrRefusedWayLeadsToTheNext() {
        phone.missing += 0
        engine.on(false)
        advance(10)
        assertEquals(listOf(0, 1), phone.starts.map { it.first })
        phone.result(14)
        advance(10)
        val r = engine.report()
        assertEquals(Triple(State.FAILED, Failure.NOT_ALLOWED, 14), Triple(r.state, r.failure, r.code))
        assertEquals(listOf("way 0: NoSuchMethodException", "way 1: 14"), engine.trace)
        phone.missing.clear()
        phone.starts.clear()
        engine.on(false)
        advance(10)
        phone.result(14)
        advance(10)
        phone.result(0)
        phone.ap = Ap.ON
        advance(1_000)
        assertEquals(State.ON, engine.report().state)
        assertEquals("a real failure is not tried again in another way", listOf(0, 1), phone.starts.map { it.first })
        phone.missing += 0
        engine.off()
        advance(10)
        assertEquals(1, phone.stops)
    }

    @Test fun withoutAnyWay() {
        phone.missing += listOf(0, 1)
        engine.on(false)
        advance(100)
        assertEquals(Failure.NOT_ALLOWED, engine.report().failure)
        phone.ap = Ap.ON
        state()
        engine.off()
        advance(100)
        assertEquals("it did not go off", State.ON, engine.report().state)
    }

    @Test fun noAnswerFor30Seconds() {
        engine.on(false)
        advance(29_000)
        assertEquals(State.STARTING, engine.report().state)
        advance(2_000)
        assertEquals(Failure.TIMEOUT, engine.report().failure)
        assertEquals("it must not come on later", 1, phone.stops)
        phone.result(0) // late
        advance(1_000)
        assertEquals(State.FAILED, engine.report().state)
        engine.on(false)
        advance(10)
        phone.ap = Ap.ON // and nobody said that it was accepted
        advance(31_000)
        assertEquals(State.ON, engine.report().state)
        assertEquals(1, phone.stops)
    }

    @Test fun offWhileStarting() {
        engine.on(false)
        advance(500)
        engine.off()
        advance(10)
        assertEquals(1, phone.stops)
        phone.result(0) // of the start that is not wanted any more
        advance(1_000)
        assertEquals(State.OFF, engine.report().state)
        advance(60_000)
        assertEquals(State.OFF, engine.report().state)
    }

    @Test fun aLateAnswerBelongsToItsOwnStart() {
        engine.on(false)
        advance(10)
        val old = phone.result
        engine.off()
        advance(1_000)
        engine.on(false)
        advance(10)
        old(0)
        old(11)
        advance(10)
        assertEquals(State.STARTING, engine.report().state)
        phone.ap = Ap.ON
        advance(1_000)
        assertEquals("on, and not yet accepted: the carrier may still refuse", State.STARTING, engine.report().state)
        phone.result(0)
        advance(1_000)
        assertEquals(State.ON, engine.report().state)
    }

    @Test fun offThatDoesNotHappen() {
        phone.ap = Ap.ON
        state()
        engine.off()
        advance(9_000)
        assertEquals(State.STOPPING, engine.report().state)
        advance(2_000)
        assertEquals(State.ON, engine.report().state)
    }

    @Test fun theUserWasFaster() {
        state()
        phone.ap = Ap.ON
        engine.on(false)
        advance(1_000)
        assertEquals(State.ON, engine.report().state)
        assertTrue(phone.starts.isEmpty())
    }

    @Test fun notSupported() {
        phone.supportedNow = false
        assertEquals(State.UNSUPPORTED, state())
        phone.supportedNow = null
        assertEquals(State.OFF, state())
        phone.ap = Ap.UNKNOWN
        assertEquals(State.UNSUPPORTED, state())
    }

    @Test fun oneReadAtATime() {
        repeat(20) { engine.report() }
        assertEquals(1, due.size)
        advance(10)
        repeat(20) { engine.report() }
        assertEquals(0, due.size)
        advance(500)
        engine.report()
        assertEquals(1, due.size)
    }

    // --- Wire ---

    @Test fun reportsSurviveTheWire() {
        for (state in State.entries) for (failure in Failure.entries) {
            val r = ShareReport.decode(ShareReport(state, failure, 11, ShareNetwork("نام ; = \n", "p".repeat(63), 2), 3, 5180).encode())
            assertEquals(listOf(state, failure, 11, "نام ; = \n", "p".repeat(63), 2, 3, 5180), listOf(r.state, r.failure, r.code, r.network!!.ssid, r.network!!.passphrase, r.network!!.security, r.clients, r.frequencyMhz))
        }
        val bare = ShareReport.decode(ShareReport(State.OFF).encode())
        assertNull(bare.network)
        assertNull(bare.clients)
        val longest = ShareReport(State.UNSUPPORTED, Failure.NOT_ALLOWED, Int.MIN_VALUE, ShareNetwork("x".repeat(32), "p".repeat(63), Int.MIN_VALUE), Int.MAX_VALUE, Int.MIN_VALUE).encode()
        assertTrue("${longest.size}", longest.size in MsgType.SHARE_STATE_OK.payload)
        assertFalse("pass" in ShareReport(State.ON, network = ShareNetwork("n", "pass", 1)).toString())
    }

    @Test fun whatANewerServerMaySay() {
        val r = ShareReport.decode("state=DREAMING\nfailure=TIRED\nnew=1".toByteArray())
        assertEquals(State.UNKNOWN to Failure.OTHER, r.state to r.failure)
        for (bad in listOf("state=ON\nclients=x", "state=ON\nssid=!", "state")) {
            assertThrows(WireException::class.java) { ShareReport.decode(bad.toByteArray()) }
        }
    }

    private val token = Handshake.randomBytes(32)

    @Test fun overTheConnection() {
        val actions = FakeActions()
        val (a, b) = MemoryLink.pair(1)
        thread(isDaemon = true) { ServerSession(token, actions).run(FrameIo(b)) }
        val c = ClientSession.open(FrameIo(a), token)
        assertTrue(c.canShare)
        assertEquals(State.UNKNOWN, c.shareState().state)
        actions.hotspot.queued.removeAt(0)()
        val r = c.shareState()
        assertEquals(State.OFF to "pass=word\n", r.state to r.network!!.passphrase)
        assertEquals(State.STARTING, c.shareOn(ui = true).state)
        actions.hotspot.queued[0]()
        assertEquals(listOf(0 to true), actions.hotspot.starts)
        assertEquals(State.STOPPING, c.shareOff().state)
        c.ping()
    }

    @Test fun olderVersionsOnEitherSide() {
        val actions = FakeActions()
        val s = ServerSession(token, actions)
        val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 2, ByteArray(32)))
        val ok = s.onFrame(h)
        assertEquals(2, ok.payload[0].toInt())
        s.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 2, ok.payload.copyOfRange(1, 33))))
        assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(s.onFrame(Frame(MsgType.SHARE_ON, 1, byteArrayOf(0)))).code)
        assertTrue(actions.hotspot.queued.isEmpty())

        val (a, b) = MemoryLink.pair()
        thread(isDaemon = true) { // the server of protocol 2
            val io = FrameIo(b)
            val hello = io.read(5_000)!!
            val nonce = ByteArray(32)
            io.write(Frame(MsgType.HELLO_OK, 0, byteArrayOf(2) + nonce + Handshake.serverProof(token, hello.payload, 2, nonce)))
            io.read(5_000)
            io.write(Frame(MsgType.READY, 0))
        }
        val c = ClientSession.open(FrameIo(a), token)
        assertFalse(c.canShare)
        assertThrows(IllegalStateException::class.java) { c.shareState() }
        assertArrayEquals(byteArrayOf(1), Frame(MsgType.SHARE_ON, 1, byteArrayOf(1)).payload)
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.SHARE_ON, 1) }
    }
}
