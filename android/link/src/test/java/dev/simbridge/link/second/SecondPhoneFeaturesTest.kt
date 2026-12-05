package dev.simbridge.link.second

import dev.simbridge.link.eventually
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.SmsMessage
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.PhoneControls.Control
import dev.simbridge.remote.sync.PhoneControls.Reason
import dev.simbridge.remote.sync.PhoneRinger
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ServiceCodeRunner.Phase
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the SIM phone itself offers (N-53.9), and deleting on this phone only: the real SIM side and the real second side, over loopback sockets. */
class SecondPhoneFeaturesTest {
    private val sim = RealSimPhone()
    private val second by lazy { RealSecondPhone(sim) }

    @After
    fun close() {
        second.close()
        sim.close()
        assertEquals(emptyList<Throwable>(), second.problems)
    }

    private fun paired(mode: ConnectionMode = ConnectionMode.AUTOMATIC) = second.apply {
        link.setMode(mode)
        assertNull(pair())
        eventually("a session") { link.state.value.phase == RemoteState.Phase.CONNECTED && phone.info.state.value.sims.isNotEmpty() }
    }

    private fun connected() = second.link.state.value.phase == RemoteState.Phase.CONNECTED

    /** Over Bluetooth alone, which then goes out of reach and comes back. */
    private fun away(during: () -> Unit) {
        sim.radio.away = true
        eventually("lost") { !connected() }
        during()
        sim.radio.away = false
        eventually("again") { connected() }
    }

    private val controls get() = second.phone.controls.state.value

    @Test
    fun airplaneModeIsProvenFromHereAndStaysOn() {
        paired()
        eventually("controls") { controls.has(Control.AIRPLANE_MODE) }
        second.run { second.phone.controls.set(Control.AIRPLANE_MODE, 1) }
        eventually("on there") { sim.controls.value(ControlItem.Control.AIRPLANE_MODE) == 1 }
        eventually("on here, and proven") { controls.isOn(Control.AIRPLANE_MODE) && !controls.isBusy(Control.AIRPLANE_MODE) && controls.undoInS == null }
        // Longer than the SIM phone waits for a word.
        Thread.sleep(3_000)
        assertEquals(0, sim.controls.undone)
        assertEquals(1, sim.controls.value(ControlItem.Control.AIRPLANE_MODE))
        assertTrue(sim.controls.inner.proofs > 0)
        second.run { second.phone.controls.set(Control.AIRPLANE_MODE, 0) }
        eventually("off again") { sim.controls.value(ControlItem.Control.AIRPLANE_MODE) == 0 && !controls.isOn(Control.AIRPLANE_MODE) && !controls.isBusy(Control.AIRPLANE_MODE) }
        assertNull(controls.problems[Control.AIRPLANE_MODE])
    }

    @Test
    fun airplaneModeThatCutsTheLinkIsTakenBackThere() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        eventually("controls") { controls.has(Control.AIRPLANE_MODE) }
        second.run { second.phone.controls.set(Control.AIRPLANE_MODE, 1) }
        // As airplane mode does to Bluetooth.
        away { eventually("taken back") { sim.controls.undone == 1 } }
        eventually("told here") { controls.problems[Control.AIRPLANE_MODE]?.reason == Reason.UNDONE && !controls.isOn(Control.AIRPLANE_MODE) }
        assertEquals(0, sim.controls.value(ControlItem.Control.AIRPLANE_MODE))
        assertEquals(listOf(ControlItem.Control.AIRPLANE_MODE to 1), sim.controls.inner.begun)
    }

    @Test
    fun ringingStartsAndEndsHereOrThere() {
        paired()
        second.run { second.phone.ringer.start() }
        eventually("ringing") { sim.ringer.rings && second.phone.ringer.state.value.ringing }
        second.run { second.phone.ringer.stop() }
        eventually("stopped") { !sim.ringer.rings && !second.phone.ringer.state.value.ringing }
        second.run { second.phone.ringer.start() }
        eventually("ringing again") { sim.ringer.rings && second.phone.ringer.state.value.ringing }
        // Somebody found it and pressed a key.
        sim.onHub { sim.ringer.command(listOf("key")) }
        eventually("ended there") { second.phone.ringer.state.value.let { !it.ringing && it.ended == PhoneRinger.Ended.ON_PHONE } }
        assertEquals(2, sim.ringer.starts)
    }

    @Test
    fun aServiceCodeIsAnswered() {
        paired()
        second.run { second.phone.codes.start("*140#", 0, false) }
        eventually("answered") { second.phone.codes.run.value?.phase == Phase.Answered("Harness balance: 12 345") }
        assertEquals(listOf(1 to "*140#"), sim.onHub { sim.ussd.ran.toList() })
    }

    @Test
    fun aServiceCodeAnswerThatCameWhileAwayIsAskedForNotRunAgain() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        sim.ussd.next = "never"
        second.run { second.phone.codes.start("*140#", 0, false) }
        eventually("running") { second.phone.codes.run.value?.phase == Phase.Running }
        away { sim.onHub { sim.ussd.late() } }
        eventually("answered") { second.phone.codes.run.value?.phase == Phase.Answered("Harness balance: 12 345") }
        assertEquals(1, sim.onHub { sim.ussd.ran.size })
    }

    @Test
    fun notificationsOfTheSimPhoneOnceSwitchedOnHere() {
        // One session: a new one is asked for everything, and what it brings is not news (as on the iPhone).
        paired(ConnectionMode.BLUETOOTH_ONLY)
        sim.notifications("on")
        sim.notifications("allowed")
        sim.notifications("app", "chat")
        sim.notifications("post", "chat", "Before")
        second.phone.mirror.setEnabled(true)
        eventually("on") { second.phone.mirror.state.value.phone == MirroredNotifications.PhoneState.ON }
        eventually("the first") { second.phone.mirror.state.value.items.map { it.text } == listOf("Before") }
        val posted = java.util.concurrent.CopyOnWriteArrayList<String>()
        second.phone.mirror.onPosted = { posted += it.text }
        sim.notifications("post", "chat", "After")
        eventually("a new one") { second.phone.mirror.state.value.items.map { it.text } == listOf("After", "Before") }
        assertEquals(listOf("After"), posted)
        sim.notifications("remove")
        eventually("gone") { second.phone.mirror.state.value.items.map { it.text } == listOf("Before") }
        second.phone.mirror.setEnabled(false)
        eventually("off") { second.phone.mirror.state.value.all.isEmpty() }
        sim.notifications("post", "chat", "Not any more")
        Thread.sleep(300)
        assertTrue(second.phone.mirror.state.value.all.isEmpty())
    }

    private fun bytes(size: Int) = ByteArray(size) { (it * 31 + it / 251).toByte() }

    private fun fromSim(data: ByteArray, name: String): String {
        val id = sim.pairedIds.single()
        sim.onFiles { send(id, name, "application/octet-stream", data.inputStream()) }
        eventually("offered") { second.phone.files.state.value.waiting.size == 1 }
        val offer = second.phone.files.state.value.waiting.single()
        assertEquals(name, offer.name)
        assertEquals(data.size.toLong(), offer.size)
        second.run { second.phone.files.accept(offer.id) }
        return offer.id
    }

    private fun transfer(id: String) = second.phone.files.state.value.transfers.first { it.id == id }

    @Test
    fun aFileFromTheSimPhone() {
        paired()
        val data = bytes(150_000)
        val id = fromSim(data, "photo.jpg")
        eventually("stored") { transfer(id).state == FileTransfer.State.DONE }
        assertArrayEquals(data, second.shelf.getValue("photo.jpg"))
        eventually("told there") { sim.onFiles { list().single().state } == FileState.State.DONE }
    }

    @Test
    fun aFileFromTheSimPhoneGoesOnWhereItStoppedAfterTheLinkWasLost() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        val data = bytes(400_000)
        val id = fromSim(data, "film.bin")
        eventually("under way") { transfer(id).received > 0 }
        var before = 0L
        away { before = transfer(id).received }
        assertTrue(before < data.size)
        eventually("stored") { transfer(id).state == FileTransfer.State.DONE }
        assertArrayEquals(data, second.shelf.getValue("film.bin"))
    }

    @Test
    fun aFileToTheSimPhone() {
        paired()
        val data = bytes(120_000)
        assertNull(second.run { second.phone.files.add({ data.inputStream() }, "notes.txt", "text/plain") })
        eventually("stored there") { synchronized(sim.sink.kept) { sim.sink.kept.size == 1 } }
        assertArrayEquals(data, synchronized(sim.sink.kept) { sim.sink.kept.single() })
        eventually("done here") { second.phone.files.state.value.transfers.single().state == FileTransfer.State.DONE }
    }

    @Test
    fun aFileToTheSimPhoneThatIsRefusedThere() {
        sim.acceptFiles = false
        paired()
        assertNull(second.run { second.phone.files.add({ bytes(1_000).inputStream() }, "a.bin", "") })
        eventually("asked there") { sim.onFiles { list().singleOrNull()?.state } == FileState.State.ASKING }
        sim.onFiles { answerAll(false) }
        eventually("refused here") { second.phone.files.state.value.transfers.single().state == FileTransfer.State.REFUSED }
        assertTrue(synchronized(sim.sink.kept) { sim.sink.kept.isEmpty() })
    }

    @Test
    fun aFileToTheSimPhoneGoesOnAfterTheLinkWasLost() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        val data = bytes(400_000)
        assertNull(second.run { second.phone.files.add({ data.inputStream() }, "big.bin", "") })
        eventually("under way") { sim.onFiles { list().singleOrNull()?.moved ?: 0 } > 0 }
        away { assertTrue(sim.onFiles { list().single().moved } < data.size) }
        eventually("stored there") { synchronized(sim.sink.kept) { sim.sink.kept.size == 1 } }
        assertArrayEquals(data, synchronized(sim.sink.kept) { sim.sink.kept.single() })
        eventually("done here") { second.phone.files.state.value.transfers.single().state == FileTransfer.State.DONE }
    }

    @Test
    fun aScheduledTextCancelledHereIsNeverSent() {
        paired()
        val thread = second.phone.messages.open("+15550100")
        assertNull(second.run { second.phone.scheduled.add("never", "+15550100", thread, 0, System.currentTimeMillis() + 1_500) })
        eventually("there") { second.phone.scheduled.texts.value.size == 1 }
        assertNull(second.run { second.phone.scheduled.cancel(second.phone.scheduled.texts.value.single().id) })
        assertTrue(second.phone.scheduled.texts.value.isEmpty())
        Thread.sleep(2_500)
        assertTrue(sim.sent.isEmpty())
        assertTrue(second.phone.scheduled.texts.value.isEmpty())
    }

    @Test
    fun aBlockRuleRemovedHereLetsMessagesThrough() {
        paired()
        assertNull(second.run { second.phone.blocks.add(listOf(Rule.of("+15550101", calls = true, messages = true))) })
        eventually("on the phone") { second.phone.blocks.state.value.onPhone }
        sim.receive("+15550101", "blocked")
        eventually("stored") { messages().size == 1 }
        assertEquals(0, store.unreadCount())
        second.run { second.phone.blocks.remove(second.phone.blocks.state.value.rules.single()) }
        eventually("gone there too") { second.phone.blocks.state.value.let { it.rules.isEmpty() && it.onPhone } }
        sim.receive("+15550101", "welcome")
        eventually("unread") { store.unreadCount() == 1 }
    }

    private val store get() = second.phone.messages
    private fun messages() = store.conversations().flatMap { store.latest(it.id, 200).messages }

    /** "Also delete on the SIM phone" off: the screens delete here only (RemoteController.deleteHere), and nothing brings it back. */
    @Test
    fun deletedHereOnlyStaysDeletedAndStaysThere() {
        val now = System.currentTimeMillis()
        for (i in 1..6) sim.inbox.add(if (i % 2 == 0) "+15550100" else "+15550101", "old $i", SmsMessage.Box.INBOX, now - (7 - i) * 60_000L, read = true)
        sim.hub.onInboxChanged()
        paired(ConnectionMode.BLUETOOTH_ONLY)
        eventually("messages") { messages().size == 6 }
        val one = messages().first()
        second.phone.media.forget(store.remove(listOf(one.id)).files)
        val conversation = store.conversations().first { it.id != one.thread }
        second.phone.media.forget(store.deleteConversation(conversation.id).files)
        val left = messages().map { it.id }.toSet()
        assertEquals(2, left.size)
        // Another session, and something new on the SIM phone.
        away {}
        sim.receive("+15550101", "new")
        eventually("the new one") { messages().any { it.text == "new" } }
        Thread.sleep(500)
        assertEquals(left + messages().single { it.text == "new" }.id, messages().map { it.id }.toSet())
        assertEquals(7, sim.inbox.all().size)
    }
}
