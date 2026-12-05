package dev.simbridge.link.sharing

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeSharing
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.SharingRequest
import dev.simbridge.protocol.v1.SharingRequest.Action
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SharingState.State
import dev.simbridge.protocol.v1.VpnSharing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharingDeskTest {
    private val time = FakeTime()
    private val phone: FakeSharing = FakeSharing(after = time::later, changed = { if (told) desk.onChanged() })
    private var told = true
    private var there = true
    private val desk: SharingDesk by lazy { SharingDesk({ phone.takeIf { there } }, { time.now }, time::later) }
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    private fun active(s: FakeSession?) = desk.onActiveChanged(ip.peerStaticKey, s)

    private fun send(action: Action, s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(5) { sharingRequest = SharingRequest.newBuilder().setAction(action).build() })
        return s.sent.last { it.inReplyTo == 5L }
    }

    private fun FakeSession.pushed(): List<SharingState> = sent.filter { it.hasSharingState() && it.inReplyTo == 0L }.map { it.sharingState }

    @Test
    fun `on and off, with every state in between`() {
        active(ip)
        assertEquals(State.OFF, send(Action.GET).sharingState.state)
        time.advance(5_000)
        assertEquals(State.STARTING, send(Action.ON).sharingState.state)
        time.advance(5_000)
        assertEquals(State.ON, ip.pushed().last().state)
        assertEquals("Harness hotspot", ip.pushed().last().ssid)
        assertEquals(State.STOPPING, send(Action.OFF).sharingState.state)
        time.advance(5_000)
        assertEquals(State.OFF, ip.pushed().last().state)
        assertEquals(listOf(true, false), phone.switches)
    }

    @Test
    fun `Bluetooth is a switch of its own, and a question is the proof`() {
        active(ip)
        assertEquals(State.OFF, send(Action.GET).sharingState.bluetooth.state)
        val on = send(Action.BLUETOOTH_ON).sharingState
        assertEquals(State.ON to 60, on.bluetooth.state to on.bluetooth.undoInS)
        assertEquals("the hotspot is not touched", State.OFF, on.state)
        val proofs = phone.proofs
        assertEquals(0, send(Action.GET).sharingState.bluetooth.undoInS)
        assertEquals(proofs + 1, phone.proofs)
        time.advance(5_000)
        ip.sent.clear()
        phone.bluetooth { setUndoInS(59) }
        time.advance(2_000)
        phone.bluetooth { setUndoInS(40) }
        time.advance(2_000)
        assertEquals("a countdown is no news", 1, ip.pushed().size)
        send(Action.BLUETOOTH_OFF)
        assertEquals(listOf(true, false) to emptyList<Boolean>(), phone.bluetoothSwitches to phone.switches)
        repeat(8) { send(Action.BLUETOOTH_ON) }
        assertEquals("both count together", Code.BUSY, send(Action.ON).error.code)
    }

    @Test
    fun `the state of the VPN goes along`() {
        active(ip)
        send(Action.GET)
        time.advance(5_000)
        phone.vpn { setState(VpnSharing.State.ON).setPacUrl("http://192.168.43.1:8787/proxy.pac") }
        assertEquals("http://192.168.43.1:8787/proxy.pac", ip.pushed().last().vpn.pacUrl)
    }

    @Test
    fun `a failure is a state with its reason`() {
        active(ip)
        phone.command(listOf("next", "carrier"))
        send(Action.ON)
        time.advance(5_000)
        assertEquals(State.FAILED, ip.pushed().last().state)
        assertEquals(SharingState.Failure.CARRIER, ip.pushed().last().failure)
        assertEquals(State.FAILED, send(Action.GET).sharingState.state)
    }

    @Test
    fun `an iPhone that never asked on this session is told nothing`() {
        active(ip)
        phone.command(listOf("on"))
        time.advance(5_000)
        assertEquals(emptyList<Envelope>(), ip.sent)
        send(Action.GET)
        active(ble) // the active session changed, and nothing was asked there
        phone.command(listOf("off"))
        time.advance(5_000)
        assertEquals(emptyList<SharingState>(), ip.pushed() + ble.pushed())
        send(Action.GET, ble)
        phone.command(listOf("on"))
        time.advance(5_000)
        assertEquals(listOf(State.ON), ble.pushed().map { it.state })
        assertEquals(emptyList<SharingState>(), ip.pushed())
    }

    @Test
    fun `one a second, and the last state is never left out`() {
        active(ip)
        send(Action.GET)
        time.advance(10_000)
        for (n in 1..50) {
            phone.command(listOf("clients", "$n"))
            time.advance(100)
        }
        time.advance(2_000)
        assertTrue("${ip.pushed().size}", ip.pushed().size in 5..7)
        assertEquals(50, ip.pushed().last().clients)
        val before = ip.sent.size
        desk.onChanged()
        time.advance(5_000)
        assertEquals("nothing changed", before, ip.sent.size)
    }

    @Test
    fun `a change and its reversal within the second are not sent`() {
        active(ip)
        send(Action.GET)
        phone.command(listOf("clients", "1"))
        phone.command(listOf("clients", "0"))
        time.advance(5_000)
        assertEquals(emptyList<SharingState>(), ip.pushed())
    }

    @Test
    fun `the seconds of a timer are not changes`() {
        active(ip)
        phone.command(listOf("ends", "100"))
        send(Action.GET)
        time.advance(5_000)
        phone.command(listOf("ends", "90"))
        time.advance(5_000)
        assertEquals(0, ip.pushed().size)
        phone.command(listOf("ends", "0"))
        time.advance(5_000)
        assertEquals(1, ip.pushed().size)
    }

    @Test
    fun `ten switches a minute, asking is free`() {
        repeat(10) { assertTrue(send(if (it % 2 == 0) Action.ON else Action.OFF).hasSharingState()) }
        assertEquals(Code.BUSY, send(Action.ON).error.code)
        assertEquals(Code.BUSY, send(Action.OFF, ble).error.code) // the same iPhone
        assertTrue(send(Action.ON, FakeSession()).hasSharingState())
        repeat(50) { assertTrue(send(Action.GET).hasSharingState()) }
        time.advance(60_000)
        assertTrue(send(Action.OFF).hasSharingState())
    }

    @Test
    fun `unknown actions, and a phone without this`() {
        assertEquals(Code.INVALID_ARGUMENT, send(Action.ACTION_UNSPECIFIED).error.code)
        desk.onRequest(ip.request(6) { sharingRequest = SharingRequest.newBuilder().setActionValue(99).build() })
        assertEquals(Code.INVALID_ARGUMENT, ip.sent.last().error.code)
        assertTrue(phone.switches.isEmpty())
        there = false
        assertEquals(Code.UNSUPPORTED, send(Action.GET).error.code)
    }

    @Test
    fun `the phone looks only while somebody asked`() {
        assertFalse(phone.watched)
        active(ip)
        send(Action.GET)
        assertTrue(phone.watched)
        send(Action.GET, ble)
        desk.onClosed(ip)
        assertTrue(phone.watched)
        desk.onClosed(ble)
        assertFalse(phone.watched)
        assertEquals(2, phone.looks)
    }

    @Test
    fun `a session that ended while a message waited gets nothing`() {
        active(ip)
        send(Action.GET)
        phone.command(listOf("clients", "3"))
        ip.isOpen = false
        desk.onClosed(ip)
        active(null)
        time.advance(5_000)
        assertEquals(0, ip.pushed().size)
        desk.onRequest(ip.request(9) { sharingRequest = SharingRequest.newBuilder().setAction(Action.GET).build() })
        assertFalse("its end was heard of before", phone.watched)
    }
}
