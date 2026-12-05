package dev.simbridge.link.several

import dev.simbridge.link.FakeSender
import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeStore
import dev.simbridge.link.LinkHub
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.controls.ControlDesk
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.harness.FakeControls
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.harness.FakeSharing
import dev.simbridge.link.sendSms
import dev.simbridge.link.sharing.SharingDesk
import dev.simbridge.link.sms
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.AnswerCall
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.Owner
import dev.simbridge.protocol.v1.CallState.State
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlRequest
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.ElsewhereRequest
import dev.simbridge.protocol.v1.EndCall
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.HoldCall
import dev.simbridge.protocol.v1.MarkThreadRead
import dev.simbridge.protocol.v1.MoveCall
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.RowRef
import dev.simbridge.protocol.v1.SendDtmf
import dev.simbridge.protocol.v1.SetMuted
import dev.simbridge.protocol.v1.SharingRequest
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.SmsMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors

/** Two devices paired with one SIM phone at once (several.md): the real hub, call center and desks, the devices as sessions. */
class SeveralDevicesTest {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val todo = ArrayList<() -> Unit>()
    @Volatile private var now = 0L
    private val log = ArrayList<String>()
    private val uplink = ArrayList<Pair<String, Boolean>>()
    private val owners = ArrayList<Pair<String, String?>>()
    private val phone = FakePhone(after = { _, action -> todo += action }, out = { log += it })
    private val calls = CallCenter(phone, { 0 }, { 0 }, { _, action -> todo += action }, muteUplink = { id, on -> uplink += id to on }).also {
        phone.center = it
        it.onOwner = { id, peer -> owners += id to peer }
    }
    private val store = FakeStore()
    private val sender = FakeSender()
    private val outgoing = OutgoingSms(sender, File(tempDir(), "outgoing"))
    private val controls: FakeControls = FakeControls(after = { _, action -> todo += action }, changed = { hub.onDesk(controlDesk::onChanged) })
    private val controlDesk: ControlDesk = ControlDesk({ controls }, AtomicTextFile(File(tempDir(), "restarts")), { now }, { now }, { _, action -> todo += action })
    private val sharing = FakeSharing(after = { _, action -> todo += action })
    private val hub: LinkHub = LinkHub(
        executor, store, IncomingSms(store, MapWatermarks()), outgoing,
        object : SimSource { override fun current(): SimList = SimList.getDefaultInstance() },
        object : DeviceStatusSource { override fun current(): DeviceStatus = DeviceStatus.getDefaultInstance() },
        calls, sharing = SharingDesk({ sharing }, { now }, { _, action -> todo += action }), desks = listOf(controlDesk), elsewhere = ElsewhereDesk(store),
    )

    /** The iPhone and the second Android phone. */
    private val a = FakeSession(TransportKind.TCP)
    private val b = FakeSession(TransportKind.GATT)

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun onHub(action: () -> Unit = {}) {
        executor.submit { action() }.get()
    }

    /** What Android does a moment later. */
    private fun pass() = onHub {
        while (todo.isNotEmpty()) {
            now += 1_000
            todo.removeAt(0)()
        }
    }

    private fun open(vararg sessions: FakeSession) = onHub {
        phone.start()
        for (s in sessions) {
            hub.onSessionOpened(s)
            hub.onActiveChanged(s.peerStaticKey, s)
        }
    }

    /** Null: Ack. */
    private fun ask(session: FakeSession, build: Envelope.Builder.() -> Unit): Code? {
        val request = session.request(id = 77, build = build)
        onHub { hub.onRequest(request) }
        val reply = session.sent.last { it.inReplyTo == 77L }
        session.sent.remove(reply)
        return if (reply.hasAck() || !reply.hasError()) null else reply.error.code
    }

    private fun answer(s: FakeSession, id: String) = ask(s) { answerCall = AnswerCall.newBuilder().setCallId(id).build() }
    private fun states(s: FakeSession) = s.sent.filter { it.hasCallState() }.map { it.callState }
    private fun last(s: FakeSession) = states(s).last()
    private fun ringing(): String {
        onHub { phone.ring() }
        val id = last(a).callId
        assertEquals(Owner.OWNER_NONE, last(a).owner)
        assertEquals(Owner.OWNER_NONE, last(b).owner)
        return id
    }

    @Test
    fun `when both answer at once the first has the call and the other is told so before its answer`() {
        open(a, b)
        val id = ringing()
        assertNull(answer(a, id))
        assertEquals(State.RINGING to Owner.OWNER_OTHER, last(b).state to last(b).owner)
        assertEquals(Owner.OWNER_YOU, last(a).owner)
        assertEquals(Code.BUSY, answer(b, id))
        // And again, once Android has answered.
        pass()
        assertEquals(State.ACTIVE to Owner.OWNER_YOU, last(a).state to last(a).owner)
        assertEquals(State.ACTIVE to Owner.OWNER_OTHER, last(b).state to last(b).owner)
        assertEquals(Code.BUSY, answer(b, id))
        assertNull("the owner may repeat it", answer(a, id))
        assertEquals(1, log.count { it == "PHONE answer 1" })
        // A new session hears the same in its snapshot.
        val again = FakeSession(TransportKind.TCP, b.peerStaticKey)
        onHub { hub.onSessionOpened(again) }
        assertEquals(Owner.OWNER_OTHER, again.sent.first().callSnapshot.callsList.single().owner)
        for (s in listOf(a, b)) {
            val sequences = states(s).map { it.sequence }
            assertEquals("every change is a new sequence", sequences.sorted().distinct(), sequences)
        }
    }

    @Test
    fun `continue here takes the call from the other device, which is told, and the call goes on`() {
        open(a, b)
        val id = ringing()
        answer(a, id)
        pass()
        assertNull(ask(a) { setMuted = SetMuted.newBuilder().setCallId(id).setMuted(true).build() })
        assertNull(ask(b) { moveCall = MoveCall.newBuilder().setCallId(id).setTarget(MoveCall.Target.REMOTE).build() })
        assertEquals(Owner.OWNER_OTHER, last(a).owner)
        assertEquals(Owner.OWNER_YOU, last(b).owner)
        assertEquals(State.ACTIVE, last(a).state)
        assertTrue("never hung up", log.none { it.startsWith("PHONE end") })
        assertEquals("the mute was the other device's", id to false, uplink.last())
        assertEquals(id to calls.ownerOf(id), owners.last())
        // And back: the first may take it again.
        assertNull(ask(a) { moveCall = MoveCall.newBuilder().setCallId(id).setTarget(MoveCall.Target.REMOTE).build() })
        assertEquals(Owner.OWNER_YOU, last(a).owner)
        assertEquals(Owner.OWNER_OTHER, last(b).owner)
    }

    @Test
    fun `only the device that has the call changes it, but any may hang up`() {
        open(a, b)
        val id = ringing()
        answer(a, id)
        pass()
        assertEquals(Code.BUSY, ask(b) { setMuted = SetMuted.newBuilder().setCallId(id).setMuted(true).build() })
        assertEquals(Code.BUSY, ask(b) { sendDtmf = SendDtmf.newBuilder().setCallId(id).setDigits("1").build() })
        assertEquals(Code.BUSY, ask(b) { holdCall = HoldCall.newBuilder().setCallId(id).setHeld(true).build() })
        assertEquals(Code.BUSY, ask(b) { moveCall = MoveCall.newBuilder().setCallId(id).setTarget(MoveCall.Target.PHONE).build() })
        assertTrue(log.none { it.startsWith("PHONE muted") || it.startsWith("PHONE hold") || it.startsWith("PHONE tone") })
        assertTrue(uplink.isEmpty())
        // A second call is not answered over the first device's call.
        onHub { phone.ring(number = "+15550102") }
        val second = last(b).callId
        assertEquals(Code.BUSY, ask(b) { answerCall = AnswerCall.newBuilder().setCallId(second).setHoldOthers(true).build() })
        assertEquals(null, ask(b) { rejectCall = RejectCall.newBuilder().setCallId(second).build() })
        pass()
        assertNull(ask(b) { endCall = EndCall.newBuilder().setCallId(id).build() })
        pass()
        assertEquals(State.ENDED, last(a).state)
        assertEquals(Owner.OWNER_YOU, last(a).owner)
        assertEquals(null, calls.ownerOf(id))
    }

    @Test
    fun `a ringing call that one device answered is not rejected by the other`() {
        open(a, b)
        val id = ringing()
        answer(a, id)
        assertEquals(Code.INVALID_ARGUMENT, ask(b) { rejectCall = RejectCall.newBuilder().setCallId(id).build() })
        assertTrue(log.none { it.startsWith("PHONE reject") })
    }

    @Test
    fun `given to the phone, the call has no owner, and any device may take it`() {
        open(a, b)
        val id = ringing()
        answer(a, id)
        pass()
        assertNull(ask(a) { moveCall = MoveCall.newBuilder().setCallId(id).setTarget(MoveCall.Target.PHONE).build() })
        assertTrue(last(b).onPhone)
        assertEquals(Owner.OWNER_NONE, last(b).owner)
        assertEquals(Owner.OWNER_NONE, last(a).owner)
        assertNull(ask(b) { moveCall = MoveCall.newBuilder().setCallId(id).setTarget(MoveCall.Target.REMOTE).build() })
        assertEquals(false to Owner.OWNER_YOU, last(b).onPhone to last(b).owner)
        assertEquals(Owner.OWNER_OTHER, last(a).owner)
    }

    @Test
    fun `a call placed by one device is its own from the first state`() {
        open(a, b)
        assertNull(ask(b) { placeCall = dev.simbridge.protocol.v1.PlaceCall.newBuilder().setAddress("+15550123").setClientCallId("placed-1").setSubscriptionId(1).build() })
        pass()
        val first = states(b).first()
        assertEquals("placed-1", first.clientCallId)
        assertEquals(Owner.OWNER_YOU, first.owner)
        assertEquals(Owner.OWNER_OTHER, states(a).first().owner)
    }

    @Test
    fun `a text sent from one device reaches the others that asked, at once`() {
        val c = FakeSession(TransportKind.TCP)
        open(a, b, c)
        for (s in listOf(a, b)) assertNull(ask(s) { elsewhereRequest = ElsewhereRequest.getDefaultInstance() })
        assertNull(ask(a) { sendSms = sendSms("from-a", body = "hello") })
        val sent = sender.sent.single()
        store.rows += sms(40, body = "hello", box = SmsMessage.Box.SENT)
        onHub { hub.onPartSent(sent.token, 0, 0, 40) }
        onHub()
        assertEquals(listOf(40L), b.sent.filter { it.hasElsewhere() }.map { it.elsewhere.sent.id })
        assertEquals(SmsMessage.Box.SENT, b.sent.single { it.hasElsewhere() }.elsewhere.sent.box)
        assertTrue("not to the sender", a.sent.none { it.hasElsewhere() })
        assertTrue("not to one that did not ask", c.sent.none { it.hasElsewhere() })
        assertEquals("needs no Ack", 0L, b.sent.single { it.hasElsewhere() }.inReplyTo)
        // Delivered is no news for them.
        onHub { hub.onPartDelivered(sent.token, 0, true) }
        onHub()
        assertEquals(1, b.sent.count { it.hasElsewhere() })
    }

    @Test
    fun `a conversation read on one device is read on the others, whatever this phone may do`() {
        open(a, b)
        for (s in listOf(a, b)) ask(s) { elsewhereRequest = ElsewhereRequest.getDefaultInstance() }
        val mark = MarkThreadRead.newBuilder().setThreadId(3).setSms(RowRef.newBuilder().setId(9).setDateMs(9_000)).build()
        // This hub has no rows desk: the phone itself is not changed, and says so.
        assertEquals(Code.UNSUPPORTED, ask(a) { markThreadRead = mark })
        assertEquals(listOf(mark), b.sent.filter { it.hasElsewhere() }.map { it.elsewhere.read })
        assertTrue(a.sent.none { it.hasElsewhere() })
        // Without a bound it is nothing.
        ask(a) { markThreadRead = MarkThreadRead.newBuilder().setThreadId(3).build() }
        assertEquals(1, b.sent.count { it.hasElsewhere() })
        // A closed session hears nothing more.
        onHub {
            b.isOpen = false
            hub.onSessionClosed(b, CloseReason.PEER_CLOSED)
        }
        ask(a) { markThreadRead = mark }
        assertEquals(1, b.sent.count { it.hasElsewhere() })
    }

    @Test
    fun `a switch changed on one device is told to the others at once, and the latest wins`() {
        open(a, b)
        for (s in listOf(a, b)) {
            assertNull(ask(s) { controlRequest = ControlRequest.newBuilder().setAction(ControlRequest.Action.GET).build() })
            assertNull(ask(s) { sharingRequest = SharingRequest.newBuilder().setAction(SharingRequest.Action.GET).build() })
        }
        now += 2_000
        assertNull(ask(a) { controlRequest = ControlRequest.newBuilder().setAction(ControlRequest.Action.SET).setControl(Control.SOUND_MODE).setValue(1).build() })
        val told = b.sent.last { it.hasControlState() && it.inReplyTo == 0L }.controlState
        assertTrue("b hears at once that it is under way", told.itemsList.single { it.control == Control.SOUND_MODE }.working)
        pass()
        onHub()
        assertEquals(1, b.sent.last { it.hasControlState() }.controlState.itemsList.single { it.control == Control.SOUND_MODE }.value)
        assertNull(ask(b) { controlRequest = ControlRequest.newBuilder().setAction(ControlRequest.Action.SET).setControl(Control.SOUND_MODE).setValue(2).build() })
        pass()
        onHub()
        assertEquals("the latest", 2, controls.items().single { it.control == Control.SOUND_MODE }.value)
        for (s in listOf(a, b)) assertEquals(2, s.sent.last { it.hasControlState() }.controlState.itemsList.single { it.control == Control.SOUND_MODE }.value)
        // The same for internet sharing.
        now += 2_000
        assertNull(ask(b) { sharingRequest = SharingRequest.newBuilder().setAction(SharingRequest.Action.ON).build() })
        assertTrue(a.sent.any { it.hasSharingState() && it.inReplyTo == 0L })
    }

    @Test
    fun `a call ends for both, with the owner it had`() {
        open(a, b)
        val id = ringing()
        answer(a, id)
        pass()
        onHub { phone.finish(1, CallState.EndReason.REMOTE) }
        assertEquals(State.ENDED to Owner.OWNER_YOU, last(a).state to last(a).owner)
        assertEquals(State.ENDED to Owner.OWNER_OTHER, last(b).state to last(b).owner)
        assertEquals(id to null, owners.last())
    }
}
