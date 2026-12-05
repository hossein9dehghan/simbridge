package dev.simbridge.link

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.call.LineState
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.harness.FakeCallLog
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.PairedPhone
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.AnswerCall
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CheckupRequest
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.EndCall
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Envelope.PayloadCase.CALL_SNAPSHOT
import dev.simbridge.protocol.v1.Envelope.PayloadCase.DEVICE_STATUS
import dev.simbridge.protocol.v1.Envelope.PayloadCase.SIM_LIST
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.PlaceCall
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.RingDevice
import dev.simbridge.protocol.v1.SendDtmf
import dev.simbridge.protocol.v1.SetMuted
import dev.simbridge.protocol.v1.SimList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors

/** Which session and which part of the hub gets each event. */
class LinkHubTest {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val store = FakeStore()
    private val marks = MapWatermarks()
    private val sender = FakeSender()
    private val log = File(tempDir(), "outgoing")
    @Volatile private var battery = 50
    @Volatile private var defaultSim = 1
    private val open = ArrayList<Map<String, Set<TransportKind>>>()
    private val ended = ArrayList<Pair<TransportKind, CloseReason>>()
    private val phone = FakePhone(after = { _, _ -> }, out = {})
    private val calls = CallCenter(phone, { 0 }, { 0 }, { _, _ -> }).also { phone.center = it }
    private val syncExecutor = Executors.newSingleThreadScheduledExecutor()
    private val callLog = FakeCallLog()
    private val callMarks = MapWatermarks()
    private val people = FakeContacts()
    private val heard = ArrayList<String>()
    private var expected = 0

    /** What a desk is told. */
    private val desk = object : RequestDesk {
        override val kind = Envelope.PayloadCase.RING_DEVICE
        override fun onRequest(request: LinkRequest) {
            request.ack()
        }
        override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
            heard += "active ${session?.kind}"
        }
        override fun onClosed(session: ControlSession) {
            heard += "closed ${session.kind}"
        }
        override fun onUnpaired(peerStaticKey: ByteArray) {
            heard += "unpaired"
        }
        override fun onCalls(live: Boolean) {
            heard += "calls $live"
        }
    }
    private val hub = LinkHub(
        executor, store, IncomingSms(store, marks), OutgoingSms(sender, log),
        object : SimSource { override fun current(): SimList = SimList.newBuilder().setDefaultSmsSubscriptionId(defaultSim).build() },
        object : DeviceStatusSource { override fun current(): DeviceStatus = DeviceStatus.newBuilder().setBatteryPercent(battery).build() },
        calls,
        object : LinkHub.Observer {
            override fun onSessions(byPeer: Map<String, Set<TransportKind>>) {
                open += byPeer
            }

            override fun onSoundExpected() {
                expected++
            }

            override fun onConnectionEnded(kind: TransportKind, reason: CloseReason) {
                ended += kind to reason
            }
        },
        PhoneSync(
            syncExecutor,
            CallLogSync(callLog, callMarks, { 0 }, { ms, action -> PhoneSync.later(syncExecutor, ms, action) }),
            ContactSync(people, AtomicTextFile(File(tempDir(), "contacts")), MapWatermarks(), { System.nanoTime() / 1_000_000 }, { ms, action -> PhoneSync.later(syncExecutor, ms, action) }, { 1 }, { true }, ContactSync.Limits(pushGapMs = 20, settleMs = 1)),
        ),
        desks = listOf(desk),
    )
    private val ble = FakeSession(TransportKind.GATT)
    private val ip = FakeSession(TransportKind.TCP, ble.peerStaticKey)
    private val key = ble.peerStaticKey

    @After
    fun tearDown() {
        executor.shutdownNow()
        syncExecutor.shutdownNow()
    }

    /** Runs on the hub's thread, as LinkServer's event executor does, and waits for everything posted before. */
    private fun onHub(action: () -> Unit = {}) {
        executor.submit { action() }.get()
        syncExecutor.submit {}.get()
    }

    private fun open(s: FakeSession, becomesActive: Boolean) = onHub {
        hub.onSessionOpened(s)
        if (becomesActive) hub.onActiveChanged(key, s)
    }

    private fun close(s: FakeSession, newActive: FakeSession?, changed: Boolean = true) = onHub {
        s.isOpen = false
        hub.onSessionClosed(s, CloseReason.PEER_CLOSED)
        if (changed) hub.onActiveChanged(key, newActive)
    }

    @Test
    fun `pairing fixes the starting point at once`() {
        store.rows += sms(1)
        onHub { hub.onPaired(key) }
        store.rows += sms(2) // before the session is announced
        open(ip, true)
        assertEquals(listOf(2L), ip.pushedSms().map { it.id })
    }

    @Test
    fun `desks hear of sessions, calls and unpairing, and get their requests`() {
        open(ble, true)
        onHub { hub.onRequest(ble.request { ringDevice = RingDevice.getDefaultInstance() }) }
        assertTrue(ble.sent.last().hasAck())
        onHub {
            phone.start()
            phone.ring()
            phone.ring(2)
            phone.finish(1, CallState.EndReason.MISSED)
        }
        assertEquals("calls true", heard.last())
        onHub { phone.finish(0, CallState.EndReason.MISSED) }
        assertEquals("calls false", heard.last())
        onHub { hub.onRequest(ble.request { checkupRequest = CheckupRequest.getDefaultInstance() }) }
        assertEquals("nobody's", Code.UNSUPPORTED, ble.sent.last().error.code)
        close(ble, null)
        hub.onUnpaired(key)
        onHub()
        assertEquals(listOf("active GATT", "closed GATT", "active null", "unpaired"), heard.filterNot { it.startsWith("calls") })
    }

    @Test
    fun `sound is expected when a call begins with an iPhone there, or an iPhone comes during one`() {
        onHub {
            phone.start()
            phone.ring()
        }
        assertEquals("nobody is there", 0, expected)
        open(ble, true)
        assertEquals(1, expected)
        onHub { phone.connect(0) }
        assertEquals("only its beginning", 1, expected)
        onHub { phone.finish(0, CallState.EndReason.REMOTE) }
        onHub { phone.ring() }
        assertEquals(2, expected)
        onHub { phone.finish(0, CallState.EndReason.MISSED) }
        onHub { phone.ring(1, "112") }
        assertEquals("not for help", 2, expected)
        open(ip, true)
        assertEquals(2, expected)
    }

    @Test
    fun `state goes to every new active session and to no other`() {
        open(ip, true)
        assertEquals(listOf(CALL_SNAPSHOT, SIM_LIST, DEVICE_STATUS), ip.sent.map { it.payloadCase })
        open(ble, false)
        assertEquals(listOf(CALL_SNAPSHOT), ble.take().map { it.payloadCase })
        battery = 49
        defaultSim = 2
        hub.onDeviceChanged()
        onHub()
        assertEquals(49, ip.sent.last().deviceStatus.batteryPercent)
        assertEquals(1, ip.sent.drop(3).count { it.hasSimList() })
        assertTrue(ble.sent.isEmpty())
        close(ip, ble)
        assertEquals(49, ble.sent[1].deviceStatus.batteryPercent)
        assertEquals(2, ble.sent[0].simList.defaultSmsSubscriptionId)
    }

    @Test
    fun `the screen learns which phone is connected how, and how connections ended`() {
        val other = FakeSession(TransportKind.GATT)
        open(ip, true)
        open(ble, false)
        onHub { hub.onSessionOpened(other) }
        close(ip, ble)
        onHub { hub.onConnectionClosed(TransportKind.TCP, CloseReason.IDLE_TIMEOUT) }
        val (a, b) = peerTag(key) to peerTag(other.peerStaticKey)
        val both = setOf(TransportKind.TCP, TransportKind.GATT)
        val gatt = setOf(TransportKind.GATT)
        assertEquals(listOf(mapOf(a to setOf(TransportKind.TCP)), mapOf(a to both), mapOf(a to both, b to gatt), mapOf(a to gatt, b to gatt)), open)
        assertEquals(listOf(TransportKind.TCP to CloseReason.IDLE_TIMEOUT), ended)
        assertEquals("the screen finds the phone by it", a, PairedPhone(key, 1).id)
    }

    @Test
    fun `a change that is undone while the phone was away for the first half reaches it`() {
        open(ip, true)
        hub.onDeviceChanged()
        onHub()
        close(ip, null)
        battery = 49 // nobody is connected
        hub.onDeviceChanged()
        onHub()
        open(ble, true)
        battery = 50 // what the hub said before ble was connected
        hub.onDeviceChanged()
        onHub()
        assertEquals(listOf(49, 50), ble.sent.filter { it.hasDeviceStatus() }.map { it.deviceStatus.batteryPercent })
    }

    @Test
    fun `a new phone does not hide a change from the first one, and nobody is told twice`() {
        open(ip, true)
        battery = 49
        val other = FakeSession()
        onHub {
            hub.onSessionOpened(other)
            hub.onActiveChanged(other.peerStaticKey, other)
        }
        repeat(2) { hub.onDeviceChanged() }
        onHub { battery = 48 }
        repeat(2) { hub.onDeviceChanged() }
        onHub()
        assertEquals(listOf(50, 49, 48), ip.sent.filter { it.hasDeviceStatus() }.map { it.deviceStatus.batteryPercent })
        assertEquals(listOf(49, 48), other.sent.filter { it.hasDeviceStatus() }.map { it.deviceStatus.batteryPercent })
        assertEquals(1, other.sent.count { it.hasSimList() })
    }

    @Test
    fun `unconfirmed pushes and status move when the active session closes`() {
        marks.map[peerTag(key)] = 0
        store.rows += sms(1)
        open(ip, true)
        open(ble, false)
        onHub { hub.onRequest(ip.request { sendSms = sendSms() }) }
        close(ip, ble)
        assertEquals(listOf(1L), ble.pushedSms().map { it.id })
        assertEquals(1, ble.sent.count { it.hasSmsStatus() })
    }

    @Test
    fun `responses reach the part that asked`() {
        marks.map[peerTag(key)] = 0
        store.rows += sms(1)
        open(ip, true)
        onHub { hub.onRequest(ip.request { sendSms = sendSms() }) }
        onHub { ip.sent.toList().filter { it.hasSmsReceived() || it.hasSmsStatus() }.forEach { hub.onResponse(ip, ip.ackFor(it)) } }
        close(ip, null)
        open(ble, true)
        assertTrue(ble.pushedSms().isEmpty())
        assertTrue(ble.sent.none { it.hasSmsStatus() })
    }

    @Test
    fun `a call goes to every open session, everything else to the active one`() {
        val other = FakeSession(TransportKind.GATT)
        open(ip, true)
        open(ble, false)
        onHub {
            hub.onSessionOpened(other)
            hub.onActiveChanged(other.peerStaticKey, other)
        }
        val state = CallState.newBuilder().setCallId("c").setState(CallState.State.RINGING).build()
        hub.onCalls { it.onChanged(state) }
        onHub()
        // Nobody has it yet (several.md).
        val told = state.toBuilder().setOwner(CallState.Owner.OWNER_NONE).build()
        for (s in listOf(ip, ble, other)) assertEquals(listOf(told), s.sent.filter { it.hasCallState() }.map { it.callState })
        close(ip, ble)
        hub.onCalls { it.onChanged(state) }
        onHub()
        assertEquals(1, ip.sent.count { it.hasCallState() })
        assertEquals(2, ble.sent.count { it.hasCallState() })
    }

    @Test
    fun `a session starts with the live calls and then gets every change`() {
        hub.onCalls {
            it.onPhoneState(LineState.RINGING)
            it.onLineState(1, LineState.RINGING, "+15550100")
        }
        open(ip, true)
        val snapshot = ip.sent.first().callSnapshot
        assertEquals(listOf(CallState.State.RINGING to 1L), snapshot.callsList.map { it.state to it.sequence })
        hub.onCalls { it.onLineState(1, LineState.OFFHOOK, "") }
        open(ble, false)
        assertEquals(listOf(CallState.State.ACTIVE to 2L), ble.sent.first().callSnapshot.callsList.map { it.state to it.sequence })
        hub.onCalls { it.onLineState(1, LineState.IDLE, "") }
        onHub()
        for (s in listOf(ip, ble)) assertEquals(3L, s.sent.last().callState.sequence)
        close(ip, ble)
        val next = FakeSession(TransportKind.TCP, key)
        open(next, true)
        assertEquals(0, next.sent.first { it.hasCallSnapshot() }.callSnapshot.callsCount)
        assertEquals(CALL_SNAPSHOT, next.sent.first().payloadCase)
    }

    @Test
    fun `call requests reach the calls`() {
        open(ip, true)
        for ((i, build) in listOf<Envelope.Builder.() -> Unit>(
            { setAnswerCall(AnswerCall.newBuilder().setCallId("x")) }, { setRejectCall(RejectCall.newBuilder().setCallId("x")) },
            { setEndCall(EndCall.newBuilder().setCallId("x")) }, { setSetMuted(SetMuted.newBuilder().setCallId("x")) },
            { setSendDtmf(SendDtmf.newBuilder().setCallId("x").setDigits("1")) },
        ).withIndex()) {
            onHub { hub.onRequest(ip.request(50L + i, build)) }
            assertEquals(Code.NOT_FOUND, ip.sent.last().error.code)
            assertEquals(50L + i, ip.sent.last().inReplyTo)
        }
        onHub { hub.onRequest(ip.request { setPlaceCall(PlaceCall.newBuilder().setAddress("112").setClientCallId("c")) }) }
        assertEquals(Code.INVALID_ARGUMENT, ip.sent.last().error.code)
    }

    @Test
    fun `unpairing forgets marks and ids`() {
        marks.map[peerTag(key)] = 0
        open(ip, true)
        onHub { hub.onRequest(ip.request { sendSms = sendSms() }) }
        assertEquals(3, log.readLines().size)
        close(ip, null)
        hub.onUnpaired(key)
        onHub()
        assertTrue(marks.map.isEmpty())
        assertEquals(2, log.readLines().size)
    }

    private fun pages(s: FakeSession) = s.sent.toList().filter { it.hasCallLogPage() && it.inReplyTo == 0L }

    @Test
    fun `call log and contacts are answered on the session that asked`() {
        callLog.add(CallLogEntry.Type.MISSED, 5)
        people.add("a", "1")
        open(ip, true)
        open(ble, false)
        onHub { hub.onRequest(ble.request(60) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }) }
        onHub { hub.onRequest(ble.request(61) { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() }) }
        eventually { ble.sent.size == 3 }
        assertEquals(listOf(60L, 61L), ble.sent.drop(1).map { it.inReplyTo })
        assertEquals(1, ble.sent[1].callLogPage.entriesCount)
        assertEquals("a", ble.sent[2].contactsPage.getContacts(0).displayName)
        people.broken = true
        callLog.broken = true
        onHub { hub.onRequest(ble.request(62) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }) }
        onHub { hub.onRequest(ble.request(63) { contactsSyncRequest = ContactsSyncRequest.newBuilder().setSinceToken("x").build() }) }
        eventually { ble.sent.size == 5 }
        assertEquals(Code.INTERNAL, ble.sent[3].error.code)
        assertEquals("", ble.sent[3].error.detail)
    }

    @Test
    fun `new calls and contacts go to the active session, their answers reach them, and unpairing ends it`() {
        open(ip, true)
        onHub { hub.onPaired(key) }
        onHub { hub.onActiveChanged(key, ip) }
        fun ask(s: FakeSession) = onHub { hub.onRequest(s.request(59) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }) }
        ask(ip)
        onHub { hub.onRequest(ip.request(60) { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() }) }
        eventually { ip.sent.any { it.hasContactsPage() } }
        callLog.add(CallLogEntry.Type.MISSED, 5)
        people.add("b", "1")
        hub.onCallLogChanged()
        hub.onContactsChanged()
        eventually { pages(ip).size == 1 && ip.sent.toList().count { it.hasContactsPage() } == 2 }
        onHub { hub.onResponse(ip, ip.ackFor(pages(ip).single())) }
        eventually { callMarks.map[peerTag(key)] == 1L }
        val contactPush = ip.sent.last { it.hasContactsPage() }
        onHub { hub.onResponse(ip, ip.ackFor(contactPush)) }
        close(ip, ble)
        ask(ble)
        callLog.add(CallLogEntry.Type.MISSED, 6)
        val ended = CallState.newBuilder().setCallId("c").setState(CallState.State.ENDED).build()
        hub.onCalls { it.onChanged(ended) }
        eventually { pages(ble).size == 1 }
        assertEquals(2L, pages(ble).single().callLogPage.getEntries(0).id)
        val third = FakeSession(TransportKind.TCP, key)
        close(ble, third) // unconfirmed
        ask(third)
        eventually { pages(third).size == 1 }
        assertEquals(2L, pages(third).single().callLogPage.getEntries(0).id)
        hub.onUnpaired(key)
        onHub()
        eventually { callMarks.map.isEmpty() }
    }

    /** A slow contacts provider must not hold up a ringing call. */
    @Test
    fun `calls do not wait for contacts`() {
        people.add("a", "1")
        val gate = java.util.concurrent.CountDownLatch(1)
        people.duringScan = { gate.await() }
        open(ip, true)
        executor.submit { hub.onRequest(ip.request(60) { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() }) }.get()
        hub.onCalls { it.onChanged(CallState.newBuilder().setCallId("c").setState(CallState.State.RINGING).build()) }
        executor.submit {}.get()
        assertTrue(ip.sent.any { it.hasCallState() } && ip.sent.none { it.hasContactsPage() })
        repeat(PhoneSync.MAX_WAITING + 2) { i ->
            executor.submit { hub.onRequest(ip.request(100L + i) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }) }.get()
        }
        // One is being answered and no longer waits.
        assertEquals(2, ip.sent.toList().count { it.hasError() && it.error.code == Code.BUSY })
        gate.countDown()
        eventually { ip.sent.toList().count { it.hasCallLogPage() } == PhoneSync.MAX_WAITING }
        onHub { hub.onRequest(ip.request(200) { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }) }
        eventually { ip.sent.last().inReplyTo == 200L }
        assertTrue("room again", ip.sent.last().hasCallLogPage())
    }

    @Test
    fun `an error in one event does not stop the next`() {
        marks.map[peerTag(key)] = 0
        open(ip, true)
        onHub { hub.onSmsBroadcast { error("receiver gone") } }
        store.rows += sms(1)
        hub.onInboxChanged()
        onHub()
        assertEquals(1, ip.pushedSms().size)
    }
}
