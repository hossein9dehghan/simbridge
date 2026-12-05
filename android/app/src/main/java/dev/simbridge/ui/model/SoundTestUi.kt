package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.protocol.v1.SoundTestState.Unavailable
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.Mic
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep

/** The test of a call's sound in plain words. No Android types but resource numbers. */
internal object SoundTestUi {
    /** The steps after which the user is asked what came from this phone. */
    val ASKED = setOf(TestStep.HEADSET, TestStep.MUTE)
    val ENDED = setOf(TestState.DONE, TestState.STOPPED, TestState.CALL_ENDED)

    /** Null: it can be started. */
    fun why(unavailable: Unavailable): Int? = when (unavailable) {
        Unavailable.UNAVAILABLE_UNSPECIFIED -> null
        Unavailable.NO_CALL -> R.string.sound_test_no_call
        Unavailable.SWITCHED_OFF -> R.string.sound_test_switched_off
        else -> R.string.sound_test_no_helper
    }

    fun step(step: TestStep): Int = when (step) {
        TestStep.PLAIN -> R.string.sound_test_step_plain
        TestStep.HEADSET -> R.string.sound_test_step_headset
        TestStep.MUTE -> R.string.sound_test_step_mute
        TestStep.MIC -> R.string.sound_test_step_mic
    }

    fun outcome(step: TestStep, outcome: TestOutcome): Int = when (outcome) {
        TestOutcome.WORKS -> when (step) {
            TestStep.PLAIN -> R.string.sound_test_plain_works
            TestStep.MIC -> R.string.sound_test_mic_works
            else -> R.string.sound_test_works
        }
        TestOutcome.REFUSED -> R.string.sound_test_refused
        TestOutcome.NO_SOUND -> R.string.sound_test_no_sound
        TestOutcome.NO_VOICE -> R.string.sound_test_no_voice
        TestOutcome.FOUGHT -> R.string.sound_test_fought
        TestOutcome.UNCLEAR -> R.string.sound_test_unclear
    }

    fun ended(state: TestState): Int? = when (state) {
        TestState.STOPPED -> R.string.sound_test_stopped
        TestState.CALL_ENDED -> R.string.sound_test_call_ended
        else -> null
    }

    fun known(known: Known): Int = when (known) {
        Known.NOT_TRIED -> R.string.sound_test_not_tried
        Known.NOT_THERE -> R.string.sound_test_not_there
        Known.WORKS -> R.string.sound_test_works
        Known.HEARD_SILENT -> R.string.sound_test_heard_works
        Known.REFUSED -> R.string.sound_test_refused
        Known.NO_SOUND -> R.string.sound_test_no_sound
        Known.NO_VOICE -> R.string.sound_test_no_voice
        Known.FOUGHT -> R.string.sound_test_fought
        Known.OUTPUT -> R.string.sound_test_output
        Known.DIED -> R.string.sound_test_died
        Known.AUDIBLE -> R.string.sound_test_audible
    }

    fun mic(mic: Mic): Int = when (mic) {
        Mic.REACHES -> R.string.sound_test_mic_works
        Mic.STOPS -> R.string.sound_test_mic_stops
        Mic.UNKNOWN -> R.string.sound_test_not_tried
        Mic.NOT_SEEN, Mic.HARMFUL -> R.string.sound_test_mic_open
    }

    /** Something was found out that could be forgotten. */
    fun canForget(report: SilenceReport) = report.mic != Mic.UNKNOWN || report.ways.values.any { it != Known.NOT_TRIED && it != Known.NOT_THERE }
}
