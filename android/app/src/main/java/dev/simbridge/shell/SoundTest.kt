package dev.simbridge.shell

import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestResult
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import java.io.Closeable

/**
 * The user's test of a call's sound: the call as it is, then each [Way] for some seconds, and the call as it is between them. Plays nothing: both people speak. What is wrong with a way ends
 * its step at once. Use from the thread of [Silencer], except [voice]. Numbers only. No Android classes.
 */
internal class SoundTest(
    private val ways: List<Way>,
    private val pulse: CallPulse,
    private val nowMs: () -> Long,
    openUplink: ((Int) -> Unit) -> Closeable?,
) {
    /** While it looks at what goes into the call. */
    @Volatile
    var voice: VoiceInUplink? = null
        private set
    private var uplink: Closeable? = null

    @Volatile
    var results: Map<TestStep, TestResult> = emptyMap()
        private set

    @Volatile
    var state = TestState.RUNNING
        private set

    /** The step that is going on; null between two. */
    @Volatile
    var step: TestStep? = TestStep.PLAIN
        private set

    /** Null: not known any better than before. */
    var mic: MicNote? = null
        private set
    var trial: Trial? = null
        private set
    var isOver = false
        private set

    private val todo = ArrayDeque(ways.map { TestStep.valueOf(it.name) })
    private var sinceMs = nowMs()
    private var zeros = 0L
    private var fault: Fault? = null
    private var lastStep: TestStep? = null
    private var pausedMs: Long? = null

    init {
        val found = VoiceInUplink()
        uplink = openUplink(found::uplink)
        if (uplink != null) voice = found
        pulse.restart()
    }

    /** About so long it goes on. */
    val leftMs: Long
        get() {
            val past = nowMs() - sinceMs
            val later = todo.sumOf { GAP_MS + length(it) }
            return maxOf(0, step?.let { length(it) + later - past } ?: (later - past))
        }

    private fun length(step: TestStep) = if (step == TestStep.PLAIN) PLAIN_MS else STEP_MS

    /** What should be silenced now. [broken]: the sound ended by itself. */
    fun look(seen: SilenceJudge.Seen, begins: Boolean, broken: Fault?): SilenceMethods {
        if (!seen.sound) return pausing()
        pausedMs = null
        if (begins) pulse.restart().also { trial?.let { t -> if (t.sinceMs != null) t.again() } }
        val now = step
        when {
            now == null -> between()
            now == TestStep.PLAIN -> plain()
            else -> way(now, seen, broken)
        }
        return trial?.methods ?: SilenceMethods.NONE
    }

    /** Its connection may be another one in a moment. */
    private fun pausing(): SilenceMethods {
        val since = pausedMs ?: nowMs().also { pausedMs = it }
        if (nowMs() - since >= PAUSE_MS) isOver = true
        return trial?.methods ?: SilenceMethods.NONE
    }

    private fun plain() {
        if (voice != null && pulse.quietMs >= Trial.DEAD_MS) { // that is our looking
            closeUplink()
            mic = MicNote.HARMFUL
            pulse.restart()
        }
        if (nowMs() - sinceMs < PLAIN_MS) return
        zeros = pulse.zeros
        finish(TestStep.PLAIN, if (pulse.live >= FRAMES && pulse.said >= FRAMES) TestOutcome.WORKS else TestOutcome.UNCLEAR)
        voice?.let { if (!it.found) closeUplink() else if (TestStep.MUTE in todo) todo.addLast(TestStep.MIC) }
    }

    private fun way(now: TestStep, seen: SilenceJudge.Seen, broken: Fault?) {
        val running = trial ?: return finish(now, TestOutcome.UNCLEAR)
        if (running.methods.ear.any { it in seen.held }) {
            if (running.sinceMs == null) {
                running.applied()
                sinceMs = nowMs()
                if (now == TestStep.MIC) voice?.mark()
            }
        }
        fault = broken.takeIf { running.sinceMs != null } ?: running.fault()
        fault?.let { return finish(now, outcome(it)) }
        if (now == TestStep.MIC) voice?.stays?.let { stays ->
            mic = if (stays) MicNote.REACHES else MicNote.STOPS
            return finish(now, if (stays) TestOutcome.WORKS else TestOutcome.NO_VOICE)
        }
        if (nowMs() - sinceMs < STEP_MS) return
        val heard = running.sinceMs != null && pulse.live >= FRAMES && pulse.said >= FRAMES
        finish(now, if (heard && now != TestStep.MIC) TestOutcome.WORKS else TestOutcome.UNCLEAR)
    }

    /** The call as it is, until it is heard again. */
    private fun between() {
        val past = nowMs() - sinceMs
        if (past < GAP_MS || (past < GAP_MOST_MS && pulse.live < BACK_FRAMES)) return
        // It did not come back without the way either: not its fault.
        if (fault == Fault.NO_SOUND && pulse.live < BACK_FRAMES) results = results.mapValues { (s, r) -> if (s == lastStep) r.copy(outcome = TestOutcome.UNCLEAR) else r }
        fault = null
        zeros = maxOf(zeros, pulse.zeros)
        var next = todo.removeFirstOrNull()
        while (next != null && !worthwhile(next)) next = todo.removeFirstOrNull()
        if (next == null) {
            isOver = true
            return
        }
        step = next
        sinceMs = nowMs()
        val way = if (next == TestStep.HEADSET) Way.HEADSET else Way.MUTE
        trial = Trial(way.methods(mic = next == TestStep.MIC), pulse, zeros, nowMs)
    }

    /** The microphone only where the rest of that way works. */
    private fun worthwhile(next: TestStep) = next != TestStep.MIC || results[TestStep.MUTE]?.outcome == TestOutcome.WORKS

    private fun finish(done: TestStep, outcome: TestOutcome) {
        results = results + (done to TestResult(outcome, pulse.loudest, pulse.voice, pulse.zeros.toInt()))
        lastStep = done
        step = null
        trial = null
        sinceMs = nowMs()
        pulse.restart()
        if (todo.isEmpty() && done != TestStep.PLAIN && fault == null) isOver = true
    }

    private fun outcome(fault: Fault) = when (fault) {
        Fault.REFUSED -> TestOutcome.REFUSED
        Fault.NO_VOICE -> TestOutcome.NO_VOICE
        Fault.FOUGHT -> TestOutcome.FOUGHT
        else -> TestOutcome.NO_SOUND
    }

    fun refusedMic() {
        mic = MicNote.STOPS
        if (step == TestStep.MIC) trial?.refused()
    }

    fun end(how: TestState) {
        state = how
        step = null
        trial = null
        closeUplink()
    }

    private fun closeUplink() {
        uplink?.let { runCatching { it.close() } }
        uplink = null
        voice = null
    }

    companion object {
        const val PLAIN_MS = 5_000L
        const val STEP_MS = 6_000L
        const val GAP_MS = 1_500L
        const val PAUSE_MS = 4_000L
        const val GAP_MOST_MS = 3_000L
        const val FRAMES = 50
        const val BACK_FRAMES = 10
    }
}
