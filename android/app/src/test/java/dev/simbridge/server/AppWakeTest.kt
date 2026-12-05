package dev.simbridge.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppWakeTest {
    @Test fun onceWhenTheAppStaysAway() {
        val wake = AppWake(tookOver = true, startedMs = 1_000)
        assertFalse(wake.look(active = false, stopped = false, nowMs = 1_000 + AppWake.PATIENCE_MS - 1))
        assertTrue(wake.look(active = false, stopped = false, nowMs = 1_000 + AppWake.PATIENCE_MS))
        assertFalse(wake.look(active = false, stopped = false, nowMs = 1_000 + AppWake.PATIENCE_MS + 3_000))
    }

    @Test fun neverAgainstTheUserAndNeverWithoutAnUpdate() {
        val late = 1_000 + AppWake.PATIENCE_MS
        assertFalse(AppWake(tookOver = false, startedMs = 1_000).look(active = false, stopped = false, nowMs = late))
        for (stopped in listOf(true, null)) {
            val wake = AppWake(tookOver = true, startedMs = 1_000)
            assertFalse(wake.look(active = false, stopped = stopped, nowMs = 2_000))
            assertFalse("not later either", wake.look(active = false, stopped = false, nowMs = late))
        }
        val came = AppWake(tookOver = true, startedMs = 1_000)
        assertFalse(came.look(active = true, stopped = false, nowMs = 2_000))
        assertFalse("it was there", came.look(active = false, stopped = false, nowMs = late))
        assertFalse("asleep in between", AppWake(tookOver = true, startedMs = 1_000).look(active = false, stopped = false, nowMs = 1_000 + AppWake.GIVE_UP_MS))
    }
}
