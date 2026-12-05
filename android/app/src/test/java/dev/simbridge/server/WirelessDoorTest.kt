package dev.simbridge.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the helper may be started, and when Wireless debugging is switched on and off again. */
class WirelessDoorTest {
    /** A phone as Android behaves: it remembers the setting, trusts some networks, and switches off when Wi-Fi goes. */
    private class Phone : WirelessDoor.World {
        override var wireless: Boolean? = true
        override var developer: Boolean? = true
        override var usb: Boolean? = false
        var permission = true
        var consent = true
        override val mayWrite get() = permission && consent
        override var boot = 1
        override var memory = DoorMemory()
        var time = 0L
        override fun now() = time
        val writes = mutableListOf<Boolean>()
        var due: Long? = null

        /** Android puts it back to off, as in a network it must ask about. */
        var refuses = false
        override fun write(on: Boolean): Boolean {
            if (!permission) return false
            writes += on
            wireless = on && !refuses
            return true
        }

        override fun timer(delayMs: Long?) {
            due = delayMs?.let { time + it }
        }
    }

    private val phone = Phone()
    private val said = mutableListOf<String>()
    private var waiting = false
    private lateinit var door: WirelessDoor

    private val out = object : WirelessDoor.Out {
        override fun go() {
            said += "go"
        }

        override fun blocked(block: Block) {
            said += block.name
            waiting = true
        }

        /** Like the supervisor: what waits asks again. */
        override fun unblocked() {
            if (!waiting) return
            waiting = false
            said += "way"
            door.ask()
        }

        override fun working(text: String) = Unit
    }

    /** The process starts (again). */
    private fun process() {
        door = WirelessDoor(phone, out)
        door.start()
    }

    private fun later(ms: Long) {
        val end = phone.time + ms
        while (true) {
            val due = phone.due ?: break
            if (due > end) break
            phone.time = maxOf(phone.time, due)
            phone.due = null
            door.onTimer()
        }
        phone.time = end
    }

    private fun wifi(id: Long?, print: String = "home") = door.onWifi(id?.let { WirelessDoor.Wifi(it, print) })

    private fun setting(on: Boolean) {
        phone.wireless = on
        door.onSetting()
    }

    /** Android forgets the setting; the process comes back when Android says so. */
    private fun restart(wireless: Boolean = false) {
        phone.boot++
        phone.wireless = wireless
        phone.due = null
        phone.writes.clear()
        said.clear()
        process()
        door.recover()
    }

    /** The helper ran in the network "home" with Wireless debugging on. */
    private fun usedBefore() {
        process()
        wifi(1)
        later(60_000)
        door.ask()
        door.onConnected()
        assertEquals(listOf("home"), phone.memory.networks)
        said.clear()
    }

    // --- After a restart

    @Test fun `after a restart it is turned on again and left on, as it was`() {
        usedBefore()
        restart()
        door.ask()
        assertEquals(listOf("NO_WIFI"), said)
        later(3_600_000)
        assertEquals("nothing happens without Wi-Fi", listOf("NO_WIFI"), said)
        assertTrue(phone.writes.isEmpty())
        wifi(2)
        later(4_999)
        assertTrue("it settles first", phone.writes.isEmpty())
        later(1)
        assertEquals(listOf(true), phone.writes)
        door.onSetting()
        later(3_000)
        assertEquals(listOf("NO_WIFI", "way", "go"), said)
        door.onConnected()
        later(3_600_000)
        assertEquals("left on", listOf(true), phone.writes)
        assertEquals(Did.TURNED_ON, phone.memory.did)
        assertFalse(phone.memory.recovering)
    }

    @Test fun `still on after a restart, nothing is written`() {
        usedBefore()
        restart(wireless = true)
        door.ask()
        wifi(2)
        later(5_000)
        assertEquals("go", said.last())
        assertTrue(phone.writes.isEmpty())
        assertEquals(Did.NOTHING, phone.memory.did)
    }

    @Test fun `what Android switches off while the phone shuts down is nobody's choice`() {
        usedBefore()
        door.onShutdown()
        setting(false)
        later(20_000)
        assertFalse(phone.memory.userOff)
        restart()
        wifi(2)
        door.ask()
        later(10_000)
        assertEquals(listOf(true), phone.writes)
    }

    @Test fun `many restarts are all the same`() {
        usedBefore()
        repeat(20) {
            restart()
            door.ask()
            wifi(100L + it)
            later(10_000)
            assertEquals("restart $it", listOf(true), phone.writes)
            assertEquals("go", said.last())
            door.onConnected()
            later(60_000)
            assertEquals(1, phone.memory.networks.size)
        }
    }

    @Test fun `a broadcast that comes again changes nothing while it runs`() {
        usedBefore()
        restart()
        wifi(2)
        door.ask()
        door.recover()
        later(8_000)
        door.recover()
        later(60_000)
        assertEquals(listOf(true), phone.writes)
        assertEquals(1, said.count { it == "go" })
    }

    @Test fun `without Wi-Fi nothing is tried, and a try ends with it`() {
        process()
        wifi(1)
        door.ask()
        later(5_000)
        assertEquals(listOf("go"), said)
        wifi(null)
        assertEquals(listOf("go", "NO_WIFI"), said)
        assertNull(phone.due)
        wifi(1)
        later(5_000)
        assertEquals(listOf("go", "NO_WIFI", "way", "go"), said)
    }

    @Test fun `a network that comes and goes gets no tries`() {
        usedBefore()
        restart()
        door.ask()
        repeat(50) {
            wifi(it + 10L)
            later(3_000)
            wifi(null)
            later(1_000)
        }
        assertTrue(phone.writes.isEmpty())
        assertEquals(listOf("NO_WIFI"), said)
    }

    @Test fun `Wi-Fi goes while it is being turned on`() {
        usedBefore()
        restart()
        wifi(2)
        door.ask()
        later(6_000)
        assertEquals(listOf(true), phone.writes)
        setting(false) // Android
        wifi(null)
        later(60_000)
        assertEquals("NO_WIFI", said.last())
        wifi(3)
        later(10_000)
        assertEquals("go", said.last())
        assertFalse(phone.memory.userOff)
    }

    // --- The permission and the consent

    @Test fun `without the permission or the consent nothing is ever written`() {
        for ((permission, consent) in listOf(false to true, true to false, false to false)) {
            val before = phone.memory
            phone.permission = permission
            phone.consent = consent
            restart()
            wifi(phone.boot + 1L)
            door.ask()
            later(3_600_000)
            assertEquals("OFF", said.last())
            assertTrue(phone.writes.isEmpty())
            // The one thing to do, by hand: the rest goes by itself.
            setting(true)
            assertEquals("go", said.last())
            assertTrue(phone.writes.isEmpty())
            assertTrue("nothing is remembered about networks", phone.memory.networks.isEmpty())
            phone.memory = before
        }
    }

    @Test fun `consent given while it waits goes on at once, for a moment only as it is off`() {
        phone.consent = false
        phone.wireless = false
        phone.usb = true
        process()
        wifi(1)
        door.ask()
        later(5_000)
        assertEquals("OFF", said.last())
        phone.consent = true
        door.onConsent()
        assertTrue(phone.memory.userOff)
        later(3_000)
        assertEquals(listOf(true), phone.writes)
        door.onConnected()
        assertEquals(listOf(true, false), phone.writes)
    }

    @Test fun `taking the consent back ends a moment at once and forgets the networks`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        assertEquals(listOf(true), phone.writes)
        phone.consent = false
        door.onConsent()
        assertEquals(listOf(true, false), phone.writes)
        assertTrue(phone.memory.networks.isEmpty())
        later(3_600_000)
        assertEquals(2, phone.writes.size)
    }

    @Test fun `developer options that are off stay off`() {
        usedBefore()
        phone.developer = false
        restart()
        wifi(2)
        door.ask()
        later(60_000)
        assertEquals("DEVELOPER_OFF", said.last())
        assertTrue(phone.writes.isEmpty())
    }

    // --- Somebody switched it off

    /** While Wi-Fi was there, by hand. */
    private fun switchedOffByUser(usb: Boolean) {
        usedBefore()
        phone.usb = usb
        setting(false)
        later(10_000)
        assertTrue(phone.memory.userOff)
    }

    @Test fun `what somebody switched off is left off`() {
        switchedOffByUser(usb = true)
        door.ask()
        later(3_600_000)
        assertEquals(listOf("SWITCHED_OFF"), said)
        assertTrue(phone.writes.isEmpty())
        wifi(9) // also after Wi-Fi was gone
        later(3_600_000)
        assertTrue(phone.writes.isEmpty())
        door.retry() // and whatever is tapped
        door.ask()
        later(3_600_000)
        assertTrue(phone.writes.isEmpty())
        setting(true)
        assertEquals("go", said.last())
        assertFalse(phone.memory.userOff)
    }

    @Test fun `after a restart it is on for a moment, and off again when the helper runs`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        assertEquals("go", said.last())
        assertEquals(Did.MOMENT, phone.memory.did)
        later(2_000)
        door.onConnected()
        door.onSetting()
        later(3_600_000)
        assertEquals(listOf(true, false), phone.writes)
        assertEquals(Did.OFF_AGAIN, phone.memory.did)
        assertTrue("still their choice", phone.memory.userOff)
        // The helper dies later: no second moment.
        door.ask()
        later(3_600_000)
        assertEquals(2, phone.writes.size)
        assertEquals("SWITCHED_OFF", said.last())
    }

    @Test fun `not even for a moment if the helper would die with it`() {
        switchedOffByUser(usb = false)
        restart()
        wifi(2)
        door.ask()
        later(3_600_000)
        assertTrue(phone.writes.isEmpty())
        assertEquals("SWITCHED_OFF", said.last())
    }

    @Test fun `a moment ends when the start fails, and there are few of them`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        repeat(6) {
            door.ask()
            later(8_000)
            door.onFailed(notPaired = false)
            assertEquals(false, phone.wireless)
        }
        assertEquals(List(WirelessDoor.MAX_TRIES) { listOf(true, false) }.flatten(), phone.writes)
        assertEquals("SWITCHED_OFF", said.last())
    }

    @Test fun `a moment ends by itself`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(5_000 + WirelessDoor.DEADLINE_MS)
        assertEquals(listOf(true, false), phone.writes)
    }

    @Test fun `a moment ends when the helper is turned off`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        door.stop()
        assertEquals(listOf(true, false), phone.writes)
        assertNull(phone.due)
    }

    @Test fun `a revoked pairing costs one moment, not three`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        repeat(3) {
            door.ask()
            later(8_000)
            door.onFailed(notPaired = true)
        }
        assertEquals(listOf(true, false), phone.writes)
    }

    @Test fun `a revoked pairing where it was on leaves it on`() {
        usedBefore()
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        door.onFailed(notPaired = true)
        door.ask()
        assertEquals(listOf(true), phone.writes)
        assertEquals("go", said.last())
    }

    @Test fun `switched off while we did not run counts as somebody's choice`() {
        usedBefore()
        phone.wireless = false
        process() // the same start of the phone
        wifi(5)
        door.ask()
        later(60_000)
        assertEquals("SWITCHED_OFF", said.last())
        assertTrue(phone.writes.isEmpty())
    }

    @Test fun `Android's own switching off when Wi-Fi goes is not a choice, whichever we hear of first`() {
        for (wifiFirst in listOf(true, false)) {
            usedBefore()
            phone.writes.clear()
            if (wifiFirst) wifi(null)
            setting(false)
            later(4_000)
            wifi(null)
            later(60_000)
            assertFalse(phone.memory.userOff)
            door.ask()
            assertEquals("NO_WIFI", said.last())
            wifi(phone.time)
            later(8_000)
            assertEquals(listOf(true), phone.writes)
            assertEquals("go", said.last())
            door.onConnected()
        }
    }

    @Test fun `off and on again at once is on`() {
        usedBefore()
        setting(false)
        later(2_000)
        setting(true)
        later(60_000)
        assertFalse(phone.memory.userOff)
    }

    @Test fun `somebody switches it on during a moment, so it stays on`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        setting(false)
        setting(true)
        door.onConnected()
        later(WirelessDoor.DEADLINE_MS * 2)
        assertEquals(listOf(true), phone.writes)
        assertEquals(true, phone.wireless)
        assertFalse(phone.memory.userOff)
    }

    // --- Other networks

    @Test fun `it is not turned on in a network where it never was`() {
        usedBefore()
        restart()
        wifi(2, "cafe")
        door.ask()
        later(3_600_000)
        assertEquals("OTHER_WIFI", said.last())
        assertTrue(phone.writes.isEmpty())
        wifi(null)
        assertEquals("NO_WIFI", said.last())
        wifi(3)
        later(8_000)
        assertEquals("go", said.last())
    }

    @Test fun `on by hand there, it goes on, and that network is known from then on`() {
        usedBefore()
        restart()
        wifi(2, "cafe")
        door.ask()
        later(60_000)
        setting(true)
        assertEquals("go", said.last())
        door.onConnected()
        later(60_000)
        assertEquals(listOf("home", "cafe"), phone.memory.networks)
    }

    @Test fun `the print of a network may come late`() {
        usedBefore()
        restart()
        door.ask()
        wifi(2, "")
        later(1_000)
        wifi(2, "home")
        later(7_000)
        assertEquals("go", said.last())
    }

    @Test fun `Android must ask first in this network, so there are two tries and no more`() {
        usedBefore()
        phone.refuses = true
        restart()
        wifi(2)
        door.ask()
        later(5_000)
        door.onSetting()
        assertEquals("NOT_HERE", said.last())
        later(3_600_000)
        assertEquals(listOf(true, true), phone.writes)
        assertEquals("NOT_HERE", said.last())
        assertFalse(phone.memory.userOff)
        assertEquals(Did.NOTHING, phone.memory.did)
        // Its question answered: Android switches it on itself.
        setting(true)
        assertEquals("go", said.last())
        assertEquals(2, phone.writes.size)
    }

    @Test fun `a refusal that nobody told us of is seen by the look back`() {
        usedBefore()
        phone.refuses = true
        restart()
        wifi(2)
        door.ask()
        later(8_000)
        assertEquals("NOT_HERE", said.last())
    }

    @Test fun `a tap on try again asks Android once more`() {
        usedBefore()
        phone.refuses = true
        restart()
        wifi(2)
        door.ask()
        later(3_600_000)
        phone.refuses = false
        door.retry()
        door.ask()
        later(3_000)
        assertEquals("go", said.last())
        assertEquals(3, phone.writes.size)
    }

    // --- The process ends in the middle

    @Test fun `a moment that the process did not see the end of is ended by the next one`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(6_000) // written
        assertTrue(phone.memory.temporary)
        said.clear()
        process()
        wifi(3)
        door.ask()
        later(5_000)
        assertEquals(listOf("go"), said)
        door.onConnected()
        assertEquals(listOf(true, false), phone.writes)
        assertEquals(Did.OFF_AGAIN, phone.memory.did)
    }

    @Test fun `and also if the helper is never asked for again`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(6_000)
        process()
        later(WirelessDoor.DEADLINE_MS)
        assertEquals(listOf(true, false), phone.writes)
    }

    @Test fun `a restart in the middle of a moment leaves nothing on`() {
        switchedOffByUser(usb = true)
        restart()
        wifi(2)
        door.ask()
        later(6_000)
        restart(wireless = true) // some Android versions may keep it
        later(WirelessDoor.DEADLINE_MS)
        assertEquals(listOf(false), phone.writes)
        restart()
        assertFalse(phone.memory.temporary)
        assertTrue(phone.memory.userOff)
    }

    @Test fun `the process ends while the helper is being started where it was on`() {
        usedBefore()
        restart()
        wifi(2)
        door.ask()
        later(6_000)
        process()
        wifi(3)
        door.ask()
        later(5_000)
        assertEquals("go", said.last())
        assertEquals("it is on already", listOf(true), phone.writes)
        assertFalse(phone.memory.userOff)
    }

    @Test fun `a start that Android never told us of counts as one too`() {
        switchedOffByUser(usb = true)
        phone.boot++
        phone.due = null
        process() // the user opened the app; no broadcast
        wifi(2)
        door.ask()
        later(8_000)
        assertEquals("go", said.last())
        assertEquals(listOf(true), phone.writes)
    }

    @Test fun `a setting that Android hides is no reason to wait`() {
        phone.wireless = null
        process()
        wifi(1)
        door.ask()
        later(5_000)
        assertEquals(listOf("go"), said)
        assertTrue(phone.writes.isEmpty())
    }

    @Test fun `nothing is heard or done while the helper is off`() {
        usedBefore()
        door.stop()
        phone.wireless = false
        door.onSetting()
        wifi(7)
        door.onTimer()
        door.ask()
        later(60_000)
        assertTrue(said.isEmpty())
        assertTrue(phone.writes.isEmpty())
    }

    @Test fun reachableOnlyWhereNothingHasToBeSwitchedOn() {
        process()
        assertFalse("no Wi-Fi", door.reachable)
        wifi(1)
        assertFalse("just joined", door.reachable)
        later(WirelessDoor.SETTLE_MS)
        assertTrue(door.reachable)
        setting(false)
        assertFalse(door.reachable)
        assertTrue("and nothing is written for it", phone.writes.isEmpty())
        setting(true)
        assertTrue(door.reachable)
        wifi(null)
        assertFalse(door.reachable)
        wifi(1)
        later(WirelessDoor.SETTLE_MS)
        door.stop()
        assertFalse(door.reachable)
    }
}
