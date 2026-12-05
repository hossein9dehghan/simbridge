package dev.simbridge.server

import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlEngineTest {
    private val phone = FakeControlPhone()
    private var engine = phone.engine()

    private fun set(control: Control, value: Int, wait: Long = 10_000): ControlReport {
        assertTrue(control in engine.set(control, value).working)
        phone.advance(wait)
        return engine.report()
    }

    /** The process ends, and another begins. */
    private fun again(restart: Boolean = false) {
        phone.due.clear()
        if (restart) {
            phone.boot++
            phone.now = 50_000
        }
        engine = phone.engine().also { it.recover() }
        phone.advance(0)
    }

    private fun assertAsBefore() {
        assertEquals(mapOf(AirSetting.RADIOS to FakeControlPhone.RADIOS), phone.settings)
        assertNull(phone.file)
        assertEquals(0, phone.values[Control.AIRPLANE_MODE])
        assertTrue(phone.bluetooth)
        assertEquals(1, phone.values[Control.WIFI])
    }

    @Test fun theAnswerComesBeforeAnythingIsTouched() {
        assertEquals(setOf(Control.MOBILE_DATA), engine.set(Control.MOBILE_DATA, 0).working)
        assertTrue(phone.wrote.isEmpty())
        phone.advance(0)
        assertEquals(0, phone.values[Control.MOBILE_DATA])
        assertEquals(ControlReport(), engine.report())
        assertTrue("nothing of it runs on", phone.due.isEmpty())
    }

    @Test fun theWaysInOrderAndTheOneThatWorkedFirst() {
        phone.missing += Control.MOBILE_DATA to 0
        assertEquals(ControlReport(), set(Control.MOBILE_DATA, 0))
        assertEquals(ControlReport(), set(Control.MOBILE_DATA, 1))
        assertEquals(listOf(0, 1, 1), phone.wrote.map { it.second })
        // It works no more, the first one does now.
        phone.missing.clear()
        phone.idle += Control.MOBILE_DATA to 1
        assertEquals(ControlReport(), set(Control.MOBILE_DATA, 0))
        assertEquals(listOf(0, 1, 1, 1, 0), phone.wrote.map { it.second })
    }

    @Test fun whatIsNotReadBackDidNotHappen() {
        phone.idle += listOf(Control.MOBILE_DATA to 0, Control.MOBILE_DATA to 1)
        assertEquals(mapOf(Control.MOBILE_DATA to Reason.FAILED), set(Control.MOBILE_DATA, 0).failed)
        phone.advance(ControlEngine.REMEMBER_MS)
        assertEquals("for a minute", ControlReport(), engine.report())
        phone.refused += Control.LOCATION to 0
        assertEquals(Reason.NOT_ALLOWED, set(Control.LOCATION, 0).failed[Control.LOCATION])
        assertEquals(Reason.NOT_ON_THIS_PHONE, set(Control.FLASHLIGHT, 1).failed[Control.FLASHLIGHT])
        phone.refused.clear()
        assertEquals("the next one counts", emptyMap<Control, Reason>(), set(Control.LOCATION, 0).failed - Control.FLASHLIGHT)
    }

    @Test fun whatItIsAlreadyIsNotWritten() {
        assertEquals(ControlReport(), set(Control.LOCATION, 1))
        assertTrue(phone.wrote.isEmpty())
        set(Control.MEDIA, 1)
        set(Control.MEDIA, 1)
        assertEquals("a media key is pressed each time, and cannot be read back", 2, phone.wrote.size)
    }

    @Test fun oneAtATimeOfEach() {
        engine.set(Control.LOCATION, 0)
        engine.set(Control.LOCATION, 0)
        phone.advance(10_000)
        assertEquals(1, phone.wrote.size)
    }

    // ------------------------------------------------------------ airplane mode

    @Test fun airplaneModeLeavesBluetoothAndWifiAlone() {
        val report = set(Control.AIRPLANE_MODE, 1, wait = 0)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        assertTrue(phone.bluetooth)
        assertEquals(1, phone.values[Control.WIFI])
        assertEquals(FakeControlPhone.NARROW, phone.settings[AirSetting.RADIOS])
        assertEquals("what Android 13 asks for", "1", phone.settings[AirSetting.APM_BLUETOOTH])
        assertTrue(report.undo.getValue(Control.AIRPLANE_MODE) in 50..60)
        assertTrue("awake until the net is done", phone.holdUntil >= phone.now + 60_000)
        engine.seen()
        phone.advance(5_000)
        assertEquals(emptyMap<Control, Int>(), engine.seen().undo)
        phone.advance(3_600_000)
        assertEquals("an iPhone was there", 1, phone.values[Control.AIRPLANE_MODE])
        assertEquals("the settings stay while it is on", FakeControlPhone.NARROW, phone.settings[AirSetting.RADIOS])
        assertEquals(ControlReport(), set(Control.AIRPLANE_MODE, 0))
        assertAsBefore()
        phone.advance(60_000)
        assertTrue("nothing runs on", phone.due.isEmpty())
    }

    @Test fun beforeAndroid13OnlyTheRadiosAreChanged() {
        phone.sdk = 31
        phone.dropsBluetooth = true
        set(Control.AIRPLANE_MODE, 1)
        assertEquals(setOf(AirSetting.RADIOS), phone.settings.keys)
        assertTrue("switched on again", phone.bluetooth)
    }

    @Test fun aRadioThatWasOffStaysOff() {
        phone.bluetooth = false
        set(Control.AIRPLANE_MODE, 1)
        assertFalse(phone.bluetooth)
        phone.advance(120_000) // the net
        assertFalse(phone.bluetooth)
    }

    @Test fun withoutTheSettingsAirplaneModeDoesNotBegin() {
        phone.stuck = AirSetting.RADIOS
        assertEquals(Reason.FAILED, set(Control.AIRPLANE_MODE, 1).failed[Control.AIRPLANE_MODE])
        assertEquals(0, phone.wrote.size)
        assertAsBefore()
        phone.stuck = null
        phone.diskFull = true
        assertEquals("not noted, not done", Reason.FAILED, set(Control.AIRPLANE_MODE, 1).failed[Control.AIRPLANE_MODE])
        assertEquals(0, phone.wrote.size)
        phone.diskFull = false
        phone.missing += listOf(Control.AIRPLANE_MODE to 0, Control.AIRPLANE_MODE to 1)
        assertEquals(Reason.FAILED, set(Control.AIRPLANE_MODE, 1).failed[Control.AIRPLANE_MODE])
        assertAsBefore()
    }

    @Test fun aValueThatCouldNotBePutBackIsNotChanged() {
        phone.settings[AirSetting.RADIOS] = "cell,bluetooth,odd value"
        assertEquals(Reason.FAILED, set(Control.AIRPLANE_MODE, 1).failed[Control.AIRPLANE_MODE])
        assertEquals("cell,bluetooth,odd value", phone.settings[AirSetting.RADIOS])
        assertTrue(phone.wrote.isEmpty())
    }

    @Test fun theUsersOwnAirplaneModeIsLeftAsItIs() {
        phone.values[Control.AIRPLANE_MODE] = 1
        assertEquals(ControlReport(), set(Control.AIRPLANE_MODE, 1))
        phone.advance(200_000)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        assertEquals(FakeControlPhone.RADIOS, phone.settings[AirSetting.RADIOS])
        set(Control.AIRPLANE_MODE, 0)
        assertEquals("but can be ended", 0, phone.values[Control.AIRPLANE_MODE])
    }

    @Test fun endedOnThePhone() {
        set(Control.AIRPLANE_MODE, 1)
        phone.advance(5_000)
        engine.seen()
        phone.values[Control.AIRPLANE_MODE] = 0
        phone.advance(ControlEngine.WATCH_MS)
        assertAsBefore()
        assertEquals(ControlReport(), engine.report())
    }

    @Test fun aSettingThatSomebodyChangedMeanwhileIsTheirs() {
        set(Control.AIRPLANE_MODE, 1)
        phone.settings[AirSetting.RADIOS] = "cell"
        set(Control.AIRPLANE_MODE, 0)
        assertEquals("cell", phone.settings[AirSetting.RADIOS])
        assertNull(phone.settings[AirSetting.APM_BLUETOOTH])
    }

    // ------------------------------------------------------------ the net

    @Test fun noIphoneAMinuteLater() {
        set(Control.AIRPLANE_MODE, 1, wait = 0)
        val began = phone.now
        phone.advance(45_000)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        phone.advance(30_000)
        assertAsBefore()
        assertTrue(phone.now - began <= 80_000)
        assertEquals(mapOf(Control.AIRPLANE_MODE to Reason.UNDONE), engine.report().failed)
        assertEquals(emptyMap<Control, Int>(), engine.report().undo)
    }

    @Test fun anIphoneThatAskedBeforeTheChangeSettledProvesNothing() {
        engine.set(Control.AIRPLANE_MODE, 1)
        engine.seen()
        phone.advance(0)
        engine.seen()
        phone.advance(4_900)
        assertTrue(engine.seen().undo.isNotEmpty())
        phone.advance(100)
        assertTrue(engine.seen().undo.isEmpty())
    }

    @Test fun itHoldsWhenThisProcessDies() {
        set(Control.AIRPLANE_MODE, 1, wait = 0)
        again()
        assertTrue(engine.report().undo.getValue(Control.AIRPLANE_MODE) <= 60)
        phone.advance(70_000)
        assertAsBefore()
        assertEquals(Reason.UNDONE, engine.report().failed[Control.AIRPLANE_MODE])
    }

    @Test fun provenStaysProvenWhenThisProcessDies() {
        set(Control.AIRPLANE_MODE, 1)
        engine.seen()
        phone.advance(0)
        again()
        phone.advance(600_000)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        phone.values[Control.AIRPLANE_MODE] = 0
        phone.advance(ControlEngine.WATCH_MS)
        assertAsBefore()
    }

    @Test fun unprovenAtARestartIsUndoneAfterIt() {
        set(Control.AIRPLANE_MODE, 1, wait = 0)
        again(restart = true)
        phone.advance(ControlEngine.WATCH_MS)
        assertAsBefore()
    }

    @Test fun airplaneModeThatEndedWhileNobodyWatched() {
        set(Control.AIRPLANE_MODE, 1)
        phone.values[Control.AIRPLANE_MODE] = 0
        again()
        assertAsBefore()
    }

    @Test fun itDiedBetweenTheSettingsAndTheCommand() {
        set(Control.AIRPLANE_MODE, 1)
        val record = phone.file!!
        phone.values[Control.AIRPLANE_MODE] = 0
        phone.file = record.copy(air = null)
        again()
        assertAsBefore()
    }

    @Test fun notDuringACallAndAgainUntilItWorks() {
        set(Control.AIRPLANE_MODE, 1)
        phone.call = true
        phone.advance(200_000)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        phone.call = false
        phone.missing += listOf(Control.AIRPLANE_MODE to 0, Control.AIRPLANE_MODE to 1)
        phone.advance(60_000)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        phone.missing.clear()
        phone.advance(ControlEngine.WATCH_MS * 2)
        assertAsBefore()
    }

    @Test fun aCallOfAnAppForbidsTheChangeButNotTheWayBack() {
        set(Control.AIRPLANE_MODE, 1)
        phone.appCall = true
        assertEquals(Reason.IN_A_CALL, set(Control.WIFI, 0, 0).failed[Control.WIFI])
        phone.advance(80_000)
        assertAsBefore()
    }

    @Test fun whoeverAsksWakesTheNet() {
        set(Control.AIRPLANE_MODE, 1)
        phone.due.clear() // timers that stood still in sleep
        phone.now += 120_000
        engine.report()
        phone.advance(0)
        assertAsBefore()
    }

    @Test fun theServerIsStopped() {
        set(Control.AIRPLANE_MODE, 1)
        engine.seen()
        engine.end()
        assertAsBefore()
        again()
        set(Control.WIFI, 0)
        engine = phone.engine()
        engine.end() // also one that never worked
        assertAsBefore()
    }

    // ------------------------------------------------------------ refresh, Wi-Fi, restart

    @Test fun refreshIsAirplaneModeForAMoment() {
        engine.set(Control.REFRESH_NETWORK, 1)
        phone.advance(0)
        assertEquals(1, phone.values[Control.AIRPLANE_MODE])
        assertEquals(setOf(Control.REFRESH_NETWORK), engine.report().working)
        assertEquals("not a wish of the user's", emptyMap<Control, Int>(), engine.report().undo)
        engine.set(Control.AIRPLANE_MODE, 1)
        phone.advance(1_000)
        assertEquals(Reason.FAILED, engine.report().failed[Control.AIRPLANE_MODE])
        phone.advance(20_000)
        assertAsBefore()
        assertTrue(engine.report().working.isEmpty())
        phone.values[Control.AIRPLANE_MODE] = 1
        assertEquals("nothing to refresh", Reason.FAILED, set(Control.REFRESH_NETWORK, 1).failed[Control.REFRESH_NETWORK])
    }

    @Test fun aRefreshThatWasCutOff() {
        engine.set(Control.REFRESH_NETWORK, 1)
        phone.advance(0)
        again()
        phone.advance(ControlEngine.WATCH_MS)
        assertAsBefore()
        assertEquals(emptyMap<Control, Reason>(), engine.report().failed)
    }

    @Test fun wifiOffAndBack() {
        assertEquals(1, set(Control.WIFI, 0).undo.size)
        assertEquals(0, phone.values[Control.WIFI])
        engine.seen()
        phone.advance(300_000)
        assertEquals(0, phone.values[Control.WIFI])
        assertNull(phone.file)
        set(Control.WIFI, 1)
        set(Control.WIFI, 0)
        phone.advance(70_000)
        assertEquals(1, phone.values[Control.WIFI])
        assertEquals(Reason.UNDONE, engine.report().failed[Control.WIFI])
        set(Control.WIFI, 0)
        again(restart = true)
        assertEquals(1, phone.values[Control.WIFI])
    }

    @Test fun wifiOffWithoutUsbDebugging() {
        phone.usb = false
        assertEquals(Reason.NEEDS_USB_DEBUGGING, set(Control.WIFI, 0).failed[Control.WIFI])
        assertEquals(1, phone.values[Control.WIFI])
    }

    @Test fun neverInACall() {
        phone.call = true
        for (control in listOf(Control.AIRPLANE_MODE, Control.REFRESH_NETWORK, Control.MOBILE_DATA, Control.DATA_SIM, Control.DATA_ROAMING, Control.WIFI, Control.LOCATION, Control.RESTART)) {
            assertEquals("$control", Reason.IN_A_CALL, set(control, 0).failed[control])
        }
        assertTrue(phone.wrote.isEmpty())
        set(Control.DO_NOT_DISTURB, 1)
        assertEquals(1, phone.values[Control.DO_NOT_DISTURB])
        phone.emergencyCall = true
        assertEquals(Reason.IN_A_CALL, set(Control.DO_NOT_DISTURB, 0).failed[Control.DO_NOT_DISTURB])
    }

    @Test fun aRestartComesAfterTheAnswerAndACallStopsIt() {
        engine.set(Control.RESTART, 1)
        phone.advance(1_000)
        assertTrue(phone.wrote.isEmpty())
        phone.call = true
        phone.advance(1_000)
        assertEquals(Reason.IN_A_CALL, engine.report().failed[Control.RESTART])
        assertTrue(phone.wrote.isEmpty())
        phone.call = false
        assertEquals("it did not happen", Reason.FAILED, set(Control.RESTART, 1, 60_000).failed[Control.RESTART])
        assertEquals(2, phone.wrote.size)
    }
}
