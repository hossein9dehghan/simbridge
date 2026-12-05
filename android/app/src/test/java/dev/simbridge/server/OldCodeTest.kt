package dev.simbridge.server

import dev.simbridge.checkup.Versions
import dev.simbridge.server.SoundGone.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class Clock {
    private class Due(val at: Long, val action: () -> Unit)

    private var now = 0L
    private val due = ArrayList<Due>()
    fun later(delayMs: Long, action: () -> Unit) {
        due += Due(now + delayMs, action)
    }

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
            due.remove(next)
            now = next.at
            next.action()
        }
        now = end
    }
}

class OldCodeTest {
    private val clock = Clock()
    private val log = ArrayList<String>()
    private var call = false
    private var adb = false
    private var then: (Boolean) -> Unit = {}
    private val old = OldCode(object : OldCode.World {
        override fun inCall() = call
        override val reachable get() = adb
        override fun endSession() {
            log += "end"
        }
        override fun replace(then: (Boolean) -> Unit) {
            log += "replace"
            this@OldCodeTest.then = then
        }
        override fun later(delayMs: Long, action: () -> Unit) = clock.later(delayMs, action)
    })

    @Test fun oneOfThisVersionIsLeftAlone() {
        for (same in listOf(true, null)) {
            old.onSession(same)
            assertFalse(old.old)
            clock.advance(3_600_000)
            old.onWay()
            clock.advance(3_600_000)
        }
        assertTrue(log.isEmpty())
    }

    @Test fun anOlderOneIsAskedToMakeRoomAndDoes() {
        old.onSession(false)
        assertTrue(old.old)
        clock.advance(OldCode.FIRST_MS)
        assertEquals(listOf("end"), log)
        old.onEnd()
        old.onSession(true)
        assertFalse(old.old)
        clock.advance(3_600_000)
        assertEquals(listOf("end"), log)
    }

    @Test fun neverDuringACall() {
        call = true
        adb = true
        old.onSession(false)
        clock.advance(1_800_000)
        assertTrue(log.isEmpty())
        call = false
        clock.advance(OldCode.CALL_MS)
        assertEquals(listOf("end"), log)
    }

    @Test fun whereThatDoesNotHelpItIsReplacedAsSoonAsThatIsPossible() {
        repeat(3) {
            old.onSession(false)
            clock.advance(OldCode.AGAIN_MS)
            if (old.old.not()) old.onEnd()
        }
        assertEquals(listOf("end", "end"), log)
        assertTrue("it works on meanwhile", old.old)
        old.onWay()
        clock.advance(OldCode.FIRST_MS)
        assertEquals("not reachable", 2, log.size)
        adb = true
        old.onWay()
        clock.advance(OldCode.FIRST_MS)
        assertEquals("replace", log.last())
        old.onWay()
        clock.advance(OldCode.FIRST_MS)
        assertEquals("one at a time", 3, log.size)
        then(false)
        clock.advance(OldCode.FIRST_MS)
        assertEquals("later again", 4, log.size)
        then(false)
        clock.advance(OldCode.FIRST_MS)
        assertEquals("less and less often", 4, log.size)
        clock.advance(OldCode.FIRST_MS * 3)
        assertEquals(5, log.size)
        then(true)
        old.onEnd()
        old.onSession(true)
        clock.advance(3_600_000)
        assertEquals(5, log.size)
    }

    @Test fun theSecondRequestComesAfterItsRest() {
        assertTrue(OldCode.AGAIN_MS > Handover.GAP_MS)
        old.onSession(false)
        clock.advance(OldCode.FIRST_MS)
        old.onEnd()
        old.onSession(false)
        clock.advance(Handover.GAP_MS)
        assertEquals(1, log.size)
    }
}

class SoundGoneTest {
    private val clock = Clock()
    private val log = ArrayList<Why?>()
    private val gone = SoundGone({ log += it }, { log += null }, clock::later)
    private fun on(state: Supervisor.State, block: Block? = null, forgotten: Boolean = false) = gone.on(state, block, forgotten)
    private fun waiting(block: Block) = on(Supervisor.State.WAITING, block)

    @Test fun saidAfterAWhileAndTakenBack() {
        on(Supervisor.State.CONNECTED)
        waiting(Block.NO_WIFI)
        clock.advance(SoundGone.PATIENCE_MS - 1)
        assertTrue(log.isEmpty())
        clock.advance(1)
        assertEquals(listOf<Why?>(Why.NO_WIFI), log)
        waiting(Block.NO_WIFI)
        clock.advance(600_000)
        assertEquals("once", 1, log.size)
        on(Supervisor.State.STARTING)
        on(Supervisor.State.AWAIT_ATTACH)
        assertEquals("being tried is not over", 1, log.size)
        on(Supervisor.State.CONNECTED)
        assertEquals(listOf(Why.NO_WIFI, null), log)
    }

    @Test fun tryingInBetweenDoesNotBeginTheWaitAnew() {
        waiting(Block.NO_WIFI)
        clock.advance(40_000)
        on(Supervisor.State.STARTING)
        waiting(Block.NO_WIFI)
        clock.advance(20_000)
        assertEquals(listOf<Why?>(Why.NO_WIFI), log)
    }

    @Test fun whatIsOverSoonIsNotSaid() {
        waiting(Block.NO_WIFI)
        clock.advance(30_000)
        on(Supervisor.State.CONNECTED)
        clock.advance(600_000)
        assertTrue(log.isEmpty())
        waiting(Block.NO_WIFI)
        clock.advance(30_000)
        on(Supervisor.State.OFF)
        clock.advance(600_000)
        assertTrue("nor what the user switched off", log.isEmpty())
    }

    @Test fun whenACallRingsItIsSaidAtOnceAndAgain() {
        gone.now()
        assertTrue("nothing is wrong", log.isEmpty())
        waiting(Block.NO_WIFI)
        gone.now()
        assertEquals(listOf<Why?>(Why.NO_WIFI), log)
        clock.advance(SoundGone.PATIENCE_MS)
        assertEquals(1, log.size)
        gone.now() // the user had put it away
        assertEquals(2, log.size)
        on(Supervisor.State.CONNECTED)
        gone.now()
        assertEquals(listOf(Why.NO_WIFI, Why.NO_WIFI, null), log)
    }

    @Test fun everyReasonThatTheUserCanChange() {
        val expected = mapOf(
            Block.NO_WIFI to Why.NO_WIFI, Block.DEVELOPER_OFF to Why.DEVELOPER_OFF, Block.OFF to Why.WIRELESS_OFF, Block.SWITCHED_OFF to Why.WIRELESS_OFF,
            Block.OTHER_WIFI to Why.OTHER_WIFI, Block.NOT_HERE to Why.OTHER_WIFI,
        )
        assertEquals(Block.entries.toSet(), expected.keys)
        waiting(Block.NO_WIFI)
        gone.now()
        for ((block, why) in expected) {
            waiting(block)
            assertEquals("a change is said on the same notification", why, log.last())
        }
        on(Supervisor.State.BACKOFF, forgotten = true)
        assertEquals(Why.NOT_PAIRED, log.last())
        val size = log.size
        on(Supervisor.State.BACKOFF)
        assertEquals("it tries again by itself", size, log.size)
    }

    @Test fun theWordsForTheIphone() {
        val words = Supervisor.State.entries.flatMap { s -> (Block.entries + null).flatMap { b -> listOf(true, false).map { f -> CallAudio.unavailableReason(s, b, f) } } }.filterNotNull().toSet()
        assertEquals(setOf("helper_off", "helper_starting", "no_wifi", "developer_options_off", "wireless_debugging_off", "other_wifi", "not_paired", "not_connected"), words)
        val proto = java.io.File("../../protocol/simbridge.proto").readText()
        for (word in words) assertTrue(word, word in proto)
        assertEquals("no_wifi", CallAudio.unavailableReason(Supervisor.State.WAITING, Block.NO_WIFI))
        assertEquals("not_paired", CallAudio.unavailableReason(Supervisor.State.BACKOFF, null, forgotten = true))
        assertEquals("not_connected", CallAudio.unavailableReason(Supervisor.State.BACKOFF))
        assertTrue(CallAudio.NOT_THERE in proto)
        val off = ServerLink.Snapshot(Supervisor.State.OFF, "", "")
        assertEquals(CallAudio.NOT_THERE, CallAudio.unavailableReason(off, Versions(29)))
        assertEquals("helper_off", CallAudio.unavailableReason(off, Versions(30)))
    }
}
