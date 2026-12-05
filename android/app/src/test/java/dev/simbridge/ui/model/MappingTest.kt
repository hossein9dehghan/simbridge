package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.checkup.Versions
import dev.simbridge.link.BatteryState
import dev.simbridge.link.LinkState
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.history.SessionEnd
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.server.Block
import dev.simbridge.server.ServerLink
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.components.LineState
import dev.simbridge.ui.soundNotice
import dev.simbridge.ui.soundText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.ZoneId

/** From facts to what a screen says. */
class MappingTest {
    private val granted = PermissionStep.entries.associateWith { Facts.Permission(PermissionStep.State.GRANTED) }
    private val phone = Facts.Phone("a", 0)

    private val ready = Facts(
        linkEnabled = true,
        link = LinkState(LinkState.Phase.ON, LinkState.Bluetooth.READY, wifi = true, connections = mapOf("a" to setOf(TransportKind.TCP, TransportKind.GATT))),
        phones = Facts.Phones.Loaded(listOf(phone)),
        permissions = granted,
        server = Facts.Server(wanted = true, state = Supervisor.State.CONNECTED),
        adbPaired = true,
        developerOptions = true, wirelessDebugging = true, codeNotifications = true, wifi = true,
    )

    private fun Facts.without(step: PermissionStep) = copy(permissions = permissions + (step to Facts.Permission(PermissionStep.State.ASK)))
    private fun Facts.bluetooth(state: LinkState.Bluetooth) = copy(link = link.copy(bluetooth = state))
    private fun Facts.server(state: Supervisor.State, detail: String = "") = copy(server = Facts.Server(true, state, detail))
    private fun Facts.away() = copy(link = link.copy(connections = emptyMap()))

    @Test
    fun `everything is ready only when it is`() {
        val ui = home(ready)
        assertEquals(Headline.READY, ui.headline)
        assertNull(ui.task)
        assertEquals(LineState.CARRIED, ui.line)
        assertEquals(setOf(TransportKind.TCP, TransportKind.GATT), ui.over)
        // One thing less, and it is not.
        for (less in listOf(
            ready.copy(linkEnabled = false), ready.away(), ready.without(PermissionStep.SMS), ready.server(Supervisor.State.BACKOFF),
            ready.server(Supervisor.State.STARTING), ready.copy(phones = Facts.Phones.Loading), ready.copy(phones = Facts.Phones.Unreadable),
            ready.bluetooth(LinkState.Bluetooth.ADAPTER_OFF), ready.copy(link = ready.link.copy(phase = LinkState.Phase.FAILED)),
        )) assertFalse(less.toString(), home(less).headline == Headline.READY)
        // The user's own choices are not in the way.
        assertEquals(Headline.READY, home(ready.without(PermissionStep.CONTACTS).without(PermissionStep.NOTIFICATIONS)).headline)
    }

    @Test
    fun `headlines and lines`() {
        fun check(facts: Facts, headline: Headline, line: LineState) {
            assertEquals(headline, home(facts).headline)
            assertEquals(line, home(facts).line)
        }
        check(Facts(), Headline.OFF, LineState.BROKEN)
        check(ready.copy(link = LinkState()), Headline.STARTING, LineState.SEARCHING)
        check(ready.copy(link = LinkState(LinkState.Phase.FAILED)), Headline.FAILED, LineState.BROKEN)
        check(ready.copy(phones = Facts.Phones.Loading), Headline.LOADING, LineState.IDLE)
        check(ready.copy(phones = Facts.Phones.Unreadable), Headline.UNREADABLE, LineState.BROKEN)
        check(ready.copy(phones = Facts.Phones.Loaded(emptyList())), Headline.UNPAIRED, LineState.IDLE)
        check(ready.away(), Headline.WAITING, LineState.SEARCHING)
        check(ready.away().bluetooth(LinkState.Bluetooth.ADAPTER_OFF).copy(wifi = false), Headline.UNREACHABLE, LineState.BROKEN)
        check(ready.away().bluetooth(LinkState.Bluetooth.ADAPTER_OFF), Headline.WAITING, LineState.SEARCHING)
        check(ready.away().copy(wifi = false), Headline.WAITING, LineState.SEARCHING)
        check(ready.server(Supervisor.State.OFF), Headline.CONNECTED, LineState.CARRIED)
    }

    @Test
    fun `a connection of an unpaired phone does not count`() {
        assertEquals(Headline.WAITING, home(ready.copy(link = ready.link.copy(connections = mapOf("other" to setOf(TransportKind.TCP))))).headline)
    }

    @Test
    fun `the one thing to do is the most important one`() {
        // From everything wrong, put right step by step.
        var facts = Facts(phones = Facts.Phones.Loaded(emptyList()))
        fun task() = home(facts).task
        assertEquals(Task.TURN_ON, task())
        facts = facts.copy(linkEnabled = true, link = LinkState(LinkState.Phase.FAILED))
        assertEquals(Task.RESTART_LINK, task())
        facts = facts.copy(link = LinkState(LinkState.Phase.OFF))
        assertNull(task())
        facts = facts.copy(link = LinkState(LinkState.Phase.ON, LinkState.Bluetooth.FAILED))
        assertEquals(Task.RESTART_LINK, task())
        facts = facts.bluetooth(LinkState.Bluetooth.NO_PERMISSION)
        assertEquals(Task.ALLOW_NEARBY, task())
        facts = facts.bluetooth(LinkState.Bluetooth.ADAPTER_OFF)
        assertEquals(Task.TURN_ON_BLUETOOTH, task())
        facts = facts.bluetooth(LinkState.Bluetooth.READY).copy(phones = Facts.Phones.Unreadable)
        assertEquals(Task.READ_PHONES, task())
        facts = facts.copy(phones = Facts.Phones.Loaded(emptyList()))
        assertEquals(Task.PAIR, task())
        facts = facts.copy(phones = Facts.Phones.Loaded(listOf(phone)))
        assertEquals(Task.ALLOW_MORE, task())
        assertEquals(6, home(facts).missing)
        facts = facts.copy(permissions = granted, sleep = Facts.Sleep(BatteryState.NOT_ASKED))
        assertEquals(Task.ALLOW_SLEEP, task())
        facts = facts.copy(sleep = Facts.Sleep())
        assertEquals(Task.SET_UP_SOUND, task())
        facts = facts.copy(adbPaired = true)
        assertEquals(Task.TURN_ON_SOUND, task())
        assertNull(home(facts.copy(soundLater = true)).task)
        assertEquals(Task.FIX_SOUND, home(facts.server(Supervisor.State.BACKOFF)).task)
        assertNull(home(facts.server(Supervisor.State.STARTING)).task)
        // A phone without Bluetooth has nothing to turn on.
        assertNull(home(ready.bluetooth(LinkState.Bluetooth.UNAVAILABLE)).task)
    }

    @Test
    fun `a phone that puts us to sleep is said once, one that keeps us closed always`() {
        fun facts(battery: BatteryState, restricted: Boolean = false, later: Boolean = false) = ready.copy(sleep = Facts.Sleep(battery, restricted, later))
        for (battery in listOf(BatteryState.NOT_ASKED, BatteryState.ASKED)) {
            assertEquals(Task.ALLOW_SLEEP, home(facts(battery)).task)
            assertEquals(Headline.CONNECTED, home(facts(battery)).headline)
            assertNull(home(facts(battery, later = true)).task)
            assertEquals(Headline.READY, home(facts(battery, later = true)).headline)
        }
        assertNull(home(facts(BatteryState.EXEMPT)).task)
        for (battery in BatteryState.entries) {
            assertEquals(Task.UNRESTRICT, home(facts(battery, restricted = true, later = true)).task)
            assertEquals("before anything that needs the background", Task.UNRESTRICT, home(facts(battery, restricted = true).without(PermissionStep.SMS)).task)
            assertEquals(Asleep.RESTRICTED, asleep(facts(battery, restricted = true)))
        }
        assertEquals(listOf(Asleep.RUNS, Asleep.NOT_ASKED, Asleep.ASKED), BatteryState.entries.map { asleep(facts(it)) })
        assertEquals("not known yet: nothing is said", Asleep.RUNS, asleep(Facts()))
    }

    @Test
    fun `the history by local days, the newest first`() {
        val zone = ZoneId.of("Asia/Tehran") // + 3:30
        fun at(text: String) = HistoryEntry(Instant.parse(text).toEpochMilli(), LinkEvent.RESEND)
        val entries = listOf(at("2026-11-21T20:29:59Z"), at("2026-11-21T20:30:00Z"), at("2026-11-22T12:00:00Z"), at("2026-11-22T20:30:00Z"))
        val days = historyDays(entries, zone)
        assertEquals(listOf("2026-11-23", "2026-11-22", "2026-11-21"), days.map { it.date.toString() })
        assertEquals(listOf(listOf(entries[3]), listOf(entries[2], entries[1]), listOf(entries[0])), days.map { it.entries })
        assertEquals(1, historyDays(entries.take(2), ZoneId.of("UTC")).size)
        assertEquals(emptyList<HistoryDay>(), historyDays(emptyList(), zone))
        // The clock was turned back: the order in which things happened stays.
        assertEquals(listOf("2026-11-22", "2026-11-23", "2026-11-22"), historyDays(listOf(entries[1], entries[3], entries[2]), zone).map { it.date.toString() })
    }

    @Test
    fun `every event of the history has its own words, with the way where there is one`() {
        val plain = LinkEvent.entries.map { historyLine(HistoryEntry(0, it)) }
        assertEquals(LinkEvent.entries.size, plain.map { it.title }.toSet().size)
        assertTrue(plain.all { it.over == null })
        fun closed(end: SessionEnd?, over: TransportKind? = TransportKind.GATT) = historyLine(HistoryEntry(0, LinkEvent.SESSION_CLOSED, over, end))
        assertEquals(SessionEnd.entries.size, SessionEnd.entries.map { closed(it).reason }.toSet().size)
        assertEquals(HistoryLine(R.string.event_closed_over, R.string.bluetooth), closed(null))
        assertEquals(HistoryLine(R.string.event_attempt_over, R.string.wifi, R.string.end_handshake), closed(SessionEnd.HANDSHAKE, TransportKind.TCP))
        assertEquals(HistoryLine(R.string.event_attempt, null, R.string.end_handshake), closed(SessionEnd.HANDSHAKE, null))
        assertEquals(HistoryLine(R.string.event_opened_over, R.string.wifi), historyLine(HistoryEntry(0, LinkEvent.SESSION_OPENED, TransportKind.TCP)))
        assertEquals(HistoryLine(R.string.event_opened_over, R.string.bluetooth), historyLine(HistoryEntry(0, LinkEvent.SESSION_OPENED, TransportKind.L2CAP)))
        assertEquals(HistoryLine(R.string.event_opened), historyLine(HistoryEntry(0, LinkEvent.SESSION_OPENED)))
    }

    @Test
    fun `call audio has one word for each state of the server`() {
        assertEquals(Sound.Off, sound(Facts()))
        assertEquals(Sound.Stopping, sound(ready.server(Supervisor.State.STOPPING)))
        assertEquals(Sound.Ready, sound(ready))
        for (s in listOf(Supervisor.State.WAIT_ATTACH, Supervisor.State.STARTING, Supervisor.State.AWAIT_ATTACH)) assertEquals(Sound.Starting, sound(ready.server(s)))
        fun reason(detail: String, facts: Facts = ready) = (sound(facts.server(Supervisor.State.BACKOFF, detail)) as Sound.Problem).reason
        assertEquals(Sound.Reason.NOT_PAIRED, reason("adbd does not know this app. Pair first. Next try in 300 s.", ready.copy(wifi = false)))
        assertEquals(Sound.Reason.NO_WIFI, reason("Wireless debugging was not found. Is it on, and is Wi-Fi connected? Next try in 300 s.", ready.copy(wifi = false, wirelessDebugging = false)))
        assertEquals(Sound.Reason.WIRELESS_DEBUGGING_OFF, reason("Wireless debugging was not found. …", ready.copy(wirelessDebugging = false)))
        assertEquals(Sound.Reason.NOT_FOUND, reason("Wireless debugging was not found. …"))
        assertEquals(Sound.Reason.NOT_FOUND, reason("Wireless debugging was not found. …", ready.copy(wirelessDebugging = null)))
        assertEquals(Sound.Reason.NO_ANSWER, reason("The server did not attach. Next try in 4 s."))
        assertEquals(Sound.Reason.NOT_STARTED, reason("Could not start the server: whatever adb said. Next try in 4 s."))
        assertEquals(Sound.Reason.NOT_STARTED, reason(""))
    }

    @Test
    fun `an Android without a way for call audio asks for nothing`() {
        val old = ready.copy(versions = Versions(29))
        for (state in Supervisor.State.entries) assertEquals(Sound.NotThere, sound(old.server(state)))
        assertEquals(R.string.sound_not_there_text, soundText(Sound.NotThere))
        assertNull(home(old.server(Supervisor.State.OFF)).task)
        assertNull(setup(old.server(Supervisor.State.OFF)).current)
        assertFalse(SetupStep.SOUND in setup(old).steps)
        assertTrue(SetupStep.SOUND in setup(ready.copy(versions = Versions(30))).steps)
        assertEquals(Sound.Off, sound(ready.copy(versions = Versions(30)).server(Supervisor.State.OFF)))
    }

    @Test
    fun `waiting says what for, whatever the sentence is`() {
        fun facts(block: Block?) = ready.copy(server = Facts.Server(true, Supervisor.State.WAITING, "adbd does not know this app.", block = block))
        fun reason(block: Block?) = (sound(facts(block)) as Sound.Problem).reason
        assertEquals(Sound.Reason.NO_WIFI, reason(Block.NO_WIFI))
        assertEquals(Sound.Reason.DEVELOPER_OFF, reason(Block.DEVELOPER_OFF))
        assertEquals(Sound.Reason.WIRELESS_DEBUGGING_OFF, reason(Block.OFF))
        assertEquals(Sound.Reason.SWITCHED_OFF, reason(Block.SWITCHED_OFF))
        assertEquals(Sound.Reason.OTHER_WIFI, reason(Block.OTHER_WIFI))
        assertEquals(Sound.Reason.NOT_HERE, reason(Block.NOT_HERE))
        assertEquals("one sentence for each", Block.entries.size, Block.entries.map { soundText(sound(facts(it))) }.toSet().size)
        for (block in Block.entries) assertEquals(Task.FIX_SOUND, home(facts(block)).task)
        assertEquals("the notification says the same", soundText(sound(facts(Block.NOT_HERE))), soundNotice(ServerLink.Snapshot(Supervisor.State.WAITING, "", "", Block.NOT_HERE)))
    }

    @Test
    fun `wireless debugging is turned on by itself only with the permission and the consent`() {
        assertEquals(Restart.NOT_ALLOWED, restart(ready))
        assertEquals(Restart.NOT_ALLOWED, restart(ready.copy(recovery = Facts.Recovery(allowed = true))))
        assertEquals("granted before this version", Restart.TURNED_OFF, restart(ready.copy(secureSettings = true)))
        assertEquals(Restart.BY_ITSELF, restart(ready.copy(secureSettings = true, recovery = Facts.Recovery(allowed = true))))
    }

    @Test
    fun `pairing with Wireless debugging`() {
        fun of(phase: AdbSetupState.Phase, message: String = "") = pairing(AdbSetupState.Snapshot(phase, message))
        val w = AdbSetupState.Phase.WORKING
        val f = AdbSetupState.Phase.FAILED
        assertEquals(Pairing.IDLE, of(AdbSetupState.Phase.IDLE, "Stopped."))
        assertEquals(Pairing.DONE, of(AdbSetupState.Phase.DONE))
        assertEquals(Pairing.WAITING_FOR_DIALOG, of(w, "Waiting for the pairing dialog: Developer options › …"))
        assertEquals(Pairing.ENTER_CODE, of(w, "Pairing dialog found. Enter its code in the notification."))
        assertEquals(Pairing.WRONG_CODE, of(w, "The code was not accepted. Check it and try again, with the dialog still open."))
        assertEquals(Pairing.WRONG_CODE, of(w, "Pairing failed: anything."))
        assertEquals(Pairing.DIALOG_CLOSED, of(w, "The pairing dialog is closed. Open it again for a new code."))
        assertEquals(Pairing.BUSY, of(w, "Connecting to adbd…"))
        assertEquals(Pairing.NOT_FINISHED, of(f, "Pairing was not finished. Keep the pairing dialog open and press Pair again."))
        assertEquals(Pairing.NO_WIRELESS_DEBUGGING, of(f, "Wireless debugging was not found. Is it on, and is Wi-Fi connected?"))
        assertEquals(Pairing.NOT_PAIRED, of(f, "adbd does not know this app. Press Pair first."))
        assertEquals(Pairing.NOT_ALLOWED, of(f, "Android did not allow the setup service to start. Open the app and try again."))
        assertEquals(Pairing.FAILED, of(f, "mDNS discovery failed to start (error 3)"))
    }

    @Test
    fun `the sentences we look for are still what the services say`() {
        fun source(vararg paths: String) = paths.joinToString { File("src/main/java/dev/simbridge/$it").readText() }
        val server = source("server/Supervisor.kt", "server/AdbServerStarter.kt")
        for (s in ServerSays.all) assertTrue(s, "\"$s" in server)
        val setup = source("adb/AdbSetupService.kt")
        for (s in SetupSays.all) assertTrue(s, "\"$s" in setup)
    }

    @Test
    fun `the call audio guide opens the first step that is not done`() {
        var facts = Facts()
        fun current() = soundGuide(facts).current
        assertEquals(SoundStep.WIFI, current())
        facts = facts.copy(wifi = true)
        assertEquals(SoundStep.NOTIFICATIONS, current())
        facts = facts.copy(codeNotifications = true)
        assertEquals(SoundStep.DEVELOPER, current())
        facts = facts.copy(developerOptions = true)
        assertEquals(SoundStep.WIRELESS, current())
        facts = facts.copy(wirelessDebugging = true)
        assertEquals(SoundStep.PAIR, current())
        assertEquals(SoundStep.START, soundGuide(facts.copy(setup = AdbSetupState.Snapshot(AdbSetupState.Phase.DONE, ""))).current)
        facts = facts.copy(adbPaired = true)
        assertEquals(SoundStep.START, current())
        assertEquals("forgotten by Android", SoundStep.PAIR, soundGuide(facts.server(Supervisor.State.BACKOFF, "adbd does not know this app.")).current)
        assertEquals("forgotten by Android", SoundStep.PAIR, soundGuide(facts.copy(setup = AdbSetupState.Snapshot(AdbSetupState.Phase.FAILED, "adbd does not know this app. Press Pair first."))).current)
        facts = facts.server(Supervisor.State.CONNECTED)
        assertNull(current())
        assertNull("a running server needs none of it", soundGuide(facts.copy(wifi = false, wirelessDebugging = false)).current)
    }

    @Test
    fun `the setup`() {
        assertEquals(SetupStep.PERMISSIONS, setup(Facts()).current)
        assertEquals(SetupStep.LINK, setup(Facts(permissions = granted)).current)
        assertEquals(SetupStep.PAIR, setup(ready.copy(phones = Facts.Phones.Loaded(emptyList()))).current)
        assertEquals(SetupStep.SOUND, setup(ready.server(Supervisor.State.OFF)).current)
        assertNull(setup(ready).current)
    }

    @Test
    fun `the welcome page is for somebody who has done nothing yet`() {
        val fresh = Facts(phones = Facts.Phones.Loaded(emptyList()))
        assertTrue(isFirstStart(fresh))
        val nearby = fresh.copy(permissions = mapOf(PermissionStep.BLUETOOTH to Facts.Permission(PermissionStep.State.GRANTED)))
        assertTrue("comes with the install before Android 12", isFirstStart(nearby.copy(versions = Versions(30))))
        assertFalse(isFirstStart(nearby.copy(versions = Versions(31))))
        assertTrue("granted by Android itself", isFirstStart(fresh.copy(permissions = mapOf(PermissionStep.NOTIFICATIONS to Facts.Permission(PermissionStep.State.GRANTED)))))
        for (known in listOf(
            Facts(), fresh.copy(linkEnabled = true), fresh.copy(phones = Facts.Phones.Loaded(listOf(phone))), fresh.copy(phones = Facts.Phones.Unreadable),
            fresh.server(Supervisor.State.OFF), fresh.copy(permissions = granted),
        )) assertFalse(known.toString(), isFirstStart(known))
    }
}
