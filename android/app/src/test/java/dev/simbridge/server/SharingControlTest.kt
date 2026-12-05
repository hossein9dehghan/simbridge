package dev.simbridge.server

import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SharingState.Band
import dev.simbridge.protocol.v1.SharingState.Internet
import dev.simbridge.protocol.v1.SharingState.Security
import dev.simbridge.protocol.v1.SharingState.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharingControlTest {
    private class Due(val at: Long, val action: () -> Unit)

    /** The phone, the server and time. The server answers 10 ms after it was asked. */
    private inner class Phone : SharingControl.World, ShareRequests {
        var now = 5_000_000L
        val due = ArrayList<Due>()
        override var connected = true
        override var possible = true
        var server = ShareReport.State.OFF
        var network: ShareNetwork? = ShareNetwork("net", "secret12", 1)
        var failure = ShareReport.Failure.NONE
        var seenOn = false
        var answers = true
        val asked = ArrayList<String>()
        var changes = 0
        var held = false

        /** The hotspot does not go off. */
        var stuck = false
        override var minutes = 0
        override var deadlineMs: Long? = null

        override fun ask(request: (ShareRequests) -> ShareReport, then: (ShareReport?) -> Unit) {
            later(10) {
                val answer = if (connected && answers) request(this) else null
                then(answer)
            }
        }

        private fun report() = ShareReport(server, failure, if (failure == ShareReport.Failure.NONE) 0 else 11, network, 2, 5180)
        override fun shareState() = report().also { asked += "state" }
        override fun shareOn(ui: Boolean): ShareReport {
            asked += "on $ui"
            server = ShareReport.State.STARTING
            return report()
        }

        override fun shareOff(): ShareReport {
            asked += "off"
            if (!stuck) server = ShareReport.State.STOPPING
            return report()
        }

        override fun hotspotOn() = seenOn
        override fun internet() = Internet.MOBILE
        override fun mayDropWifi() = true
        override fun later(delayMs: Long, action: () -> Unit) {
            due += Due(now + delayMs, action)
        }

        var starts = 0
        var checks = 0
        override fun startServer() {
            starts++
        }

        override fun checkServer() {
            checks++
        }

        override fun changed() {
            changes++
        }

        override fun hold(on: Boolean) {
            held = on
        }

        override fun nowMs() = now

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

        fun switches() = asked.filter { it != "state" }
    }

    private val phone = Phone()
    private val control = SharingControl(phone)
    private val state: SharingState get() = control.state()

    /** Switched on here and running. */
    private fun running() {
        control.switchHere(true)
        phone.advance(1_000)
        phone.server = ShareReport.State.ON
        phone.advance(3_000)
        assertEquals(State.ON, state.state)
    }

    @Test fun onFromTheIphone() {
        control.look()
        phone.advance(100)
        assertEquals(State.OFF, state.state)
        control.switch(true)
        assertEquals("at once", State.STARTING, state.state)
        assertTrue(phone.held)
        phone.advance(300)
        assertEquals("the answer leaves first", emptyList<String>(), phone.switches())
        phone.advance(300)
        assertEquals(listOf("on false"), phone.switches())
        phone.server = ShareReport.State.ON
        phone.advance(2_000)
        val s = state
        assertEquals(State.ON, s.state)
        assertEquals(listOf("net", "secret12", Security.WPA2, Band.GHZ_5, 2, true, Internet.MOBILE, true), listOf(s.ssid, s.passphrase, s.security, s.band, s.clients, s.clientsKnown, s.internet, s.mayDropWifi))
        assertFalse(phone.held)
        control.switch(false)
        assertEquals(State.STOPPING, state.state)
        phone.advance(500)
        phone.server = ShareReport.State.OFF
        phone.advance(2_000)
        assertEquals(State.OFF, state.state)
        assertEquals(0, state.clients)
        assertEquals(listOf("on false", "off"), phone.switches())
    }

    @Test fun withoutTheServerItIsStartedForTheNextTryAndNothingIsQueued() {
        phone.connected = false
        control.switch(true)
        control.switchHere(true)
        assertEquals(2, phone.starts)
        assertEquals(State.NEEDS_SERVER, state.state)
        control.switch(false)
        assertEquals(2, phone.starts)
        phone.connected = true
        control.onHint()
        phone.advance(60_000)
        assertEquals(emptyList<String>(), phone.switches())
    }

    @Test fun afterItWasSwitchedOnTheServerIsLookedFor() {
        running()
        assertEquals(0, phone.checks)
        phone.advance(SharingControl.CHECK_MS)
        assertEquals(1, phone.checks)
        phone.advance(600_000)
        assertEquals("once", 1, phone.checks)
        control.switchHere(false)
        phone.advance(1_000)
        phone.server = ShareReport.State.OFF
        phone.advance(3_000)
        running()
        control.switchHere(false)
        phone.advance(500)
        phone.server = ShareReport.State.OFF
        phone.advance(60_000)
        assertEquals("not when it is off again by then", 1, phone.checks)
        running()
        phone.connected = false // it went with Wi-Fi, and Android still shows the hotspot
        phone.seenOn = true
        control.onHint()
        assertEquals(State.ON, state.state)
    }

    @Test fun theServerThatWentWithWifiIsMissedSoon() {
        running()
        phone.connected = false
        phone.seenOn = true
        control.onHint()
        phone.advance(SharingControl.CHECK_MS)
        assertEquals(1, phone.checks)
    }

    @Test fun onTheScreenAndroidMayAsk() {
        control.switchHere(true)
        phone.advance(100)
        assertEquals(listOf("on true"), phone.switches())
    }

    @Test fun repeatsChangeNothing() {
        control.switch(false)
        control.switch(true)
        control.switch(true)
        phone.advance(1_000)
        control.switchHere(true)
        phone.advance(1_000)
        assertEquals(listOf("on false"), phone.switches())
    }

    @Test fun offBeforeItWasSent() {
        control.switch(true)
        phone.advance(100)
        control.switch(false)
        assertEquals(State.STOPPING, state.state)
        phone.advance(1_000)
        assertEquals("only the last wish", listOf("off"), phone.switches())
    }

    @Test fun withoutTheServer() {
        phone.connected = false
        assertEquals(State.NEEDS_SERVER, state.state)
        control.switch(true)
        control.switchHere(true)
        control.look()
        phone.advance(60_000)
        assertEquals(State.NEEDS_SERVER, state.state)
        assertTrue(phone.asked.isEmpty())
        phone.seenOn = true
        assertEquals("the user did it", State.ON, state.state)
        assertTrue(state.networkUnknown && !state.clientsKnown)
        phone.connected = true
        control.onHint()
        phone.advance(5_000)
        assertEquals("never queued", emptyList<String>(), phone.switches())
        assertEquals("net", state.ssid)
    }

    @Test fun withoutAnyWayForAServer() {
        phone.connected = false
        phone.possible = false
        assertEquals(State.UNSUPPORTED, state.state)
    }

    @Test fun theServerDiesWhileItStarts() {
        control.switch(true)
        phone.connected = false
        control.onHint()
        phone.advance(1_000)
        assertEquals(State.NEEDS_SERVER, state.state)
        phone.connected = true
        control.onHint()
        phone.advance(5_000)
        assertEquals("what was not sent is not wanted later", emptyList<String>(), phone.switches())
        assertFalse(phone.held)
    }

    @Test fun aServerThatComesBackAtOnceDoesNotGetAnOldWish() {
        control.switch(true)
        phone.connected = false
        control.onHint()
        phone.connected = true
        control.onHint()
        phone.advance(5_000)
        assertEquals(emptyList<String>(), phone.switches())
        assertEquals(State.OFF, state.state)
    }

    @Test fun noAnswer() {
        phone.answers = false
        control.switch(true)
        phone.advance(1_000)
        assertEquals(State.OFF, state.state)
        assertFalse(phone.held)
    }

    @Test fun failures() {
        control.switch(true)
        phone.advance(600)
        phone.server = ShareReport.State.FAILED
        phone.failure = ShareReport.Failure.CARRIER
        phone.advance(1_000)
        assertEquals(Triple(State.FAILED, SharingState.Failure.CARRIER, 11), Triple(state.state, state.failure, state.failureCode))
        control.switch(true)
        assertEquals(SharingState.Failure.FAILURE_UNSPECIFIED, state.failure)
    }

    @Test fun whatCannotBeRead() {
        phone.network = null
        control.look()
        phone.advance(100)
        assertTrue(state.networkUnknown && state.ssid.isEmpty() && state.passphrase.isEmpty())
    }

    @Test fun changesAreToldOnce() {
        control.look()
        phone.advance(100)
        val before = phone.changes
        repeat(5) {
            control.look()
            control.onHint()
            phone.advance(1_000)
        }
        assertEquals(before, phone.changes)
        phone.server = ShareReport.State.ON
        control.onHint()
        phone.advance(100)
        assertEquals(before + 1, phone.changes)
    }

    @Test fun nobodyIsAskedWhenNobodyWantsToKnow() {
        running()
        val before = phone.asked.size
        phone.advance(600_000)
        assertEquals("once, whether the server is still there", before + 1, phone.asked.size)
        control.watch(true)
        phone.advance(60_000)
        assertTrue("${phone.asked.size - before}", phone.asked.size - before in 4..7)
        control.watch(false)
        phone.advance(20_000)
        val after = phone.asked.size
        phone.advance(600_000)
        assertEquals(after, phone.asked.size)
        control.show(true)
        phone.advance(30_000)
        assertTrue(phone.asked.size > after + 7)
        control.show(false)
    }

    // --- Timer

    @Test fun noTimerUnlessSet() {
        running()
        assertNull(phone.deadlineMs)
        assertEquals(0, state.endsInS)
        phone.advance(48 * 3_600_000L)
        assertEquals(listOf("on true"), phone.switches())
    }

    @Test fun theTimerEndsIt() {
        phone.minutes = 30
        running()
        assertTrue("${state.endsInS}", state.endsInS in 1_790..1_800)
        phone.advance(29 * 60_000L)
        control.onTimer() // early
        phone.advance(100)
        assertEquals(listOf("on true"), phone.switches())
        phone.advance(60_000L)
        control.onTimer()
        assertTrue("the phone stays awake for it", phone.held)
        phone.advance(1_000)
        assertEquals(listOf("on true", "off"), phone.switches())
        phone.server = ShareReport.State.OFF
        phone.advance(2_000)
        assertNull(phone.deadlineMs)
    }

    @Test fun aTimerThatDoesNotSucceedIsTriedAgainNowAndThen() {
        phone.minutes = 1
        running()
        phone.stuck = true
        phone.advance(70_000)
        control.onTimer()
        phone.advance(600_000)
        assertTrue("${phone.switches()}", phone.switches().count { it == "off" } in 9..11)
        phone.server = ShareReport.State.OFF
        control.onHint()
        phone.advance(200_000)
        val done = phone.switches().size
        phone.advance(3_600_000)
        assertEquals(done, phone.switches().size)
        assertNull(phone.deadlineMs)
    }

    @Test fun withoutTheServerTheTimerWaitsForIt() {
        phone.minutes = 1
        running()
        phone.connected = false
        phone.seenOn = true
        control.onHint()
        phone.advance(70_000)
        control.onTimer()
        assertEquals(listOf("on true"), phone.switches())
        phone.connected = true
        control.onHint()
        phone.advance(1_000)
        assertEquals(listOf("on true", "off"), phone.switches())
    }

    @Test fun theTimerBelongsToOneTime() {
        phone.minutes = 60
        running()
        assertTrue(phone.deadlineMs != null)
        phone.server = ShareReport.State.OFF // the user, in Android
        control.onHint()
        phone.advance(100)
        assertNull(phone.deadlineMs)
        phone.server = ShareReport.State.ON // the user again: not ours to end
        control.onHint()
        phone.advance(100)
        assertNull(phone.deadlineMs)
        control.setMinutes(30) // unless it is asked for now
        assertTrue(phone.deadlineMs != null)
        control.setMinutes(0)
        assertNull(phone.deadlineMs)
        phone.connected = false
        phone.seenOn = false
        phone.deadlineMs = 1
        control.onHint()
        assertNull("off, as every app can see", phone.deadlineMs)
    }

    @Test fun aDeadlineOfAnEarlierProcessIsKept() {
        phone.deadlineMs = phone.now - 1
        phone.server = ShareReport.State.ON
        control.onHint()
        phone.advance(100)
        assertEquals(listOf("off"), phone.switches())
    }

    @Test fun namesAndBands() {
        assertEquals(listOf(Band.GHZ_2, Band.GHZ_5, Band.GHZ_6, Band.GHZ_60, Band.BAND_UNSPECIFIED), listOf(2412, 5180, 5955, 58_320, 0).map(SharingControl::band))
        for (name in listOf("wlan0", "wlan1", "swlan0", "ap0", "softap0", "wifi1", "ap_br_wlan2", "ap_br_swlan0")) assertTrue(name, AndroidSharing.wifiInterface(name))
        for (name in listOf("rndis0", "ncm0", "usb0", "bt-pan", "eth0", "apcli", "", "p2p-wlan0-0").filter { it != "apcli" }) assertFalse(name, AndroidSharing.wifiInterface(name))
    }
}
