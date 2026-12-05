package dev.simbridge.link.second

import dev.simbridge.link.eventually
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.remote.link.AudioConnection
import dev.simbridge.remote.link.AudioListener
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.sync.Announcer
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.SendOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The real SIM side and the real second side, each on its own threads, over loopback sockets for Wi-Fi and for Bluetooth. */
class SecondPhoneTest {
    private val sim = RealSimPhone()
    private val second by lazy { RealSecondPhone(sim) }
    private val notices = CopyOnWriteArrayList<Notice>()
    private val missed = CopyOnWriteArrayList<CallRow>()
    private val cleared = CopyOnWriteArrayList<Pair<RowKind, List<Long>>>()
    private val failures = CopyOnWriteArrayList<OutgoingJob>()

    @After
    fun close() {
        second.close()
        sim.close()
        assertEquals(emptyList<Throwable>(), second.problems)
    }

    private fun paired(mode: ConnectionMode = ConnectionMode.AUTOMATIC) = second.apply {
        phone.announcer = object : Announcer {
            override suspend fun message(notice: Notice) {
                notices += notice
            }

            override suspend fun missed(calls: List<CallRow>) {
                missed += calls
            }

            override suspend fun clear(kind: RowKind, ids: List<Long>) {
                cleared += kind to ids
            }

            override suspend fun notSent(job: OutgoingJob, unconfirmed: Boolean) {
                failures += job
            }
        }
        link.setMode(mode)
        assertNull(pair())
        // SIMs come after the phone has noted what is history from now on.
        eventually("a session") { link.state.value.phase == RemoteState.Phase.CONNECTED && phone.info.state.value.sims.isNotEmpty() }
    }

    private val store get() = second.phone.messages

    private fun history(n: Int = 45) {
        val now = System.currentTimeMillis()
        for (i in 1..n) sim.inbox.add(if (i % 2 == 0) "+15550100" else "+15550101", "old $i", if (i % 3 == 0) SmsMessage.Box.SENT else SmsMessage.Box.INBOX, now - (n - i + 1) * 3_600_000L, read = i != n)
        // As Android's watermark stands when the phones are paired: these are history.
        sim.hub.onInboxChanged()
    }

    private fun messages() = store.conversations().flatMap { store.latest(it.id, 200).messages }

    @Test
    fun pairsAndSyncsEverything() {
        history()
        for (i in 1..30) sim.callLog.add(if (i % 3 == 0) CallLogEntry.Type.MISSED else CallLogEntry.Type.INCOMING, System.currentTimeMillis() - i * 7_200_000L, "+1555010${i % 4}")
        sim.contacts.add("Harness One", "+15550100")
        sim.contacts.add("مخاطب دوم", "(555) 010-1111", "+1 555 0101")
        for (i in 1..130) sim.contacts.add("Many $i", "+1666%07d".format(i))
        sim.mms.add(dateS = System.currentTimeMillis() / 1000 - 60)
        paired()
        eventually("messages") { messages().size == 46 }
        eventually("calls") { second.phone.calls.list().size == 30 }
        eventually("contacts") { second.phone.contacts.list().size == 132 }
        eventually("SIMs") { second.phone.info.state.value.sims.size == 1 && second.phone.info.state.value.battery == 80 }
        eventually("check-up") { second.phone.checkup.state.value.report != null }
        eventually("names") { second.phone.directory.value.of("+15550100")?.name == "Harness One" }
        assertEquals(0, store.unreadCount())
        assertTrue(notices.isEmpty())
        assertEquals(0, second.phone.calls.newMissedCount())
        assertEquals(1, sim.pairedCount)
        // Changes later on.
        sim.battery = 33
        sim.hub.onDeviceChanged()
        eventually("battery") { second.phone.info.state.value.battery == 33 }
        sim.contacts.add("Later", "+15550199")
        sim.hub.onContactsChanged()
        eventually("a new contact") { second.phone.directory.value.of("+15550199")?.name == "Later" }
    }

    @Test
    fun overWifiAlone() {
        history(20)
        sim.radio.away = true
        paired()
        assertEquals(TransportKind.TCP, second.link.state.value.activeKind)
        eventually("messages") { messages().size == 20 }
    }

    @Test
    fun overBluetoothAlone() {
        history(120)
        paired(ConnectionMode.BLUETOOTH_ONLY)
        assertEquals(TransportKind.GATT, second.link.state.value.activeKind)
        eventually("messages") { messages().size == 120 }
    }

    @Test
    fun liveMessagesAreStoredThenConfirmed() {
        paired()
        sim.receive("+15550100", "hello")
        eventually("a message") { notices.size == 1 && store.unreadCount() == 1 }
        eventually("its Ack") { "response ACK" in sim.events }
        sim.mms.add(dateS = System.currentTimeMillis() / 1000)
        sim.hub.onMmsChanged()
        eventually("an MMS") { notices.size == 2 }
        assertEquals("harness.jpg", messages().first { it.mms != null }.mms!!.parts.first { it.isPicture }.name)
        sim.addCall(CallLogEntry.Type.MISSED)
        eventually("a missed call") { missed.size == 1 }
    }

    @Test
    fun sendingAndItsReports() {
        paired()
        val thread = store.open("+15550100")
        assertEquals(SendOutcome.ACCEPTED, second.run { second.phone.messageSync.send("from the second phone", thread, 0) })
        eventually("delivered") { messages().single().status == MessageStatus.DELIVERED }
        assertEquals(listOf("from the second phone"), sim.sent)
        second.run { second.phone.messageSync.send("#fail", thread, 0) }
        eventually("failed") { failures.size == 1 }
        // Sending it again is a new attempt with a new id.
        val failed = messages().first { it.status == MessageStatus.FAILED }
        second.run { second.phone.messageSync.retry(failed.id) }
        eventually("sent again") { sim.sent.count { it == "#fail" } == 2 }
    }

    @Test
    fun anAnswerThatGetsLostNeverSendsTwice() {
        paired()
        val thread = store.open("+15550100")
        sim.loseNextAnswer = true
        assertEquals(SendOutcome.UNKNOWN, second.run { second.phone.messageSync.send("once", thread, 0) })
        // The next session offers it again, and the phone knows it.
        eventually("delivered") { messages().singleOrNull()?.status == MessageStatus.DELIVERED }
        Thread.sleep(300)
        assertEquals(listOf("once"), sim.sent)
    }

    @Test
    fun aLostSessionIsReplacedAndNothingIsMissed() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        sim.radio.away = true
        eventually("lost") { second.link.state.value.phase != RemoteState.Phase.CONNECTED }
        sim.receive("+15550100", "while away")
        sim.radio.away = false
        eventually("again") { notices.size == 1 }
        assertEquals("while away", notices.single().text)
        assertEquals(1, messages().size)
    }

    @Test
    fun wifiAndBluetoothTogetherAndOneOfThemLost() {
        paired()
        second.link.setForeground(true)
        eventually("both") { second.link.state.value.open == setOf(TransportKind.TCP, TransportKind.GATT) }
        assertEquals(TransportKind.TCP, second.link.state.value.activeKind)
        sim.cutWifi(true)
        eventually("Bluetooth goes on") { second.link.state.value.activeKind == TransportKind.GATT }
        sim.receive("+15550100", "over the air")
        eventually("a message") { notices.size == 1 }
        sim.cutWifi(false)
        eventually("Wi-Fi is back") { second.link.state.value.activeKind == TransportKind.TCP }
        sim.receive("+15550100", "over Wi-Fi")
        eventually("another one") { notices.size == 2 }
    }

    @Test
    fun readingOnBothPhones() {
        paired()
        val id = sim.receive("+15550100", "one")
        eventually("a message") { store.unreadCount() == 1 }
        eventually("allowed") { second.phone.rows.state.value.messages == RowSync.Allowed.ON }
        val thread = store.conversations().single().id
        second.run { second.phone.markRead(thread) }
        assertEquals(0, store.unreadCount())
        eventually("read there") { sim.inbox.all().first { it.id == id }.read }
        // And the other way round.
        val other = sim.receive("+15550100", "two")
        eventually("a message") { store.unreadCount() == 1 }
        sim.inbox.read(other)
        sim.hub.onInboxChanged()
        eventually("read here") { store.unreadCount() == 0 }
        assertTrue(cleared.any { it.first == RowKind.SMS })
    }

    @Test
    fun withoutPermissionReadingStaysHere() {
        sim.access = dev.simbridge.protocol.v1.PhoneAccess.State.OFF
        paired()
        val id = sim.receive("+15550100", "one")
        eventually("a message") { store.unreadCount() == 1 }
        eventually("known") { second.phone.rows.state.value.messages == RowSync.Allowed.OFF }
        second.run { second.phone.markRead(store.conversations().single().id) }
        Thread.sleep(200)
        assertFalse(sim.inbox.all().first { it.id == id }.read)
        assertEquals(RowSync.Outcome.NotAllowed, second.run { second.phone.rows.deleteMessages(messages().map { it.id }) })
        assertEquals(1, messages().size)
    }

    @Test
    fun deletingOnBothPhones() {
        history(12)
        paired()
        eventually("messages") { messages().size == 12 }
        eventually("allowed") { second.phone.rows.state.value.messages == RowSync.Allowed.ON }
        // Deleted here.
        val one = messages().first()
        assertEquals(RowSync.Outcome.Done, second.run { second.phone.rows.deleteMessages(listOf(one.id)) })
        assertEquals(11, sim.inbox.all().size)
        assertEquals(11, messages().size)
        // Deleted there.
        val gone = sim.inbox.all().first()
        sim.inbox.remove(gone.id)
        sim.hub.onInboxChanged()
        eventually("gone here") { messages().size == 10 }
        // A whole conversation.
        val thread = store.conversations().first().id
        assertEquals(RowSync.Outcome.Done, second.run { second.phone.rows.deleteConversation(thread) })
        eventually("one conversation") { store.conversations().size == 1 }
        assertEquals(store.conversations().single().phoneThread, sim.inbox.all().map { it.threadId }.distinct().single())
        // And calls.
        val call = sim.addCall(CallLogEntry.Type.INCOMING)
        eventually("a call") { second.phone.calls.list().size == 1 }
        assertEquals(RowSync.Outcome.Done, second.run { second.phone.rows.deleteCalls(null) })
        assertTrue(sim.callLog.rows(0, 0, 10).none { it.id == call })
        assertTrue(second.phone.calls.list().isEmpty())
    }

    @Test
    fun contactsToThePhoneAndBack() {
        sim.contacts.add("Harness One", "+15550100")
        paired()
        eventually("contacts") { second.phone.contacts.list().size == 1 }
        assertTrue(second.run { second.phone.contactOutbox.add(ContactDraft.New("From here", listOf(ContactNumber("+15550177", label = "work")))) })
        eventually("saved there") { sim.book.created == 1 }
        eventually("and here") { second.phone.directory.value.of("+15550177")?.name == "From here" }
        eventually("nothing waits") { second.phone.contactOutbox.drafts.value.isEmpty() }
        val contact = second.phone.contacts.list().first { it.name == "Harness One" }
        second.run { second.phone.contactOutbox.add(ContactDraft.Star(contact.key, true)) }
        eventually("a favourite") { second.phone.contacts.list().first { it.name == "Harness One" }.starred }
        val now = second.phone.contacts.list().first { it.name == "Harness One" }
        second.run { second.phone.contactOutbox.add(ContactDraft.Edit(now.key, now.version, "Harness Uno", now.numbers, emptyList())) }
        eventually("another name") { second.phone.directory.value.of("+15550100")?.name == "Harness Uno" }
        // Changed there meanwhile: the user decides.
        second.run { second.phone.contactOutbox.add(ContactDraft.Edit(now.key, "old", "Nobody", now.numbers, emptyList())) }
        eventually("a conflict") { second.phone.contactOutbox.drafts.value.singleOrNull()?.state == ContactDraft.State.CONFLICT }
    }

    @Test
    fun scheduledAndBlocked() {
        paired()
        val thread = store.open("+15550100")
        assertNull(second.run { second.phone.scheduled.add("later", "+15550100", thread, 0, System.currentTimeMillis() + 800) })
        assertEquals(1, second.phone.scheduled.texts.value.size)
        eventually("sent") { "later" in sim.sent }
        eventually("a message") { messages().singleOrNull()?.status == MessageStatus.DELIVERED }
        assertTrue(second.phone.scheduled.texts.value.isEmpty())
        assertNull(second.run { second.phone.blocks.add(listOf(Rule.of("+15550101", calls = true, messages = true))) })
        eventually("on the phone") { second.phone.blocks.state.value.onPhone }
        sim.receive("+15550101", "from somebody blocked")
        eventually("stored") { messages().size == 2 }
        assertTrue(notices.isEmpty())
        assertEquals(0, store.unreadCount())
    }

    @Test
    fun callsComeBeforeAndWithoutTheStore() {
        val calls = CopyOnWriteArrayList<Incoming>()
        second.link.onCall = { calls.add(it) }
        paired()
        eventually("a snapshot") { calls.any { it.envelope.hasCallSnapshot() } }
        sim.hub.onCalls { it.onChanged(CallState.newBuilder().setCallId("1").setState(CallState.State.RINGING).setAddress("+15550100").setIncoming(true).setSequence(1).build()) }
        eventually("a call") { calls.any { it.envelope.hasCallState() } }
    }

    @Test
    fun soundConnectionsOpenOnBothWays() {
        paired()
        second.link.setForeground(true)
        eventually("both") { second.link.state.value.open.size == 2 }
        for (kind in listOf(TransportKind.TCP, TransportKind.GATT)) {
            val ended = CopyOnWriteArrayList<AudioConnection>()
            val audio = second.run {
                second.link.openAudio(kind, object : AudioListener {
                    override fun onClosed(connection: AudioConnection) {
                        ended += connection
                    }
                })
            }!!
            assertTrue(audio.isOpen)
            assertEquals(if (kind == TransportKind.TCP) TransportKind.TCP else TransportKind.L2CAP, audio.kind)
            // Not a message of audio.md: the phone ends it.
            assertTrue(audio.send(byteArrayOf(0x7f)))
            eventually("ended") { ended.size == 1 && !audio.isOpen }
        }
    }

    @Test
    fun unpairedHere() {
        paired()
        second.run { second.link.unpair(second.link.state.value.phone!!) }
        eventually("told") { "unpaired" in sim.events && sim.pairedCount == 0 }
        assertEquals(RemoteState.Phase.UNPAIRED, second.link.state.value.phase)
        assertTrue(second.keys.keys.isEmpty())
        // And again.
        assertNull(second.pair())
        eventually("connected") { second.link.state.value.phase == RemoteState.Phase.CONNECTED }
    }

    @Test
    fun unpairedThere() {
        paired()
        sim.unpairAll()
        eventually("forgotten here") { second.link.state.value.phase == RemoteState.Phase.UNPAIRED }
        assertTrue(second.book.list().isEmpty())
    }

    @Test
    fun forgottenThereWhileAwayAndPairedAgain() {
        paired(ConnectionMode.WIFI_ONLY)
        sim.cutWifi(true)
        eventually("lost") { second.link.state.value.phase != RemoteState.Phase.CONNECTED }
        sim.unpairAll()
        sim.cutWifi(false)
        eventually("seems forgotten") { second.link.state.value.seemsForgotten }
        assertNull(second.pair())
        assertFalse(second.link.state.value.seemsForgotten)
        assertEquals(1, second.book.list().size)
    }

    @Test
    fun aCodeWorksOnce() {
        val code = sim.code()
        assertNull(second.run { second.link.pair(code, 20_000) })
        val other = RealSecondPhone(sim)
        try {
            assertEquals(PairingProblem.NO_ANSWER, other.run { other.link.pair(code, 1_500) })
        } finally {
            other.close()
        }
        assertEquals(1, sim.pairedCount)
    }
}
