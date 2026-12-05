package dev.simbridge.server

import dev.simbridge.server.Supervisor.Launched
import dev.simbridge.server.Supervisor.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class SupervisorTest {
    private val launches = mutableListOf<Boolean>()
    private var stops = 0
    private var timer: Long? = null
    private val fx = object : Supervisor.Effects {
        override fun timer(delayMs: Long?) {
            timer = delayMs
        }
        override fun launch(replace: Boolean) {
            launches += replace
        }
        override fun stopServer() {
            stops++
        }
        override fun changed(state: State, detail: String) = Unit
    }
    private val s = Supervisor(fx, Backoff(Supervisor.FIRST_MS, Supervisor.MAX_MS, Random(1)))

    private fun fire() {
        assertNotNull("no timer armed in ${s.state}", timer)
        timer = null
        s.onTimer()
    }

    @Test fun startsAServerWhenNoneAttaches() {
        assertFalse(s.acceptsAttach)
        s.enable()
        assertEquals(State.WAIT_ATTACH, s.state)
        fire()
        assertEquals(listOf(false), launches)
        s.onLaunched(Launched.STARTED)
        assertEquals(State.AWAIT_ATTACH, s.state)
        s.onConnected()
        assertEquals(State.CONNECTED, s.state)
        assertFalse("one session at a time", s.acceptsAttach)
    }

    @Test fun reconnectsToARunningServerWithoutAdb() {
        s.enable()
        s.onConnected()
        s.onDisconnected()
        assertEquals(State.WAIT_ATTACH, s.state)
        s.onConnected()
        assertTrue(launches.isEmpty())
    }

    /** A call must not wait long (P3-14); a server that keeps dying gets the long wait. */
    @Test fun theWaitAfterALossIsShortOnlyAfterAGoodSession() {
        s.enable()
        assertEquals(Supervisor.GRACE_MS, timer)
        s.onConnected()
        s.onDisconnected()
        assertTrue("$timer", timer!! >= Supervisor.GRACE_MS)
        s.onConnected()
        fire() // stable
        s.onDisconnected()
        assertEquals(Supervisor.RECONNECT_MS, timer)
    }

    @Test fun restartsADeadServer() {
        s.enable()
        s.onConnected()
        s.onDisconnected()
        fire()
        assertEquals(State.STARTING, s.state)
        assertEquals(1, launches.size)
    }

    @Test fun backsOffMoreAndMore() {
        s.enable()
        val delays = List(12) {
            fire()
            s.onLaunchFailed("x", needsUser = false)
            assertEquals(State.BACKOFF, s.state)
            timer!!
        }
        assertEquals(12, launches.size)
        for (i in 0 until 6) assertTrue("$delays", delays[i + 1] > delays[i])
        assertTrue(delays.all { it <= Supervisor.MAX_MS * 1.2 })
        assertTrue(s.acceptsAttach)
        s.onConnected()
        assertEquals(State.CONNECTED, s.state)
    }

    @Test fun aServerThatKeepsDyingAfterConnectingIsStartedLessAndLessOften() {
        s.enable()
        fun dieOnce(): Long {
            fire() // launch
            s.onLaunched(Launched.STARTED)
            s.onConnected()
            s.onDisconnected()
            return timer!!
        }
        val delays = List(10) { dieOnce() }
        assertEquals(Supervisor.GRACE_MS, delays.first())
        assertTrue("$delays", delays[5] > 30_000 && delays.last() > 200_000)
        s.onConnected()
        fire() // stable
        assertEquals(State.CONNECTED, s.state)
        s.onDisconnected()
        assertEquals(Supervisor.RECONNECT_MS, timer)
    }

    @Test fun problemsOnlyTheUserCanFixAreRetriedSlowly() {
        s.enable()
        fire()
        s.onLaunchFailed("Not paired.", needsUser = true)
        assertEquals(Supervisor.MAX_MS, timer)
        val delays = List(10) {
            fire()
            s.onLaunchFailed("Not paired.", needsUser = true)
            timer!!
        }
        assertEquals("ever more slowly", delays.sorted(), delays)
        assertEquals(Supervisor.HELPLESS_MS, delays.last())
    }

    @Test fun waitsWithoutATimerUntilTheWayIsFree() {
        s.enable()
        fire()
        s.onBlocked("no Wi-Fi")
        assertEquals(State.WAITING, s.state)
        assertNull("nothing runs", timer)
        assertTrue("a living server may still come", s.acceptsAttach)
        s.onBlocked("something else")
        assertEquals(State.WAITING, s.state)
        s.onWay()
        assertEquals(State.STARTING, s.state)
        assertEquals(2, launches.size)
        s.onWay()
        assertEquals("once", 2, launches.size)
    }

    @Test fun aBlockedReplacementStaysOne() {
        s.enable()
        fire()
        s.onLaunched(Launched.ALREADY_RUNNING)
        fire() // no attach
        fire()
        s.onBlocked("no Wi-Fi")
        s.onWay()
        assertEquals(listOf(false, true, true), launches)
    }

    @Test fun changesShortenABackoffButDoNotResetIt() {
        s.enable()
        val delays = List(8) {
            fire()
            s.onLaunchFailed("x", needsUser = false)
            timer!!.also {
                s.onWay()
                assertEquals(Supervisor.FIRST_MS, timer)
            }
        }
        assertTrue("$delays", delays.last() > delays.first())
        s.onConnected()
        s.onWay()
        s.onBlocked("late")
        assertEquals(State.CONNECTED, s.state)
    }

    @Test fun replacesOnlyAServerThatHoldsTheLockButNeverAttaches() {
        s.enable()
        fire()
        s.onLaunched(Launched.STARTED)
        fire() // no attach
        fire()
        s.onLaunched(Launched.ALREADY_RUNNING)
        fire() // no attach
        fire()
        assertEquals(listOf(false, false, true), launches)
        s.onLaunched(Launched.STARTED)
        fire()
        fire()
        assertFalse("not again", launches.last())
    }

    @Test fun stopsAConnectedServer() {
        s.enable()
        s.onConnected()
        s.disable()
        assertEquals(1, stops)
        s.onDisconnected()
        assertEquals(State.STOPPING, s.state)
        s.onStopped()
        assertEquals(State.OFF, s.state)
        assertNull(timer)
        assertTrue(launches.isEmpty())
    }

    @Test fun stopsAServerThatAttachesLaterOrGivesUp() {
        s.enable()
        s.disable()
        assertEquals(State.STOPPING, s.state)
        s.onConnected()
        assertEquals(1, stops)
        fire()
        assertEquals(State.OFF, s.state)
        assertTrue("never started one just to stop it", launches.isEmpty())
    }

    @Test fun lateEventsDoNotRestartAnything() {
        s.enable()
        fire()
        s.disable()
        s.onLaunched(Launched.STARTED)
        assertEquals(State.STOPPING, s.state)
        s.onLaunchFailed("x", needsUser = false)
        assertEquals(State.STOPPING, s.state)
        fire()
        s.onDisconnected()
        s.onConnected()
        s.onTimer()
        assertEquals(State.OFF, s.state)
        assertEquals(1, launches.size)
        s.disable()
        assertEquals(State.OFF, s.state)
    }

    @Test fun enableTwiceDoesNotRestartTheTimer() {
        s.enable()
        timer = 1
        s.enable()
        assertEquals(1L, timer)
    }
}
