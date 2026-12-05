package dev.simbridge.server

import dev.simbridge.protocol.v1.SoundTestState
import dev.simbridge.protocol.v1.SoundTestState.Outcome
import dev.simbridge.protocol.v1.SoundTestState.Phase
import dev.simbridge.protocol.v1.SoundTestState.Step
import dev.simbridge.protocol.v1.SoundTestState.Unavailable
import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestResult
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceCenterTest {
    private var now = SilenceReport(ways = mapOf(TestStep.MUTE to Known.WORKS))
    private val wishes = ArrayList<SilenceWish>()
    private var refuses = false
    private val server = object : SilenceRequests {
        override fun silenceState() = now
        override fun silenceWish(wish: SilenceWish, step: TestStep, silent: Boolean): SilenceReport {
            wishes += wish
            if (wish == SilenceWish.START_TEST) now = now.copy(test = TestState.RUNNING, step = TestStep.PLAIN, leftMs = 9_100)
            return now
        }
    }
    private val queue = ArrayList<Pair<Long, () -> Unit>>()
    private var changes = 0
    private var asks = 0
    private val world = object : SilenceCenter.World {
        override var connected = true
        override var wanted = true
        override var stored: String? = null
        override fun ask(request: (SilenceRequests) -> SilenceReport, then: (SilenceReport?) -> Unit) {
            asks++
            then(if (refuses || !connected) null else request(server))
        }

        override fun later(delayMs: Long, action: () -> Unit) {
            queue += delayMs to action
        }

        override fun changed() {
            changes++
        }
    }
    private val center = SilenceCenter(world)

    /** Everything that is due, once. */
    private fun run() = queue.toList().also { queue.clear() }.forEach { it.second() }

    @Test fun rememberedWithoutTheServer() {
        center.look()
        assertEquals(Known.WORKS, center.report?.ways?.get(TestStep.MUTE))
        assertEquals(1, changes)
        center.look()
        assertEquals("no news", 1, changes)
        now = now.copy(inCall = true, test = TestState.DONE, results = mapOf(TestStep.PLAIN to TestResult(TestOutcome.WORKS, -10, -10, 0)))
        center.look()
        val later = SilenceCenter(world)
        assertEquals("what is of a call is not kept", SilenceReport(ways = mapOf(TestStep.MUTE to Known.WORKS)), later.report)
        world.stored = "\u0000nonsense"
        assertNull(SilenceCenter(world).report)
    }

    @Test fun askedWhileTheTestRuns() {
        now = now.copy(inCall = true)
        center.look()
        assertEquals(Unavailable.UNAVAILABLE_UNSPECIFIED, center.unavailable)
        center.start()
        run()
        assertEquals(listOf(SilenceWish.START_TEST), wishes)
        assertEquals(TestState.RUNNING, center.report?.test)
        val before = asks
        repeat(5) { run() }
        assertTrue("$asks", asks - before in 5..6)
        assertTrue("one at a time", queue.size == 1)
        now = now.copy(test = TestState.DONE, step = null)
        repeat(3) { run() }
        assertTrue("and no longer", queue.isEmpty())
    }

    @Test fun serverThatGoesAwayEndsTheTest() {
        now = now.copy(inCall = true, test = TestState.RUNNING)
        center.look()
        world.connected = false
        run()
        center.look()
        // It is not asked, so nothing comes of it until the session is back; the page says that the helper is missing.
        assertEquals(Unavailable.NEEDS_HELPER, center.unavailable)
    }

    @Test fun whyNot() {
        assertEquals(Unavailable.NO_CALL, center.unavailable)
        world.wanted = false
        assertEquals(Unavailable.SWITCHED_OFF, center.unavailable)
        world.connected = false
        assertEquals(Unavailable.NEEDS_HELPER, center.unavailable)
        center.start()
        center.stop()
        center.forget()
        run()
        assertTrue(wishes.isEmpty())
    }

    @Test fun watchedByAPage() {
        center.watch(true)
        repeat(3) { run() }
        assertEquals(4, asks)
        center.watch(false)
        repeat(3) { run() }
        assertEquals(5, asks)
    }

    @Test fun refusalChangesNothing() {
        center.look()
        refuses = true
        center.start()
        run()
        assertEquals(TestState.NONE, center.report?.test)
    }

    @Test fun forAnIphone() {
        now = SilenceReport(
            ways = mapOf(TestStep.HEADSET to Known.REFUSED, TestStep.MUTE to Known.NO_SOUND), inCall = true, test = TestState.RUNNING, step = TestStep.MUTE, leftMs = 3_200,
            results = mapOf(TestStep.PLAIN to TestResult(TestOutcome.WORKS, -10, -10, 0), TestStep.HEADSET to TestResult(TestOutcome.REFUSED, -10, -10, 0)),
        )
        center.look()
        val state = center.state()
        assertEquals(Phase.RUNNING, state.phase)
        assertEquals(Step.MUTE, state.step)
        assertEquals(4, state.leftS)
        assertEquals(listOf(Step.PLAIN to Outcome.WORKS, Step.HEADSET to Outcome.REFUSED), state.resultsList.map { it.step to it.outcome })
        assertTrue(state.playsToo)
        assertTrue("asking is a reason to look", queue.isNotEmpty())
        center.listened(Step.HEADSET, silent = true)
        run()
        assertEquals(SilenceWish.LISTENED, wishes.last())
        center.listened(Step.UNRECOGNIZED, silent = true)
        run()
        assertEquals(1, wishes.size)
        for (test in TestState.entries) for (why in Unavailable.entries.filter { it != Unavailable.UNRECOGNIZED }) SilenceCenter.state(SilenceReport(test = test), why)
        assertEquals(Phase.NOT_STARTED, SilenceCenter.state(SilenceReport(), Unavailable.NO_CALL).phase)
        assertEquals(SoundTestState.getDefaultInstance().resultsCount, 0)
    }
}
