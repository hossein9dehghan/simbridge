package dev.simbridge.link.sleep

import dev.simbridge.link.ble.BleUuids
import dev.simbridge.link.ble.RecentCentrals
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.tempDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The field bug of 2026-11-23, 22:40: our process was replaced, the radio link outlived it, and the suspended iPhone kept
 * believing in its session until somebody opened its app.
 */
class RestartTest {
    private val before = SleepWorld()
    private val cpu = before.cpu
    private val stack = before.stack

    private fun resetsTo(address: String) = stack.notifiedTo.count { it.first == address && it.second.contentEquals(byteArrayOf(0)) }

    @Test
    fun `a suspended iPhone has a session again within seconds of our restart`() {
        val iphone = before.connected()
        val old = iphone.session
        cpu.pass(3_600_000)
        val w = before.restarted()
        assertTrue("it still believes", old!!.open)
        cpu.pass(3_000)
        assertFalse(old.open)
        assertNotNull("again", iphone.session)
        assertEquals(1, w.server.controlSessions().size)
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(listOf(1L), iphone.sms)
        assertEquals(1, w.count(LinkEvent.STALE_LINK))
        assertTrue("it went by itself", stack.dropped.isEmpty())
        w.assertQuiet()
    }

    @Test
    fun `what came before the restart and was not confirmed is sent again`() {
        val iphone = before.connected()
        iphone.session!!.acks = false
        before.smsArrives(1)
        cpu.pass(1_000)
        val w = before.restarted()
        cpu.pass(3_000)
        assertEquals(listOf(1L, 1L), iphone.sms)
        w.assertQuiet()
    }

    /** If other attributes are in the way, what we notify reaches nothing that the iPhone knows. */
    @Test
    fun `an iPhone that cannot hear the reset loses the link after 2 seconds`() {
        stack.handlesMove = true
        val iphone = before.connected()
        val address = iphone.conn!!.address
        val w = before.restarted()
        cpu.pass(1_500)
        assertTrue(iphone.conn!!.address == address)
        cpu.pass(3_500)
        assertEquals(listOf(address), stack.dropped)
        assertNotNull(iphone.session)
        assertTrue(iphone.conn!!.address != address)
        w.assertQuiet()
    }

    /** 2026-11-23, 23:55:50 on the test phone: it took 43 s, of which 30 were the iPhone's own patience with a link that was silent. */
    @Test
    fun `a new link that stays silent is let go too, and the iPhone is back`() {
        for ((untold, linkNews) in listOf(false to true, true to true, false to false)) {
            val w0 = SleepWorld()
            val iphone = w0.connected().apply { sameAddress = true }
            iphone.lose(heard = true)
            w0.cpu.pass(3_000)
            w0.stack.handlesMove = true
            w0.stack.dropTakes = 4_000
            w0.stack.dropRaces = 1
            w0.stack.raceUntold = untold
            w0.stack.linkNews = linkNews
            val w = w0.restarted(0)
            val began = w.cpu.elapsed
            while (w.cpu.elapsed - began < 60_000 && w.server.controlSessions().isEmpty()) w.cpu.pass(100)
            assertTrue("untold=$untold after ${w.cpu.elapsed - began}", w.cpu.elapsed - began in 12_000..20_000)
            assertEquals(2, w.stack.dropped.size)
            w.assertQuiet()
        }
    }

    @Test
    fun `the echo of our own drop is not a silent link`() {
        stack.handlesMove = true
        stack.dropEchoes = true
        stack.dropTakes = 4_000
        val iphone = before.connected()
        val address = iphone.conn!!.address
        before.restarted()
        cpu.pass(6_000)
        iphone.away = true
        cpu.pass(30_000)
        assertEquals(listOf(address), stack.dropped)
    }

    @Test
    fun `known iPhones that connect for something else lose the link three times at most, strangers never`() {
        val iphone = before.connected().apply { sameAddress = true }
        iphone.lose(heard = true)
        cpu.pass(3_000)
        iphone.away = true
        iphone.lose(heard = true)
        cpu.pass(1_000)
        val address = iphone.conn!!.address
        val watch = stack.connect("watch")
        repeat(6) {
            val c = stack.connect(address)
            cpu.pass(20_000)
            stack.down(c)
            cpu.pass(1_000)
        }
        assertEquals(List(3) { address }, stack.dropped)
        assertTrue(watch.up)
        cpu.pass(600_000)
        stack.connect(address)
        cpu.pass(20_000)
        assertEquals("after ten minutes again", 4, stack.dropped.size)
        before.assertQuiet()
    }

    @Test
    fun `who uses the service in time, or is gone, is not dropped`() {
        val iphone = before.connected().apply { sameAddress = true }
        iphone.lose(heard = true)
        cpu.pass(3_000)
        iphone.away = true
        iphone.lose(heard = true)
        cpu.pass(1_000)
        val address = iphone.conn!!.address
        stack.connect(address)
        cpu.pass(5_500)
        cpu.wakeUp { stack.server!!.onRead(address, 1, 0, BleUuids.INFO) }
        cpu.pass(2_000)
        assertTrue(stack.dropped.isEmpty())
        stack.down(stack.conns.getValue(address))
        cpu.pass(1_000)
        stack.down(stack.connect(address).also { cpu.pass(3_000) })
        cpu.pass(20_000)
        assertTrue(stack.dropped.isEmpty())
    }

    @Test
    fun `strangers get one notification for every start, and nothing else`() {
        cpu.pass(1_000)
        val watch = stack.connect("watch")
        val iphone = before.connected()
        var w = before
        repeat(3) { i ->
            w = w.restarted()
            cpu.pass(60_000)
            assertEquals(i + 1, resetsTo("watch"))
            assertNotNull(iphone.session)
        }
        w.wakeUps(2)
        assertEquals(3, resetsTo("watch"))
        assertTrue(watch.up)
        assertTrue("watch" !in stack.dropped && "watch" !in stack.cancelled)
        w.assertQuiet()
    }

    @Test
    fun `nobody is told when nobody was connected, nor who comes later`() {
        before.connected().apply {
            away = true
            lose(heard = true)
        }
        cpu.pass(1_000)
        val w = before.restarted()
        cpu.pass(10_000)
        w.connected("b")
        cpu.pass(10_000)
        assertTrue(stack.notifiedTo.none { it.second.contentEquals(byteArrayOf(0)) })
        assertEquals(0, w.count(LinkEvent.STALE_LINK))
        assertTrue(stack.dropped.isEmpty())
        w.assertQuiet()
    }

    /** It wrote first, got an error for it and is on its way back: the notification would hit the new session. */
    @Test
    fun `a central that has used the new server is not told`() {
        val iphone = before.connected()
        val c = iphone.conn!!
        c.iphone = null
        val w = before.restarted(0)
        cpu.pass(5)
        cpu.wakeUp { stack.server!!.onRead(c.address, 1, 0, BleUuids.INFO) } // before the service is reported
        cpu.pass(9_000)
        assertEquals(0, resetsTo(c.address))
        assertTrue(c.address !in stack.dropped)
        assertEquals(0, w.count(LinkEvent.STALE_LINK))
    }

    @Test
    fun `one that comes back on the same link is left alone`() {
        val iphone = before.connected()
        val c = iphone.conn!!
        val w = before.restarted()
        c.iphone!!.onGiveUp = {} // its app lets go, but the link is kept for another app
        cpu.pass(2_000)
        assertEquals(1, resetsTo(c.address))
        cpu.wakeUp { stack.server!!.onRead(c.address, 1, 0, BleUuids.INFO) }
        cpu.pass(9_000)
        assertTrue(c.address !in stack.dropped)
        cpu.wakeUp { w.ble.check() }
        cpu.pass(100)
        assertEquals(1, resetsTo(c.address))
    }

    @Test
    fun `one that went meanwhile is not dropped on its next connection`() {
        for (news in listOf(true, false)) {
            val w0 = SleepWorld()
            val iphone = w0.connected()
            iphone.sameAddress = true
            iphone.lose(heard = true)
            w0.cpu.pass(3_000)
            val w = w0.restarted()
            w.stack.silentEnds = !news
            w.cpu.pass(30_000)
            assertNotNull(iphone.session)
            assertTrue(w.stack.dropped.isEmpty())
        }
    }

    @Test
    fun `a server that did not open tells nobody, the one after it does`() {
        val iphone = before.connected()
        stack.closeKeepsLinks = true
        stack.serverFailsLate = 1
        val w = before.restarted()
        cpu.pass(5_000)
        assertNotNull(iphone.session)
        assertEquals(1, stack.notifiedTo.count { it.second.contentEquals(byteArrayOf(0)) })
        w.assertQuiet()
    }

    /** The 5 seconds of `transport.md`, on a phone where closing the GATT server ends nothing. */
    @Test
    fun `an iPhone that ignores the reset loses the link also when closing our server does not end it`() {
        stack.closeKeepsLinks = true
        val iphone = before.connected()
        val address = iphone.conn!!.address
        iphone.deaf = true
        iphone.session!!.acks = false
        before.smsArrives(1)
        cpu.pass(26_000)
        assertEquals(1, before.count(LinkEvent.SERVER_REOPENED))
        assertEquals(address, iphone.conn!!.address)
        cpu.pass(8_000)
        assertEquals(listOf(address), stack.dropped)
        assertNotNull(iphone.session)
        assertEquals(1L, iphone.sms.last())
        before.assertQuiet()
    }

    @Test
    fun `an unknown iPhone is told too, but not dropped`() {
        stack.handlesMove = true
        val iphone = before.connected()
        val address = iphone.conn!!.address
        before.forgetCentrals()
        val w = before.restarted()
        cpu.pass(30_000)
        assertEquals(1, resetsTo(address))
        assertTrue(stack.dropped.isEmpty())
        assertEquals(0, w.count(LinkEvent.STALE_LINK))
    }

    @Test
    fun `the last addresses are remembered as hashes`() {
        val file = File(tempDir(), "recent")
        val recent = RecentCentrals(file)
        for (i in 1..10) recent.remember("AA:BB:$i")
        recent.remember("AA:BB:4")
        val again = RecentCentrals(file)
        assertEquals(listOf(3, 4, 5, 6, 7, 8, 9, 10), (1..10).filter { "AA:BB:$it" in again })
        assertFalse(file.readText().contains("AA:BB"))
        again.remember("AA:BB:11")
        assertFalse("AA:BB:3" in again)
        file.writeText("garbage")
        assertNull(RecentCentrals(file).let { if ("AA:BB:4" in it) it else null })
    }
}
