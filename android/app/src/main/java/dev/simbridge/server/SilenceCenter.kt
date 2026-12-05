package dev.simbridge.server

import dev.simbridge.link.checkup.SoundTestPort
import dev.simbridge.protocol.v1.SoundTestState
import dev.simbridge.protocol.v1.SoundTestState.Outcome
import dev.simbridge.protocol.v1.SoundTestState.Phase
import dev.simbridge.protocol.v1.SoundTestState.Step
import dev.simbridge.protocol.v1.SoundTestState.Unavailable
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep

/** The app's side of the messages. */
internal interface SilenceRequests {
    fun silenceState(): SilenceReport
    fun silenceWish(wish: SilenceWish, step: TestStep = TestStep.PLAIN, silent: Boolean = false): SilenceReport
}

/**
 * What is known about keeping this phone silent in calls, as the shell server said it last, and the user's test of it, here and from an iPhone. Asks while the test runs or a page about it
 * is open, and after calls. Main thread, but for [report] and [SoundTestPort]. No Android classes.
 */
internal class SilenceCenter(private val world: World) : SoundTestPort {
    interface World {
        /** A server that knows it is connected. */
        val connected: Boolean

        /** The user of this phone wants it silent in calls. */
        val wanted: Boolean

        /** Of this version of Android: what is known also without the server. */
        var stored: String?

        /** [then] on the main thread; null: no answer, or it was not possible. */
        fun ask(request: (SilenceRequests) -> SilenceReport, then: (SilenceReport?) -> Unit)

        /** On the main thread, from any. */
        fun later(delayMs: Long, action: () -> Unit)
        fun changed()
    }

    /** Null: nothing was heard of it on this version of Android. */
    @Volatile
    var report: SilenceReport? = world.stored?.let { text -> runCatching { SilenceReport.decode(text.toByteArray()) }.getOrNull() }
        private set

    private var watched = false
    private var asking = false
    private var waiting = false

    /** The page about it is open. */
    fun watch(on: Boolean) {
        watched = on
        if (on) look()
    }

    /** The server is there, or a call with sound is over. */
    fun look(delayMs: Long = 0) {
        if (delayMs > 0) return world.later(delayMs) { look() }
        if (asking || !world.connected) return
        ask { it.silenceState() }
    }

    private fun ask(request: (SilenceRequests) -> SilenceReport) {
        asking = true
        world.ask(request) { answer ->
            asking = false
            if (answer != null) take(answer) else if (report?.test == TestState.RUNNING && !world.connected) take(checkNotNull(report).copy(test = TestState.CALL_ENDED, step = null, inCall = false))
            if (watched || report?.test == TestState.RUNNING) again()
        }
    }

    private fun again() {
        if (waiting) return
        waiting = true
        world.later(POLL_MS) {
            waiting = false
            look()
        }
    }

    private fun take(now: SilenceReport) {
        if (now == report) return
        report = now
        val kept = String(now.copy(inCall = false, test = TestState.NONE, step = null, leftMs = 0, results = emptyMap()).encode())
        if (kept != world.stored) world.stored = kept
        world.changed()
    }

    private fun wish(wish: SilenceWish, step: TestStep = TestStep.PLAIN, silent: Boolean = false) = world.later(0) {
        if (world.connected) world.ask({ it.silenceWish(wish, step, silent) }) { answer ->
            if (answer != null) take(answer)
            look()
            if (answer?.test == TestState.RUNNING) again()
        }
    }

    fun forget() = wish(SilenceWish.FORGET)

    override fun start() = wish(SilenceWish.START_TEST)
    override fun stop() = wish(SilenceWish.STOP_TEST)
    fun listened(step: TestStep, silent: Boolean) = wish(SilenceWish.LISTENED, step, silent)

    override fun listened(step: Step, silent: Boolean) {
        STEPS.entries.firstOrNull { it.value == step }?.let { listened(it.key, silent) }
    }

    /** Why no test can be started now. */
    val unavailable: Unavailable
        get() = when {
            !world.connected -> Unavailable.NEEDS_HELPER
            !world.wanted -> Unavailable.SWITCHED_OFF
            report?.inCall != true -> Unavailable.NO_CALL
            else -> Unavailable.UNAVAILABLE_UNSPECIFIED
        }

    override fun state(): SoundTestState {
        world.later(0) { look() }
        return state(report ?: SilenceReport(), unavailable)
    }

    companion object {
        const val POLL_MS = 1_000L
        private val STEPS = mapOf(TestStep.PLAIN to Step.PLAIN, TestStep.HEADSET to Step.HEADSET, TestStep.MUTE to Step.MUTE, TestStep.MIC to Step.MICROPHONE)
        private val OUTCOMES = mapOf(
            TestOutcome.WORKS to Outcome.WORKS, TestOutcome.REFUSED to Outcome.REFUSED, TestOutcome.NO_SOUND to Outcome.NO_SOUND, TestOutcome.NO_VOICE to Outcome.NO_VOICE,
            TestOutcome.FOUGHT to Outcome.FOUGHT, TestOutcome.UNCLEAR to Outcome.UNCLEAR,
        )
        private val PHASES = mapOf(
            TestState.NONE to Phase.NOT_STARTED, TestState.RUNNING to Phase.RUNNING, TestState.DONE to Phase.DONE, TestState.STOPPED to Phase.STOPPED, TestState.CALL_ENDED to Phase.CALL_ENDED,
        )

        fun state(r: SilenceReport, unavailable: Unavailable): SoundTestState = SoundTestState.newBuilder()
            .setPhase(PHASES.getValue(r.test)).setUnavailable(unavailable).setPlaysToo(r.isHopeless).setConfirmed(r.confirmed)
            .apply {
                if (r.test == TestState.RUNNING) {
                    r.step?.let { step = STEPS.getValue(it) }
                    leftS = ((r.leftMs + 999) / 1_000).toInt()
                }
            }
            .addAllResults(TestStep.entries.mapNotNull { s -> r.results[s]?.let { SoundTestState.Result.newBuilder().setStep(STEPS.getValue(s)).setOutcome(OUTCOMES.getValue(it.outcome)).build() } })
            .build()
    }
}
