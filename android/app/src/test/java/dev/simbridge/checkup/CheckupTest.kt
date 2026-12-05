package dev.simbridge.checkup

import dev.simbridge.R
import dev.simbridge.link.LinkState
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.server.Block
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.CheckupUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckupTest {
    private val good = CheckupFacts(sound = SoundSeen(1, 2))
    private fun item(facts: CheckupFacts, check: Check) = Checkup.items(facts).single { it.check == check }
    private fun judged(facts: CheckupFacts, check: Check) = item(facts, check).run { severity to reason }

    private val fine = Severity.OK to Reason.REASON_UNSPECIFIED
    private fun problem(reason: Reason) = Severity.PROBLEM to reason
    private fun warning(reason: Reason) = Severity.WARNING to reason
    private fun note(reason: Reason) = Severity.NOTE to reason

    private val checks = Check.values().filter { it != Check.UNRECOGNIZED && it != Check.CHECK_UNSPECIFIED }

    /** Everything that can be missing, each alone. */
    private val cases: List<CheckupFacts> = buildList {
        add(good.copy(linkEnabled = false))
        LinkState.Phase.entries.forEach { add(good.copy(phase = it)) }
        LinkState.Bluetooth.entries.forEach { add(good.copy(bluetooth = it)) }
        for (on in listOf(true, false, null)) for (connected in listOf(true, false, null)) add(good.copy(wifiOn = on, wifiConnected = connected))
        add(good.copy(exempt = false))
        add(good.copy(restricted = true))
        add(good.copy(sims = 0))
        add(good.copy(sims = null))
        for (check in AndroidCheckup.STEPS.keys) for (allowed in CheckupFacts.Allowed.entries) add(good.copy(permissions = mapOf(check to allowed)))
        add(good.copy(callControl = false))
        for (state in Supervisor.State.entries) for (wanted in listOf(true, false)) for (forgotten in listOf(true, false)) for (block in Block.entries + null) {
            add(good.copy(helper = state, helperWanted = wanted, forgotten = forgotten, block = block))
        }
        for (d in listOf(true, false, null)) for (w in listOf(true, false, null)) for (state in listOf(Supervisor.State.CONNECTED, Supervisor.State.BACKOFF)) {
            add(good.copy(developerOptions = d, wirelessDebugging = w, helper = state))
        }
        add(good.copy(returns = false))
        add(good.copy(oldHelper = true))
        for (days in listOf(null, 0, 4, 5, 7, 30)) for (expires in listOf(true, false, null)) for (wanted in listOf(true, false)) add(good.copy(keyDays = days, keyExpires = expires, helperWanted = wanted))
        add(good.copy(sound = null))
        add(good.copy(sound = SoundSeen(1, 0)))
        add(good.copy(silenceKnown = false))
        add(good.copy(silenceKnown = false, silenceHopeless = true))
        add(good.copy(silenceWanted = false))
        for (sdk in 29..Versions.NEWEST) {
            add(good.copy(versions = Versions(sdk), callControl = false, sound = null))
            add(good.copy(versions = Versions(sdk), helper = Supervisor.State.OFF, helperWanted = false, returns = false, keyDays = null, wirelessDebugging = false, sound = null))
        }
    }

    @Test
    fun `every check is in every report, once`() {
        for (facts in cases) assertEquals(checks.toSet(), Checkup.items(facts).map { it.check }.also { assertEquals(it.size, it.toSet().size) }.toSet())
    }

    @Test
    fun `when all is there, all is fine`() {
        assertTrue(Checkup.items(good).all { it.severity == Severity.OK && it.reason == Reason.REASON_UNSPECIFIED })
    }

    @Test
    fun `a reason is given exactly when something is not fine`() {
        for (facts in cases) for (i in Checkup.items(facts)) {
            assertEquals("$i", i.severity == Severity.OK, i.reason == Reason.REASON_UNSPECIFIED)
            assertTrue("$i", i.severity != Severity.UNRECOGNIZED && i.severity != Severity.SEVERITY_UNSPECIFIED)
        }
    }

    @Test
    fun `the worst stands first, and what is needed for the rest before it`() {
        val items = Checkup.items(good.copy(linkEnabled = false, exempt = false, sound = null, permissions = mapOf(Check.PERMISSION_SMS to CheckupFacts.Allowed.NONE)))
        assertEquals(listOf(Check.LINK, Check.PERMISSION_SMS, Check.BATTERY), items.map { it.check }.take(3))
        assertEquals(items.map { it.severity.number }, items.map { it.severity.number }.sortedDescending())
    }

    @Test
    fun `the connection`() {
        assertEquals(problem(Reason.OFF), judged(good.copy(linkEnabled = false, phase = LinkState.Phase.FAILED), Check.LINK))
        assertEquals(problem(Reason.FAILED), judged(good.copy(phase = LinkState.Phase.FAILED), Check.LINK))
        assertEquals(problem(Reason.OFF), judged(good.copy(bluetooth = LinkState.Bluetooth.ADAPTER_OFF), Check.BLUETOOTH))
        assertEquals(problem(Reason.NOT_ALLOWED), judged(good.copy(bluetooth = LinkState.Bluetooth.NO_PERMISSION), Check.BLUETOOTH))
        assertEquals(note(Reason.NOT_CONNECTED), judged(good.copy(wifiConnected = false), Check.WIFI))
        assertEquals(note(Reason.OFF), judged(good.copy(wifiConnected = false, wifiOn = false), Check.WIFI))
        assertEquals("connected counts", fine, judged(good.copy(wifiOn = null), Check.WIFI))
    }

    @Test
    fun `battery and SIM`() {
        assertEquals(warning(Reason.MAY_SLEEP), judged(good.copy(exempt = false), Check.BATTERY))
        assertEquals("restricted is worse", problem(Reason.RESTRICTED), judged(good.copy(exempt = false, restricted = true), Check.BATTERY))
        assertEquals(problem(Reason.NOT_AVAILABLE), judged(good.copy(sims = 0), Check.SIM))
        assertEquals(note(Reason.UNKNOWN), judged(good.copy(sims = null), Check.SIM))
    }

    @Test
    fun `permissions - what the user may well not want is only noted`() {
        fun of(check: Check, allowed: CheckupFacts.Allowed) = judged(good.copy(permissions = mapOf(check to allowed)), check)
        for (check in listOf(Check.PERMISSION_BLUETOOTH, Check.PERMISSION_SMS, Check.PERMISSION_PHONE, Check.PERMISSION_CALLS)) assertEquals(problem(Reason.NOT_ALLOWED), of(check, CheckupFacts.Allowed.NONE))
        assertEquals(problem(Reason.PARTLY_ALLOWED), of(Check.PERMISSION_CALLS, CheckupFacts.Allowed.SOME))
        assertEquals(warning(Reason.PARTLY_ALLOWED), of(Check.PERMISSION_PHONE, CheckupFacts.Allowed.SOME))
        assertEquals(warning(Reason.NOT_ALLOWED), of(Check.PERMISSION_CALL_LOG, CheckupFacts.Allowed.NONE))
        for (check in listOf(Check.PERMISSION_CONTACTS, Check.PERMISSION_SAVE_CONTACTS, Check.PERMISSION_NOTIFICATIONS)) assertEquals(note(Reason.NOT_ALLOWED), of(check, CheckupFacts.Allowed.NONE))
        assertEquals(dev.simbridge.ui.PermissionStep.entries.toSet(), AndroidCheckup.STEPS.values.flatten().toSet())
    }

    @Test
    fun `the helper and why it is not there`() {
        fun of(facts: CheckupFacts) = judged(facts, Check.HELPER)
        val waiting = good.copy(helper = Supervisor.State.WAITING)
        assertEquals(problem(Reason.NO_WIFI), of(waiting.copy(block = Block.NO_WIFI)))
        assertEquals(problem(Reason.DEVELOPER_OPTIONS_OFF), of(waiting.copy(block = Block.DEVELOPER_OFF)))
        assertEquals(problem(Reason.WIRELESS_DEBUGGING_OFF), of(waiting.copy(block = Block.SWITCHED_OFF)))
        assertEquals(problem(Reason.OTHER_WIFI), of(waiting.copy(block = Block.NOT_HERE)))
        assertEquals(problem(Reason.NOT_PAIRED), of(waiting.copy(block = Block.NO_WIFI, forgotten = true)))
        assertEquals(warning(Reason.OFF), of(good.copy(helper = Supervisor.State.OFF, helperWanted = false)))
        assertEquals(note(Reason.STARTING), of(good.copy(helper = Supervisor.State.STARTING)))
        assertEquals(note(Reason.OLD_VERSION), of(good.copy(oldHelper = true)))
        assertEquals("not there is worse", problem(Reason.NO_WIFI), of(waiting.copy(block = Block.NO_WIFI, oldHelper = true)))
        val backoff = good.copy(helper = Supervisor.State.BACKOFF)
        assertEquals(problem(Reason.NOT_CONNECTED), of(backoff))
        assertEquals(problem(Reason.WIRELESS_DEBUGGING_OFF), of(backoff.copy(wirelessDebugging = false)))
        assertEquals("a helper that runs is fine, whatever is off", fine, of(good.copy(wirelessDebugging = false, forgotten = true)))
        assertEquals(note(Reason.WIRELESS_DEBUGGING_OFF), judged(good.copy(wirelessDebugging = false), Check.WIRELESS_DEBUGGING))
        assertEquals(problem(Reason.WIRELESS_DEBUGGING_OFF), judged(backoff.copy(wirelessDebugging = false), Check.WIRELESS_DEBUGGING))
        assertEquals(warning(Reason.NOT_ALLOWED), judged(good.copy(returns = false), Check.HELPER_RETURNS))
    }

    @Test
    fun `the key is told before Android forgets it`() {
        fun of(days: Int?, expires: Boolean? = true) = item(good.copy(keyDays = days, keyExpires = expires), Check.HELPER_KEY)
        assertEquals(fine, of(4).run { severity to reason })
        assertEquals(4, of(4).value)
        assertEquals(warning(Reason.EXPIRES_SOON), of(5).run { severity to reason })
        assertEquals(5, of(5).value)
        assertEquals("the same when Android does not say", warning(Reason.EXPIRES_SOON), of(6, null).run { severity to reason })
        assertEquals("the timeout is off", fine, of(300, false).run { severity to reason })
        assertEquals(note(Reason.UNKNOWN), of(null).run { severity to reason })
        assertEquals(problem(Reason.NOT_PAIRED), judged(good.copy(forgotten = true), Check.HELPER_KEY))
    }

    @Test
    fun `the age of the pairing`() {
        val day = 86_400_000L
        assertEquals(0, KeyAge.days(1_000, 1_000))
        assertEquals(0, KeyAge.days(1_000, 999 + day))
        assertEquals(1, KeyAge.days(1_000, 1_000 + day))
        assertNull("unknown", KeyAge.days(0, day))
        assertNull("the clock was set back", KeyAge.days(2 * day, day))
    }

    @Test
    fun `the sound of the last call`() {
        assertEquals(2, item(good, Check.CALL_INJECTION).value)
        assertEquals(1, item(good, Check.CALL_CAPTURE).value)
        assertEquals(note(Reason.NOT_TRIED), judged(good.copy(sound = null), Check.CALL_CAPTURE))
        assertEquals(problem(Reason.NOT_AVAILABLE), judged(good.copy(sound = SoundSeen(1, 0)), Check.CALL_INJECTION))
        assertEquals(note(Reason.NOT_CONFIRMED), judged(good.copy(silenceKnown = false), Check.CALL_SILENCE))
        assertEquals(note(Reason.SWITCHED_OFF_HERE), judged(good.copy(silenceWanted = false, silenceKnown = false), Check.CALL_SILENCE))
        assertEquals(Severity.WARNING to Reason.NOT_AVAILABLE, judged(good.copy(silenceHopeless = true, silenceKnown = false), Check.CALL_SILENCE))
    }

    @Test
    fun `what an old Android cannot do is said and is nothing to fix`() {
        fun old(sdk: Int) = good.copy(versions = Versions(sdk), helper = Supervisor.State.OFF, helperWanted = false, returns = false, keyDays = null, wirelessDebugging = false, callControl = false, sound = null)
        for (check in listOf(Check.HELPER, Check.HELPER_KEY, Check.WIRELESS_DEBUGGING, Check.HELPER_RETURNS, Check.CALL_CAPTURE, Check.CALL_INJECTION, Check.CALL_SILENCE)) {
            assertEquals(note(Reason.NOT_AVAILABLE), judged(old(29), check))
            assertEquals(R.string.sound_not_there_text, CheckupUi.text(item(old(29), check)))
            assertNull(CheckupUi.fix(item(old(29), check)))
            assertNotEquals(Reason.NOT_AVAILABLE, item(old(30), check).reason)
        }
        for (sdk in 29..30) assertEquals(note(Reason.NOT_AVAILABLE), judged(old(sdk), Check.CALL_CONTROL))
        assertEquals(R.string.call_control_not_there, CheckupUi.text(item(old(30), Check.CALL_CONTROL)))
        assertEquals(warning(Reason.NOT_ALLOWED), judged(old(31), Check.CALL_CONTROL))
        assertEquals(0, CheckupUi.count(Checkup.items(old(29))))
        assertEquals(note(Reason.NOT_CONFIRMED), judged(old(30), Check.CALL_CAPTURE))
        assertEquals(R.string.capture_unconfirmed, CheckupUi.text(item(old(30), Check.CALL_CAPTURE)))
        assertEquals(note(Reason.NOT_TRIED), judged(old(31), Check.CALL_CAPTURE))
        assertEquals("heard is heard", fine, judged(good.copy(versions = Versions(30)), Check.CALL_CAPTURE))
    }

    @Test
    fun `every open thing has words, and every problem a button or a reason why there is none`() {
        val without = HashSet<Pair<Check, Reason>>()
        for (facts in cases) for (i in CheckupUi.open(Checkup.items(facts))) {
            assertTrue("$i", CheckupUi.text(i) != R.string.unknown && CheckupUi.title(i.check) != R.string.unknown)
            val fix = CheckupUi.fix(i)
            if (fix != null) CheckupUi.run(fix, adbPaired = true, object : Actions {}, open = {})
            if (fix == null && (i.severity == Severity.PROBLEM || i.severity == Severity.WARNING)) without += i.check to i.reason
        }
        assertEquals(
            setOf(Check.BLUETOOTH to Reason.NOT_AVAILABLE, Check.SIM to Reason.NOT_AVAILABLE, Check.CALL_INJECTION to Reason.NOT_AVAILABLE),
            without,
        )
    }

    @Test
    fun `notes are not counted as something to do`() {
        assertEquals(0, CheckupUi.count(Checkup.items(good.copy(sound = null, silenceKnown = false, wifiConnected = false))))
        assertEquals(2, CheckupUi.count(Checkup.items(good.copy(exempt = false, callControl = false))))
        assertEquals(checks.size, CheckupUi.fine(Checkup.items(good)).size)
    }

    @Test
    fun `a report names the phone and nothing of its user`() {
        val report = Checkup.report(good, "maker", "model", "17", 37, "0.1")
        assertEquals("model", report.model)
        assertEquals(37, report.androidSdk)
        assertEquals("all fields are known here", setOf("items", "manufacturer", "model", "androidRelease", "androidSdk", "appVersion"), fields(report.javaClass))
        assertEquals(setOf("check", "severity", "reason", "value"), fields(CheckupItem::class.java))
        assertNotNull(report.itemsList)
    }

    private fun fields(type: Class<*>) = type.declaredFields.map { it.name }.filter { it.endsWith("_") && it != "bitField0_" }.map { it.removeSuffix("_") }.toSet()
}
