package dev.simbridge.link.controls

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeControls
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.protocol.v1.ControlRequest
import dev.simbridge.protocol.v1.ControlRequest.Action
import dev.simbridge.protocol.v1.ControlState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ControlDeskTest {
    @get:Rule val folder = TemporaryFolder()
    private val time = FakeTime()
    private var wall = 1_795_400_000_000L
    private val file by lazy { File(folder.root, "restarts") }
    private var desk: ControlDesk? = null
    private var there = true
    private val phone: FakeControls = FakeControls(time::later, changed = { desk().onChanged() })
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)

    /** As after a start of the process, when there is none. */
    private fun desk(): ControlDesk = desk ?: ControlDesk({ phone.takeIf { there } }, AtomicTextFile(file), { time.now }, { wall }, time::later).also {
        desk = it
        it.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun send(action: Action, control: Control = Control.CONTROL_UNSPECIFIED, value: Int = 0, s: FakeSession = ip, id: String = ""): Envelope {
        desk().onRequest(s.request(5) { controlRequest = ControlRequest.newBuilder().setAction(action).setControl(control).setValue(value).setClientId(id).build() })
        return s.sent.last().also { assertEquals(5L, it.inReplyTo) }
    }

    private fun get(s: FakeSession = ip): ControlState = send(Action.GET, s = s).controlState
    private fun set(control: Control, value: Int, s: FakeSession = ip, id: String = ""): Envelope = send(Action.SET, control, value, s, id)
    private fun FakeSession.pushed(): List<ControlState> = sent.filter { it.hasControlState() && it.inReplyTo == 0L }.map { it.controlState }
    private fun ControlState.item(control: Control) = itemsList.single { it.control == control }

    @Test
    fun `every control is in the answer, and a wish is answered before it is done`() {
        assertEquals(Control.values().size - 2, get().itemsCount)
        val answer = set(Control.FLASHLIGHT, 1).controlState
        assertTrue(answer.allowed)
        assertTrue(answer.item(Control.FLASHLIGHT).working)
        assertEquals("what was read, not what was asked for", 0, answer.item(Control.FLASHLIGHT).value)
        time.advance(2_000)
        val done = ip.pushed().last().item(Control.FLASHLIGHT)
        assertEquals(1, done.value)
        assertFalse(done.working)
        assertEquals(0, time.waiting)
    }

    @Test
    fun `switched off here - the state says it, nothing is done and it is no error`() {
        phone.allowed = false
        for (answer in listOf(get(), set(Control.FLASHLIGHT, 1).controlState, set(Control.RESTART, 1, id = "a").controlState)) {
            assertFalse(answer.allowed)
            assertEquals(0, answer.itemsCount)
            assertEquals(Reason.REASON_UNSPECIFIED, answer.refused)
        }
        assertEquals(emptyList<Any>(), phone.begun)
        assertFalse(file.exists())
        time.advance(5_000)
        phone.allowed = true
        desk().onChanged()
        assertTrue("and when that changes", ip.pushed().last().allowed)
    }

    @Test
    fun `an R that has none of it, and what nobody understands`() {
        there = false
        assertEquals(Code.UNSUPPORTED, send(Action.GET).error.code)
        there = true
        assertEquals(Code.INVALID_ARGUMENT, send(Action.ACTION_UNSPECIFIED).error.code)
        assertEquals(Code.INVALID_ARGUMENT, set(Control.CONTROL_UNSPECIFIED, 1).error.code)
        desk().onRequest(ip.request(5) { controlRequest = ControlRequest.newBuilder().setAction(Action.SET).setControlValue(99).setValue(1).build() })
        assertEquals(Code.INVALID_ARGUMENT, ip.sent.last().error.code)
    }

    @Test
    fun `values that a control does not have`() {
        val bad = listOf(
            Control.AIRPLANE_MODE to 2, Control.WIFI to -1, Control.SOUND_MODE to 3, Control.RING_VOLUME to 0, Control.RING_VOLUME to 16, Control.DATA_SIM to 0,
            Control.NETWORK_MODE_1 to 0, Control.NETWORK_MODE_1 to 1, Control.NETWORK_MODE_2 to 6, Control.SCREEN to 1, Control.MEDIA to 0, Control.MEDIA to 4, Control.RESTART to 0,
        )
        for ((control, value) in bad) assertEquals("$control $value", Code.INVALID_ARGUMENT, set(control, value, id = "x").error.code)
        for (id in listOf("", "a b", "x".repeat(65))) assertEquals(Code.INVALID_ARGUMENT, set(Control.RESTART, 1, id = id).error.code)
        assertEquals(emptyList<Any>(), phone.begun)
    }

    @Test
    fun `what cannot be changed now is refused with the reason`() {
        phone.edit(Control.BATTERY_SAVER) { reason = Reason.CHARGING }
        assertEquals(Reason.CHARGING, set(Control.BATTERY_SAVER, 1).controlState.refused)
        assertEquals("the answer to a question has none", Reason.REASON_UNSPECIFIED, get().refused)
        assertEquals(emptyList<Any>(), phone.begun)
    }

    @Test
    fun `a network mode is one of what this phone has`() {
        phone.edit(Control.NETWORK_MODE_2) { clearOptions().addAllOptions(listOf(4, 2)) }
        assertEquals(Code.INVALID_ARGUMENT, set(Control.NETWORK_MODE_2, 3).error.code)
        assertTrue(set(Control.NETWORK_MODE_2, 4).controlState.item(Control.NETWORK_MODE_2).working)
        time.advance(2_000)
        val done = ip.pushed().last()
        assertEquals(listOf(4, 60), listOf(done.item(Control.NETWORK_MODE_2).value, done.item(Control.NETWORK_MODE_2).undoInS))
        assertEquals("each SIM for itself", 5, done.item(Control.NETWORK_MODE_1).value)
        phone.edit(Control.NETWORK_MODE_1) { clearOptions().setReason(Reason.NOT_ON_THIS_PHONE) }
        assertEquals("nothing to choose", Code.INVALID_ARGUMENT, set(Control.NETWORK_MODE_1, 4).error.code)
    }

    @Test
    fun `Wi-Fi off only from a session over Bluetooth`() {
        assertEquals(Reason.NEEDS_BLUETOOTH, set(Control.WIFI, 0).controlState.refused)
        assertEquals(Reason.REASON_UNSPECIFIED, set(Control.WIFI, 1).controlState.refused)
        assertEquals(Reason.REASON_UNSPECIFIED, set(Control.WIFI, 0, ble).controlState.refused)
        assertEquals(listOf(Control.WIFI to 1, Control.WIFI to 0), phone.begun)
    }

    @Test
    fun `never in a call`() {
        get()
        desk().onCalls(true)
        assertEquals(Reason.IN_A_CALL, get().item(Control.AIRPLANE_MODE).reason)
        for (control in ControlsPort.NOT_IN_CALLS) assertEquals("$control", Reason.IN_A_CALL, set(control, if (control in ControlsPort.NETWORK_MODES) 4 else 1, id = "r").controlState.refused)
        assertEquals(emptyList<Any>(), phone.begun)
        assertFalse("a refused restart is not used up", file.exists())
        assertEquals(Reason.REASON_UNSPECIFIED, set(Control.DO_NOT_DISTURB, 1).controlState.refused)
        ip.sent.clear()
        time.advance(5_000)
        desk().onCalls(false)
        assertEquals(Reason.REASON_UNSPECIFIED, ip.pushed().last().item(Control.AIRPLANE_MODE).reason)
    }

    @Test
    fun `only who asked hears of it, on the active session and at most once a second`() {
        desk().onChanged()
        assertEquals(emptyList<Envelope>(), ip.sent)
        get()
        assertTrue(phone.watched)
        time.advance(10_000)
        for (n in 1..20) {
            phone.edit(Control.RING_VOLUME) { value = n }
            desk().onChanged()
            time.advance(200)
        }
        time.advance(5_000)
        assertTrue("${ip.pushed().size}", ip.pushed().size in 3..6)
        assertEquals(20, ip.pushed().last().item(Control.RING_VOLUME).value)
        val newer = FakeSession(key = ip.peerStaticKey)
        desk().onActiveChanged(ip.peerStaticKey, newer)
        phone.edit(Control.RING_VOLUME) { value = 1 }
        val before = ip.sent.size
        desk().onChanged()
        assertEquals(before, ip.sent.size)
        assertEquals(emptyList<Envelope>(), newer.sent)
        desk().onClosed(ip)
        assertFalse(phone.watched)
    }

    @Test
    fun `the screen, the music and a countdown are no news`() {
        get()
        phone.edit(Control.AIRPLANE_MODE) { undoInS = 60 }
        time.advance(5_000)
        desk().onChanged()
        assertEquals(60, ip.pushed().single().item(Control.AIRPLANE_MODE).undoInS)
        ip.sent.clear()
        phone.edit(Control.AIRPLANE_MODE) { undoInS = 59 }
        phone.edit(Control.SCREEN) { value = 0 }
        phone.edit(Control.MEDIA) { value = 1 }
        time.advance(5_000)
        desk().onChanged()
        assertEquals(emptyList<ControlState>(), ip.pushed())
        assertEquals("but whoever asks gets them", 1, get().item(Control.MEDIA).value)
    }

    @Test
    fun `a question is the proof, a wish is not`() {
        set(Control.FLASHLIGHT, 1)
        assertEquals(0, phone.proofs)
        get()
        assertEquals(1, phone.proofs)
    }

    @Test
    fun `not too often, but the way back is always open`() {
        repeat(12) {
            assertTrue(set(Control.AIRPLANE_MODE, 1).hasControlState())
            time.advance(5_000)
        }
        assertEquals(Code.BUSY, set(Control.MOBILE_DATA, 0).error.code)
        assertEquals(Code.BUSY, set(Control.AIRPLANE_MODE, 1).error.code)
        assertTrue(set(Control.AIRPLANE_MODE, 0).hasControlState())
        assertTrue(set(Control.WIFI, 1).hasControlState())
        val other = FakeSession()
        assertTrue("each iPhone for itself", set(Control.MOBILE_DATA, 0, other).hasControlState())
        time.advance(600_000)
        assertTrue(set(Control.MOBILE_DATA, 0).hasControlState())
        repeat(29) { set(Control.RING_VOLUME, 3) }
        assertEquals(Code.BUSY, set(Control.RING_VOLUME, 4).error.code)
        assertTrue("asking is free", send(Action.GET).hasControlState())
    }

    // ------------------------------------------------------------ restart

    @Test
    fun `a restart happens once, also when it is asked for again after it`() {
        assertTrue(set(Control.RESTART, 1, id = "one").hasControlState())
        assertTrue(set(Control.RESTART, 1, id = "one").hasControlState())
        desk = null // the phone restarted
        assertTrue(set(Control.RESTART, 1, id = "one").hasControlState())
        assertEquals(1, phone.begun.size)
    }

    @Test
    fun `twice an hour, over all iPhones and restarts of the phone`() {
        set(Control.RESTART, 1, id = "a")
        desk = null
        set(Control.RESTART, 1, FakeSession(), id = "b")
        desk = null
        assertEquals(Code.BUSY, set(Control.RESTART, 1, id = "c").error.code)
        wall -= 600_000 // somebody set the clock back
        assertEquals(Code.BUSY, set(Control.RESTART, 1, id = "c").error.code)
        wall += 600_000 + 3_600_000
        assertTrue(set(Control.RESTART, 1, id = "c").hasControlState())
        assertEquals(3, phone.begun.size)
    }

    @Test
    fun `what cannot be noted is not done`() {
        desk()
        file.mkdirs() // nothing can take its place
        File(file, "x").writeText("x")
        assertEquals(Code.INTERNAL, set(Control.RESTART, 1, id = "a").error.code)
        assertEquals(emptyList<Any>(), phone.begun)
    }

    @Test
    fun `only ids and times are on disk`() {
        set(Control.RESTART, 1, id = "only-this")
        assertEquals("only-this $wall\n", file.readText())
        file.writeText("torn\nx y\n\nkept 5\n")
        desk = null
        assertTrue(set(Control.RESTART, 1, id = "kept").hasControlState())
        assertEquals(1, phone.begun.size)
    }
}
