package dev.simbridge.link.sleep

import dev.simbridge.link.ble.BlePeripheral
import dev.simbridge.link.ble.BleUuids
import dev.simbridge.link.history.LinkEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-11-24: about 4 s after the sound of every call the test phone ended the whole link, because nobody held it. */
class HoldTest {
    private val w = SleepWorld()
    private val cpu = w.cpu
    private val stack = w.stack.apply { holdWorks = true }

    @Test
    fun `the link stays when the sound of a call ends`() {
        val iphone = w.connected()
        val session = iphone.session
        stack.soundEnds(iphone.conn!!)
        cpu.pass(60_000)
        assertSame(session, iphone.session)
        assertEquals(1, stack.holdCalls)
        assertTrue(stack.cancelled.isEmpty())
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(listOf(1L), iphone.sms)
        assertEquals("once for a link", 1, stack.holdCalls)
        w.assertQuiet()
    }

    @Test
    fun `without it the link is lost, as it was seen`() {
        stack.holdWorks = false
        val iphone = w.connected()
        val session = iphone.session
        stack.soundEnds(iphone.conn!!)
        cpu.pass(60_000)
        assertFalse(session!!.open && iphone.session === session)
        assertNotNull("but it comes back", iphone.session)
    }

    @Test
    fun `nobody who has not authenticated is held`() {
        val watch = stack.connect("watch")
        val c = stack.connect("somebody")
        cpu.wakeUp { stack.server!!.onRead(c.address, 1, 0, BleUuids.INFO) }
        cpu.wakeUp { stack.server!!.onDescriptorWrite(c.address, 1, BleUuids.CCCD, false, true, 0, byteArrayOf(1, 0)) }
        cpu.pass(5_000)
        assertTrue(watch.up)
        stack.write(c.address, byteArrayOf(0x40, 1, 2))
        cpu.pass(60_000)
        assertEquals(0, stack.holdCalls)
        val iphone = w.connected()
        assertEquals(listOf(iphone.conn!!.address), stack.holding)
    }

    @Test
    fun `being told of our own hold does not end the session`() {
        stack.holdEchoes = true
        val iphone = w.connected()
        val session = iphone.session
        cpu.pass(10_000)
        assertSame(session, iphone.session)
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(listOf(1L), iphone.sms)
        assertEquals(1, w.server.controlSessions().size)
        w.assertQuiet()
    }

    /** The end of the old link was never told, and it is the same address: this is no echo. */
    @Test
    fun `a new connection later is one`() {
        stack.holdEchoes = true
        val iphone = w.connected().apply { sameAddress = true }
        iphone.lose(heard = true)
        cpu.pass(3_000)
        val first = iphone.session
        assertNotNull(first)
        cpu.pass(BlePeripheral.ECHO_MS)
        iphone.lose(heard = false)
        stack.vanished.clear()
        stack.conns.clear()
        cpu.pass(5_000)
        assertNotNull(iphone.session)
        assertTrue(iphone.session !== first)
        assertEquals(1, w.server.controlSessions().size)
        w.smsArrives(1)
        cpu.pass(1_000)
        assertEquals(1L, iphone.sms.last())
    }

    @Test
    fun `the next link of the same address is held too, also if the end of the last was never told`() {
        val iphone = w.connected().apply { sameAddress = true }
        for (told in listOf(true, false)) {
            stack.silentEnds = !told
            iphone.lose(heard = true)
            cpu.pass(3_000)
            assertNotNull(iphone.session)
            assertEquals("told=$told", listOf(iphone.conn!!.address), stack.holding)
            cpu.pass(60_000)
        }
        assertEquals(3, stack.holdCalls)
    }

    @Test
    fun `when we end a session the link really ends, and at once`() {
        val iphone = w.connected()
        iphone.deaf = true // it would never go by itself
        val address = iphone.conn!!.address
        iphone.session!!.acks = false
        w.smsArrives(1)
        cpu.pass(22_500)
        assertTrue("$address is gone", iphone.conn!!.address != address)
        cpu.pass(3_000)
        assertNotNull(iphone.session)
        assertEquals("nothing had to be opened anew", 0, w.count(LinkEvent.SERVER_REOPENED))
        assertTrue(stack.dropped.isEmpty())
        w.assertQuiet()
    }

    @Test
    fun `a link that is lost leaves no attempt behind, whoever says so`() {
        for (linkNews in listOf(true, false)) attemptEnds(linkNews)
    }

    private fun attemptEnds(linkNews: Boolean) {
        val w = SleepWorld()
        val cpu = w.cpu
        val stack = w.stack.apply { holdWorks = true }
        stack.linkNews = linkNews
        val iphone = w.connected()
        iphone.away = true
        val address = iphone.conn!!.address
        iphone.lose(heard = true)
        cpu.pass(1_000)
        assertEquals("let go", listOf(address), stack.letGo)
        assertTrue(stack.attempts.isEmpty() && stack.holding.isEmpty())
        cpu.pass(60_000)
        assertEquals(1, stack.letGo.size)
        assertTrue(stack.cancelled.isEmpty())
        w.assertQuiet()
    }

    @Test
    fun `it was lost while we took hold of it`() {
        val iphone = w.connected()
        val address = iphone.conn!!.address
        stack.attempts += address // as Android would, if connect came after the loss
        iphone.away = true
        iphone.lose(heard = true)
        cpu.pass(1_000)
        assertTrue(stack.attempts.isEmpty())
    }

    @Test
    fun `an attempt cannot be older than 30 seconds`() {
        val iphone = w.connected()
        iphone.away = true
        cpu.pass(BlePeripheral.ATTEMPT_MS)
        iphone.lose(heard = true)
        cpu.pass(5_000)
        assertTrue(stack.letGo.isEmpty() && stack.cancelled.isEmpty())
    }

    /** The news of a loss can be late: what was made since must not be let go. */
    @Test
    fun `late news of the old link does not touch the new one`() {
        val iphone = w.connected().apply { sameAddress = true }
        iphone.lose(heard = true)
        cpu.pass(3_000)
        val session = iphone.session
        assertNotNull(session)
        val cancelled = stack.cancelled.size
        cpu.wakeUp { w.ble.onLinkDown(iphone.conn!!.address) }
        cpu.pass(5_000)
        assertSame(session, iphone.session)
        assertEquals(cancelled, stack.cancelled.size)
        assertEquals(1, stack.holding.size)
    }

    @Test
    fun `our death ends it, so the iPhone knows at once`() {
        stack.deathDropsHeld = true
        val iphone = w.connected()
        val old = iphone.conn
        cpu.pass(60_000)
        val after = w.restarted()
        cpu.pass(3_000)
        assertFalse(old!!.up)
        assertNotNull(iphone.session)
        assertEquals("nothing stale is left", 0, after.count(LinkEvent.STALE_LINK))
        assertTrue(stack.dropped.isEmpty())
        assertEquals("and is held by the new process", listOf(iphone.conn!!.address), stack.holding)
        after.assertQuiet()
    }

    @Test
    fun `and where it does not, the reset and the drop still work`() {
        for (moved in listOf(false, true)) {
            val w = SleepWorld()
            w.stack.holdWorks = true
            w.stack.handlesMove = moved
            val iphone = w.connected()
            val after = w.restarted()
            w.cpu.pass(6_000)
            assertNotNull("moved=$moved", iphone.session)
            assertEquals(if (moved) 1 else 0, w.stack.dropped.size)
            assertEquals(1, after.server.controlSessions().size)
            assertEquals(listOf(iphone.conn!!.address), w.stack.holding)
            after.assertQuiet()
        }
    }

    @Test
    fun `turning the link off lets go`() {
        val iphone = w.connected()
        iphone.away = true
        cpu.wakeUp { w.ble.close() }
        cpu.pass(2_000)
        assertTrue(stack.holding.isEmpty())
        assertFalse(iphone.conn!!.up)
    }
}
