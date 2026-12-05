package dev.simbridge.server

import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.VpnSharing
import dev.simbridge.server.ShareDevice.Ap
import dev.simbridge.server.ShareReport.Failure
import dev.simbridge.server.ShareReport.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/** Sharing over Bluetooth: the net that takes it back, and what Android says about it. */
class BluetoothShareTest {
    private class Due(val at: Long, val action: () -> Unit)

    /** An invented phone whose Bluetooth does what it is told to after a moment. */
    private inner class Pan : ShareDevice {
        var ap = Ap.OFF
        var code = 0
        var stuck = false
        val log = ArrayList<String>()
        override fun ap() = ap
        override fun supported(): Boolean? = true
        override fun network(): ShareNetwork? = null
        override fun clients(): Int? = 1
        override fun frequencyMhz() = 0
        override val ways = 1
        override fun start(way: Int, ui: Boolean, result: (Int) -> Unit) {
            check(file != null || !netted) { "changed before it was noted" }
            log += "start"
            if (code == 0) ap = Ap.ON
            result(code)
        }

        override fun stop(way: Int) {
            log += "stop"
            if (!stuck) ap = Ap.OFF
        }
    }

    private inner class Net : ShareNet {
        override fun save(untilMs: Long?) {
            file = untilMs
        }

        override fun load() = file
        override fun hold(ms: Long) {
            holdUntil = maxOf(holdUntil, now + ms)
        }

        override fun phoneCall() = call
    }

    private var now = 1_000_000L
    private val due = ArrayList<Due>()
    private var file: Long? = null
    private var holdUntil = 0L
    private var call = false
    private var netted = true
    private val pan = Pan()
    private var engine = engine()

    private fun engine() = ShareEngine(pan, { ms, action -> due += Due(now + ms, action) }, { now }, Net(), ShareEngine.Companion::bluetoothFailureOf)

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

    private fun on(net: Boolean = true) {
        netted = net
        engine.on(ui = !net, net = net)
        advance(1_000)
        assertEquals(State.ON, engine.report().state)
    }

    private fun state(): ShareReport {
        engine.report()
        advance(600)
        return engine.report()
    }

    @Test fun withoutAnIphoneItIsTakenBack() {
        on()
        assertTrue("${engine.report().undoS}", engine.report().undoS in 58..60)
        assertTrue("the CPU runs on", holdUntil >= now + 60_000)
        advance(50_000)
        assertEquals(State.ON, engine.report().state)
        advance(20_000)
        val undone = state()
        assertEquals(State.FAILED to Failure.UNDONE, undone.state to undone.failure)
        assertEquals(0, undone.undoS)
        assertNull(file)
        assertEquals(listOf("start", "stop"), pan.log)
        advance(600_000)
        assertTrue("nothing of it runs on", due.isEmpty())
        engine.on(ui = false, net = true)
        advance(1_000)
        assertEquals("the next one counts", State.ON, engine.report().state)
    }

    @Test fun anIphoneAfterItIsTheProof() {
        on()
        assertTrue("too early", engine.seen().undoS > 0)
        advance(ShareEngine.SETTLE_MS)
        assertEquals(0, engine.seen().undoS)
        advance(600_000)
        assertEquals(State.ON, state().state)
        assertNull(file)
    }

    @Test fun whatTheUserOfThePhoneSwitchesOnNeedsNone() {
        on(net = false)
        advance(600_000)
        assertEquals(State.ON, state().state)
        assertNull(file)
    }

    @Test fun oneThatWasOnBeforeIsNotTakenBack() {
        pan.ap = Ap.ON
        state()
        engine.on(ui = false, net = true)
        advance(600_000)
        assertEquals(State.ON, state().state)
        assertEquals(emptyList<String>(), pan.log)
    }

    @Test fun notDuringACallButAfterIt() {
        on()
        call = true
        advance(120_000)
        assertEquals(State.ON, engine.report().state)
        call = false
        advance(10_000)
        assertEquals(Failure.UNDONE, state().failure)
    }

    @Test fun whatDoesNotGoOffIsTriedAgain() {
        on()
        pan.stuck = true
        advance(90_000)
        assertTrue("${engine.report().state}", engine.report().state in setOf(State.ON, State.STOPPING))
        assertTrue(pan.log.count { it == "stop" } > 1)
        pan.stuck = false
        advance(20_000)
        assertEquals(Failure.UNDONE, state().failure)
    }

    @Test fun offByTheUserEndsTheNet() {
        on()
        engine.off()
        advance(5_000)
        assertEquals(State.OFF, state().state)
        assertNull(file)
        on()
        pan.ap = Ap.OFF // in Android's own page
        advance(70_000)
        assertEquals("and that is no failure", State.OFF, state().state)
        assertNull(file)
    }

    @Test fun aStartThatFailsLeavesNothing() {
        netted = true
        pan.code = 2
        engine.on(ui = false, net = true)
        advance(1_000)
        val failed = engine.report()
        assertEquals(State.FAILED to Failure.BLUETOOTH, failed.state to failed.failure)
        assertNull(file)
        assertEquals(Failure.CARRIER, ShareEngine.bluetoothFailureOf(11))
        assertEquals(Failure.NOT_ALLOWED, ShareEngine.bluetoothFailureOf(14))
        assertEquals(Failure.BLUETOOTH, ShareEngine.bluetoothFailureOf(5))
        assertEquals("of Wi-Fi it says nothing", Failure.OTHER, ShareEngine.failureOf(2))
    }

    @Test fun itHoldsWhenTheServerStartsAgain() {
        on()
        due.clear()
        engine = engine().also { it.recover() }
        advance(30_000)
        assertEquals(State.ON, state().state)
        advance(40_000)
        assertEquals(Failure.UNDONE, state().failure)
    }

    @Test fun theServerEndsAndLeavesNothingUnproven() {
        on()
        engine.end()
        assertEquals(Ap.OFF, pan.ap)
        assertNull(file)
        engine = engine()
        on()
        advance(6_000)
        engine.seen()
        advance(0)
        engine.end()
        assertEquals("what is proven stays", Ap.ON, pan.ap)
    }

    // ------------------------------------------------------------ what Android says

    private val states = PanState { dump -> ControlCommands.bluetoothOn(dump) }
    private fun dump(vararg lines: String) = (listOf("Bluetooth Status", "  enabled: true", "  state: ON") + lines).joinToString("\n")

    @Test fun whatWasToldCountsUntilAReportIsUnderstood() {
        assertEquals(Ap.OFF, states.read(null))
        states.told = true
        assertEquals(Ap.ON, states.read(null))
        assertEquals(Ap.ON, states.read(dump("Profile: PanService", "  mMaxPanDevices: 5")))
        assertEquals("a report that has never said on proves nothing", Ap.ON, states.read(dump("  mTetherOn: false")))
        assertEquals(Ap.ON, states.read(dump("  mTetherOn: true")))
        assertEquals("now it does", Ap.OFF, states.read(dump("  mTetherOn: false")))
        states.told = false
        assertEquals("switched on in Android's own page", Ap.ON, states.read(dump("  mIsTetheringOn: true")))
    }

    @Test fun bluetoothOffAndAnInterface() {
        states.told = true
        assertEquals(Ap.OFF, states.read("  enabled: false\n  state: OFF\n"))
        assertEquals("that is forgotten", Ap.OFF, states.read(null))
        states.shared = true
        assertEquals("a device is there", Ap.ON, states.read(dump()))
    }

    @Test fun theNamesOfInterfaces() {
        for (name in listOf("bt-pan", "bnep0", "bnep")) assertTrue(name, AndroidSharing.bluetoothInterface(name))
        for (name in listOf("wlan0", "swlan0", "rndis0", "rmnet0", "", "bt-pan0x")) assertFalse(name, AndroidSharing.bluetoothInterface(name))
    }

    // ------------------------------------------------------------ the wire and the app

    private val token = Handshake.randomBytes(32)

    @Test fun overTheConnection() {
        val actions = FakeActions()
        val (a, b) = MemoryLink.pair(1)
        thread(isDaemon = true) { ServerSession(token, actions).run(FrameIo(b)) }
        val c = ClientSession.open(FrameIo(a), token)
        assertTrue(c.canShareBluetooth)
        assertEquals(State.UNKNOWN, c.bluetoothShare.shareState().state)
        actions.pan.queued.removeAt(0)()
        assertEquals(State.OFF, c.bluetoothShare.shareState().state)
        assertEquals(State.STARTING, c.bluetoothShare.shareOn(ui = false).state)
        assertEquals(State.STARTING, c.bluetoothShare.shareSeen().state)
        actions.pan.queued[0]()
        assertEquals(listOf(0 to false), actions.pan.starts)
        assertEquals("the hotspot is another one", 0, actions.hotspot.starts.size)
        assertEquals(State.STOPPING, c.bluetoothShare.shareOff().state)
        c.ping()
        assertEquals(60, ShareReport.decode(ShareReport(State.ON, undoS = 60).encode()).undoS)
    }

    @Test fun anOlderAppCannotAskAndAnUnknownActionKeepsTheSession() {
        fun session(version: Int): ServerSession {
            val session = ServerSession(token, FakeActions())
            val hello = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, version, ByteArray(32)))
            val ok = session.onFrame(hello)
            session.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, hello.payload, ok.payload[0].toInt(), ok.payload.copyOfRange(1, 33))))
            return session
        }
        for (type in listOf(MsgType.BLUETOOTH_SHARE, MsgType.NETWORK_MODES)) {
            assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(session(8).onFrame(Frame(type, 1, ByteArray(type.payload.first)))).code)
        }
        val now = session(9)
        assertEquals(ErrorCode.FAILED, RemoteError.of(now.onFrame(Frame(MsgType.BLUETOOTH_SHARE, 1, byteArrayOf(9)))).code)
        assertEquals(MsgType.NETWORK_MODES_OK, now.onFrame(Frame(MsgType.NETWORK_MODES, 2)).type)
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.BLUETOOTH_SHARE, 1, ByteArray(3)) }
    }

    /** Both ways in the app, with a server that does what it is told at once. */
    private inner class World(val name: String) : SharingControl.World, ShareRequests {
        var server = State.OFF
        var undo = 0
        val asked = ArrayList<String>()
        override val connected = true
        override fun ask(request: (ShareRequests) -> ShareReport, then: (ShareReport?) -> Unit) = later(10) { then(request(this)) }
        override fun shareState() = ShareReport(server, undoS = undo, clients = 1)
        override fun shareOn(ui: Boolean): ShareReport {
            asked += "on $ui"
            server = State.ON
            undo = if (ui) 0 else 60
            return shareState()
        }

        override fun shareOff(): ShareReport {
            asked += "off"
            server = State.OFF
            undo = 0
            return shareState()
        }

        override fun shareSeen(): ShareReport {
            asked += "seen"
            undo = 0
            return shareState()
        }

        override fun hotspotOn() = false
        override fun internet() = SharingState.Internet.MOBILE
        override fun mayDropWifi() = false
        override fun later(delayMs: Long, action: () -> Unit) {
            due += Due(now + delayMs, action)
        }

        override fun changed() = Unit
        override fun hold(on: Boolean) = Unit
        override fun nowMs() = now
        override var minutes = 30
        override var deadlineMs: Long? = null
    }

    @Test fun bothWaysForTheIphone() {
        val wifi = World("wifi")
        val bluetooth = World("bluetooth")
        val vpn = VpnSharing.newBuilder().setState(VpnSharing.State.NO_VPN).build()
        val ways = SharingWays(SharingControl(wifi), SharingControl(bluetooth), { "Phone" }) { vpn }
        ways.look()
        advance(1_000)
        ways.switchBluetooth(true)
        assertEquals("at once", SharingState.State.STARTING, ways.state().bluetooth.state)
        advance(2_000)
        val state = ways.state()
        assertEquals(listOf(SharingState.State.ON, 60, "Phone", 1), state.bluetooth.run { listOf(this.state, undoInS, name, clients) })
        assertEquals("the same timer", true, state.bluetooth.endsInS in 1_790..1_800)
        assertEquals(SharingState.State.OFF to vpn, state.state to state.vpn)
        assertEquals(emptyList<String>(), wifi.asked)
        ways.seen()
        advance(100)
        assertEquals(0, ways.state().bluetooth.undoInS)
        ways.seen()
        advance(100)
        assertEquals("asked for once", listOf("on false", "seen"), bluetooth.asked)
        now = bluetooth.deadlineMs!!
        ways.onTimer()
        advance(1_000)
        assertEquals(listOf("on false", "seen", "off"), bluetooth.asked)
        assertEquals(SharingState.State.OFF, ways.state().bluetooth.state)
    }
}
