package dev.simbridge.controls

import dev.simbridge.R
import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.server.ControlReport
import dev.simbridge.server.ControlRequests
import dev.simbridge.server.NetworkMode
import dev.simbridge.ui.model.ControlsUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlCenterTest {
    private class Due(val at: Long, val action: () -> Unit)

    /** The phone, the server and time. The server answers 10 ms after it was asked and needs a second for a wish. */
    private inner class Phone : ControlCenter.World, ControlRequests {
        var now = 5_000_000L
        val due = ArrayList<Due>()
        val values = HashMap(ControlCenter.ALL.associateWith { 0 })
        val missing = HashSet<Control>()
        var ownWorks = true
        var ownChanges = true
        val owned = ArrayList<Pair<Control, Int>>()
        val asked = ArrayList<String>()
        var report = ControlReport()

        /** The server's end of a wish: null = it works. */
        var fails: Reason? = null
        var works = true
        var changes = 0
        var held = false
        var alarmMs: Long? = null
        var watched = false
        override var allowed = true
        override var helper = true

        override fun ask(request: (ControlRequests) -> ControlReport, then: (ControlReport?) -> Unit) {
            later(10) { then(if (helper) request(this) else null) }
        }

        var modes: Map<Control, NetworkMode>? = emptyMap()
        override fun networkModes() = modes

        override fun controlState() = report.also { asked += "state" }
        override fun controlSeen(): ControlReport {
            asked += "seen"
            report = report.copy(undo = emptyMap())
            return report
        }

        override fun controlSet(control: Control, value: Int): ControlReport {
            asked += "$control $value"
            report = report.copy(working = report.working + control)
            later(1_000) {
                if (works && fails == null) values[control] = value
                if (works && fails == null && control in ControlsPort.NETWORK_MODES) modes = mapOf(control to NetworkMode(value, OPTIONS))
                report = report.copy(
                    working = report.working - control, failed = fails?.let { report.failed + (control to it) } ?: report.failed,
                    undo = if (control == Control.AIRPLANE_MODE && value == 1) mapOf(control to 60) else report.undo,
                )
            }
            return report
        }

        override fun read(control: Control) = if (control in missing) null else ControlCenter.Reading(values[control], if (control == Control.RING_VOLUME) 15 else 0)

        override fun own(control: Control, value: Int): Boolean {
            owned += control to value
            if (ownWorks && ownChanges) values[control] = value
            return ownWorks
        }

        override fun later(delayMs: Long, action: () -> Unit) {
            due += Due(now + delayMs, action)
        }

        override fun alarm(atMs: Long?) {
            alarmMs = atMs
        }

        override fun hold(on: Boolean) {
            held = on
        }

        override fun watch(on: Boolean) {
            watched = on
        }

        override fun changed() {
            changes++
        }

        override fun nowMs() = now
        override fun wallMs() = now

        fun advance(ms: Long) {
            val end = now + ms
            while (true) {
                val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
                due.remove(next)
                now = maxOf(now, next.at)
                next.action()
            }
            now = end
        }
    }

    private val phone = Phone()
    private val center = ControlCenter(phone)

    private fun item(control: Control): ControlItem = center.items().single { it.control == control }

    @Test fun everyControlIsThereWithItsReason() {
        phone.missing += Control.DATA_SIM
        assertEquals(ControlCenter.ALL, center.items().map { it.control })
        assertEquals(15, item(Control.RING_VOLUME).most)
        assertEquals(Reason.NOT_ON_THIS_PHONE, item(Control.DATA_SIM).reason)
        assertFalse(item(Control.DATA_SIM).known)
        phone.helper = false
        assertEquals(Reason.NEEDS_HELPER, item(Control.WIFI).reason)
        assertTrue("it can be read all the same", item(Control.WIFI).known)
        for (control in ControlCenter.OWN) assertEquals("$control", Reason.REASON_UNSPECIFIED, item(control).reason)
    }

    @Test fun theAnswerComesFirstAndTheValueIsWhatWasRead() {
        center.set(Control.MOBILE_DATA, 1)
        assertTrue(item(Control.MOBILE_DATA).working)
        assertEquals(0, item(Control.MOBILE_DATA).value)
        assertEquals(emptyList<String>(), phone.asked)
        assertTrue(phone.held)
        phone.advance(5_000)
        assertFalse(item(Control.MOBILE_DATA).working)
        assertEquals(1, item(Control.MOBILE_DATA).value)
        assertEquals("MOBILE_DATA 1", phone.asked.first())
        assertFalse(phone.held)
        assertEquals(ControlCenter.Last(Control.MOBILE_DATA, 1, phone.now).copy(atMs = 0), center.last!!.copy(atMs = 0))
        assertTrue("nothing runs on", phone.due.isEmpty())
    }

    @Test fun whatTheAppMayChangeItDoes() {
        center.set(Control.FLASHLIGHT, 1)
        phone.advance(1_000)
        assertEquals(listOf(Control.FLASHLIGHT to 1), phone.owned)
        assertEquals(emptyList<String>(), phone.asked)
        assertEquals(1, item(Control.FLASHLIGHT).value)
        center.set(Control.MEDIA, 2)
        phone.advance(1_000)
        assertFalse(item(Control.MEDIA).working)
    }

    @Test fun whereAndroidRefusedTheAppTheServerDoesIt() {
        phone.ownWorks = false
        center.set(Control.RING_VOLUME, 7)
        phone.advance(5_000)
        assertEquals(7, item(Control.RING_VOLUME).value)
        phone.ownWorks = true
        phone.ownChanges = false // it says yes and nothing happens
        center.set(Control.RING_VOLUME, 9)
        phone.advance(10_000)
        assertEquals(9, item(Control.RING_VOLUME).value)
        phone.helper = false
        center.set(Control.SOUND_MODE, 2)
        phone.advance(10_000)
        assertEquals(Reason.NOT_ALLOWED, item(Control.SOUND_MODE).failed)
        center.set(Control.FLASHLIGHT, 1)
        phone.advance(10_000)
        assertEquals(Reason.FAILED, item(Control.FLASHLIGHT).failed)
    }

    @Test fun howItEndedIsSaidForAMinute() {
        phone.fails = Reason.NOT_ALLOWED
        center.set(Control.LOCATION, 1)
        phone.advance(5_000)
        assertEquals(Reason.NOT_ALLOWED, item(Control.LOCATION).failed)
        assertNull("only what happened", center.last)
        center.set(Control.LOCATION, 1)
        assertEquals("the new one counts", Reason.REASON_UNSPECIFIED, item(Control.LOCATION).failed)
        phone.advance(120_000)
        assertEquals(Reason.REASON_UNSPECIFIED, item(Control.LOCATION).failed)
    }

    @Test fun theServerSaysItIsDoneAndItIsNot() {
        phone.works = false
        center.set(Control.LOCATION, 1)
        phone.advance(10_000)
        assertEquals(Reason.FAILED, item(Control.LOCATION).failed)
        assertEquals(0, item(Control.LOCATION).value)
    }

    @Test fun theServerGoesAwayInTheMiddle() {
        center.set(Control.MOBILE_DATA, 1)
        phone.advance(450)
        phone.helper = false
        phone.advance(5_000)
        assertTrue("it may come back", item(Control.MOBILE_DATA).working)
        phone.helper = true
        phone.advance(5_000)
        assertFalse(item(Control.MOBILE_DATA).working)
        assertEquals(1, item(Control.MOBILE_DATA).value)
        center.set(Control.MOBILE_DATA, 0)
        phone.advance(450)
        phone.helper = false
        phone.advance(120_000)
        assertFalse(item(Control.MOBILE_DATA).working)
        assertTrue(phone.due.isEmpty())
    }

    @Test fun theNewestWishCounts() {
        center.set(Control.RING_VOLUME, 3)
        for (volume in 4..9) center.set(Control.RING_VOLUME, volume)
        phone.advance(10_000)
        assertEquals(9, item(Control.RING_VOLUME).value)
        assertEquals(listOf(3, 9), phone.owned.map { it.second })
        center.set(Control.RESTART, 1)
        center.set(Control.RESTART, 1)
        phone.advance(10_000)
        assertEquals("not kept for later", 1, phone.asked.count { it == "RESTART 1" })
    }

    @Test fun anIphoneThatAsksIsTheProof() {
        center.set(Control.AIRPLANE_MODE, 1)
        phone.advance(3_000)
        assertTrue(item(Control.AIRPLANE_MODE).undoInS in 1..60)
        assertNotNull(phone.alarmMs)
        assertTrue("awake until it is proven", phone.held)
        phone.asked.clear()
        center.seen()
        phone.advance(100)
        assertEquals(listOf("seen"), phone.asked)
        assertEquals(0, item(Control.AIRPLANE_MODE).undoInS)
        assertNull(phone.alarmMs)
        assertFalse(phone.held)
        phone.asked.clear()
        center.seen()
        phone.advance(60_000)
        assertEquals("nothing to prove", emptyList<String>(), phone.asked)
    }

    @Test fun whatTheServerTookBackIsSaid() {
        center.set(Control.AIRPLANE_MODE, 1)
        phone.advance(3_000)
        phone.values[Control.AIRPLANE_MODE] = 0
        phone.report = ControlReport(failed = mapOf(Control.AIRPLANE_MODE to Reason.UNDONE))
        phone.advance(ControlCenter.NET_MS + 100)
        assertEquals(Reason.UNDONE, item(Control.AIRPLANE_MODE).failed)
        assertEquals(0, item(Control.AIRPLANE_MODE).undoInS)
    }

    @Test fun theAlarmAsksAServerWhoseTimersSlept() {
        center.set(Control.AIRPLANE_MODE, 1)
        phone.advance(3_000)
        phone.due.clear()
        phone.asked.clear()
        center.onAlarm()
        phone.advance(50)
        assertEquals(listOf("state"), phone.asked)
    }

    @Test fun afterARestartOfTheAppTheNetIsLookedFor() {
        phone.report = ControlReport(undo = mapOf(Control.AIRPLANE_MODE to 20))
        center.seen() // it does not know yet
        phone.advance(50)
        assertEquals(listOf("seen"), phone.asked)
        phone.helper = false
        center.onHint()
        phone.asked.clear()
        phone.helper = true
        center.onHint()
        phone.advance(50)
        assertEquals(listOf("state"), phone.asked)
    }

    @Test fun theSwitchOfTheUser() {
        center.allow(false)
        assertFalse(center.allowed)
        assertTrue(phone.changes > 0)
        center.watch(true)
        assertTrue(phone.watched)
    }

    @Test fun theNetworkModesAreTheServersReading() {
        val sim = Control.NETWORK_MODE_1
        phone.values -= ControlsPort.NETWORK_MODES.toSet()
        phone.helper = false
        assertEquals(Reason.NEEDS_HELPER, item(sim).reason)
        phone.helper = true
        phone.modes = null // it reads them while it answers
        center.onHint()
        phone.advance(500)
        assertEquals("nothing is shown that is not known", Reason.NOT_ON_THIS_PHONE, item(sim).reason)
        phone.modes = mapOf(sim to NetworkMode(5, OPTIONS))
        phone.advance(2_000)
        assertEquals(listOf(5, true, OPTIONS, Reason.REASON_UNSPECIFIED), item(sim).run { listOf(value, known, optionsList, reason) })
        assertEquals("the other slot is empty", Reason.NOT_ON_THIS_PHONE, item(Control.NETWORK_MODE_2).reason)
        phone.missing += sim
        assertEquals("no SIM", Reason.NOT_ON_THIS_PHONE, item(sim).reason)
        phone.missing -= sim

        center.set(sim, 4)
        phone.advance(500)
        assertEquals(5 to true, item(sim).run { value to working })
        phone.advance(2_000)
        assertEquals("with the end comes the value", 4 to false, item(sim).run { value to working })
        assertEquals(ControlCenter.Last(sim, 4, phone.wallMs()), center.last?.copy(atMs = phone.wallMs()))
        // The server takes it back because the SIM found no network.
        phone.modes = mapOf(sim to NetworkMode(5, OPTIONS))
        phone.report = ControlReport(failed = mapOf(sim to Reason.NO_SERVICE))
        phone.advance(6_000)
        assertEquals(5 to Reason.NO_SERVICE, item(sim).run { value to failed })
        phone.advance(200_000)
        val asked = phone.asked.size
        phone.advance(200_000)
        assertEquals("then nobody asks any more", asked, phone.asked.size)
    }

    @Test fun anIphoneThatAsksGetsTheNetworkModesOfNow() {
        center.onHint()
        phone.advance(1_000)
        phone.modes = mapOf(Control.NETWORK_MODE_1 to NetworkMode(3, OPTIONS))
        center.seen()
        phone.advance(100)
        assertEquals("asked a moment ago", 0, item(Control.NETWORK_MODE_1).value)
        phone.advance(ControlCenter.STALE_MS)
        center.seen()
        phone.advance(100)
        assertEquals(3, item(Control.NETWORK_MODE_1).value)
    }

    @Test fun everyControlHasAName() {
        for (control in ControlCenter.ALL) assertNotNull("$control", ControlsUi.last(ControlCenter.Last(control, 1, 5)))
        assertEquals(R.string.control_vibrate, ControlsUi.last(ControlCenter.Last(Control.SOUND_MODE, 1, 5))!!.word)
        assertEquals(R.string.control_off, ControlsUi.last(ControlCenter.Last(Control.WIFI, 0, 5))!!.word)
        assertNull(ControlsUi.last(ControlCenter.Last(Control.RESTART, 1, 5))!!.word)
        assertNull(ControlsUi.last(null))
    }

    private companion object {
        val OPTIONS = listOf(5, 4, 3, 2)
    }
}
