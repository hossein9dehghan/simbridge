package dev.simbridge.ui.remote

import dev.simbridge.R
import dev.simbridge.checkup.Versions
import dev.simbridge.ui.OldAndroidTexts
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.audio.WayLevel
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.sync.SoundProblem

/** The words for a call, without Compose, so that every case has a test. */
internal object CallTexts {
    /** Null: the time it has been going on. */
    fun status(line: CallLine): Int? {
        val call = line.call
        return when {
            call.isHere && call.state == LiveCall.State.RINGING -> if (call.isAnswering) R.string.call_connecting else R.string.call_incoming
            call.state == LiveCall.State.HOLDING || call.isHeldHere -> R.string.call_on_hold
            call.connectedAtMs == null -> R.string.call_calling
            else -> null
        }
    }

    /** Where the sound is, and what to do without it, in this order. */
    fun sound(state: CallsState, line: CallLine, helper: SoundProblem?, versions: Versions = Versions()): List<Int> {
        val audio = state.audio
        return when {
            state.isLinkLost -> listOf(R.string.call_link_lost)
            !line.call.isHere && line.call.isElsewhere -> listOf(R.string.call_on_other_device)
            !line.call.isHere -> listOf(R.string.call_on_sim_phone, R.string.call_speak_there)
            line.call.state == LiveCall.State.RINGING -> emptyList()
            line.call.isHeldHere -> listOf(R.string.call_other_app)
            line.call.state == LiveCall.State.HOLDING -> emptyList()
            audio is CallAudioState.Active -> if (audio.isHeard) emptyList() else listOf(if (state.mayRecord) R.string.call_not_heard_yet else R.string.call_not_heard)
            // The phone said why, before anything was tried here. What fails on this phone has its own words.
            helper != null && (audio == CallAudioState.Connecting || (audio is CallAudioState.Unavailable && audio.problem in SIM_PHONE)) -> listOf(R.string.call_speak_there, helper(helper))
            audio is CallAudioState.Unavailable -> listOf(
                when (audio.problem) {
                    CallAudioState.Problem.BLUETOOTH -> OldAndroidTexts.noSoundBluetooth(versions)
                    CallAudioState.Problem.NO_CONNECTION -> R.string.call_no_sound_connection
                    CallAudioState.Problem.REFUSED -> R.string.call_no_sound_refused
                    CallAudioState.Problem.DEVICE -> R.string.call_no_sound_device
                },
            )
            else -> listOf(R.string.call_sound_connecting)
        }
    }

    private val SIM_PHONE = setOf(CallAudioState.Problem.BLUETOOTH, CallAudioState.Problem.REFUSED)

    fun helper(problem: SoundProblem): Int = when (problem) {
        SoundProblem.HELPER_OFF -> R.string.call_helper_off
        SoundProblem.HELPER_STARTING -> R.string.call_helper_starting
        SoundProblem.NO_WIFI -> R.string.call_helper_wifi
        SoundProblem.OTHER_WIFI -> R.string.call_helper_other_wifi
        SoundProblem.DEVELOPER_OPTIONS_OFF, SoundProblem.WIRELESS_DEBUGGING_OFF -> R.string.call_helper_debugging
        SoundProblem.NOT_PAIRED -> R.string.call_helper_pair
        SoundProblem.NOT_CONNECTED -> R.string.call_helper_lost
        SoundProblem.OLD_ANDROID -> R.string.call_helper_android
    }

    /** The way of the sound that runs: its name, and whether it is weak. Null: nothing to say. */
    fun way(state: CallsState): Pair<Int, Boolean>? {
        if (state.audio !is CallAudioState.Active) return null
        val way = state.way ?: return state.over?.let { name(it) to false }
        return when {
            way.isWeak -> R.string.call_way_all_weak to false
            way.isDoubled -> R.string.call_way_both to false
            else -> name(way.kind) to (way.level <= WayLevel.WEAK)
        }
    }

    private fun name(kind: TransportKind) = if (kind == TransportKind.TCP) R.string.call_over_wifi else R.string.call_over_bluetooth

    /** Null: it has a name of its own. */
    fun output(output: SoundOutput): Int? = when {
        output.kind == SoundOutput.Kind.EARPIECE -> R.string.call_earpiece
        output.kind == SoundOutput.Kind.SPEAKER -> R.string.call_speaker
        output.kind == SoundOutput.Kind.WIRED -> R.string.call_wired
        output.name.isNotEmpty() -> null
        output.kind == SoundOutput.Kind.BLUETOOTH -> R.string.call_headset
        else -> R.string.call_other_output
    }

    fun problem(problem: CallProblem): Int = when (problem) {
        CallProblem.EMERGENCY -> R.string.call_problem_emergency
        CallProblem.SERVICE_CODE -> R.string.call_problem_service
        CallProblem.INVALID_NUMBER -> R.string.call_problem_number
        CallProblem.NOT_CONNECTED -> R.string.call_problem_connection
        CallProblem.NOT_ALLOWED -> R.string.call_problem_allowed
        CallProblem.BUSY -> R.string.call_problem_busy
        CallProblem.REFUSED -> R.string.call_problem_refused
        CallProblem.NOT_CONFIRMED -> R.string.call_problem_unconfirmed
        CallProblem.SYSTEM -> R.string.call_problem_system
        CallProblem.ANSWER_FAILED -> R.string.call_problem_answer
        CallProblem.CONTROL_FAILED -> R.string.call_problem_control
        CallProblem.MOVE_FAILED -> R.string.call_problem_move
        CallProblem.HOLD_NOT_AVAILABLE -> R.string.call_problem_hold_access
        CallProblem.HOLD_FAILED -> R.string.call_problem_hold
        CallProblem.OTHER_DEVICE -> R.string.call_problem_other_device
    }

    /** "1:02:03". */
    fun time(ms: Long): String {
        val s = maxOf(0, ms) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }
}
