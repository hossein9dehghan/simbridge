package dev.simbridge.ui.remote

import dev.simbridge.R
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.audio.SoundWay
import dev.simbridge.remote.audio.WayLevel
import dev.simbridge.remote.audio.WayReason
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.sync.SoundProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** The words of the call screen of the second phone. */
class CallTextsTest {
    private fun line(state: LiveCall.State = LiveCall.State.ACTIVE, here: Boolean = true, change: LiveCall.() -> LiveCall = { this }) =
        CallLine(LiveCall("1", "c", "+15550100", isIncoming = true, state = state, isHere = here, connectedAtMs = 0).change())

    private fun state(audio: CallAudioState = CallAudioState.Active(true), change: CallsState.() -> CallsState = { this }) = CallsState(audio = audio).change()

    @Test
    fun theStatusOfACall() {
        assertEquals(R.string.call_incoming, CallTexts.status(line(LiveCall.State.RINGING)))
        assertEquals(R.string.call_connecting, CallTexts.status(line(LiveCall.State.RINGING) { copy(isAnswering = true) }))
        assertEquals(R.string.call_on_hold, CallTexts.status(line(LiveCall.State.HOLDING)))
        assertEquals(R.string.call_on_hold, CallTexts.status(line { copy(isHeldHere = true) }))
        assertEquals(R.string.call_calling, CallTexts.status(line(LiveCall.State.DIALING) { copy(connectedAtMs = null) }))
        assertNull(CallTexts.status(line()))
        assertEquals("1:23", CallTexts.time(83_000))
        assertEquals("1:00:01", CallTexts.time(3_601_000))
    }

    @Test
    fun whatIsSaidAboutTheSound() {
        assertEquals(emptyList<Int>(), CallTexts.sound(state(), line(), null))
        assertEquals(listOf(R.string.call_link_lost), CallTexts.sound(state { copy(isLinkLost = true) }, line(), null))
        assertEquals(listOf(R.string.call_on_sim_phone, R.string.call_speak_there), CallTexts.sound(state(), line(here = false), null))
        assertEquals(listOf(R.string.call_not_heard), CallTexts.sound(state(CallAudioState.Active(false)) { copy(mayRecord = false) }, line(), null))
        assertEquals(listOf(R.string.call_not_heard_yet), CallTexts.sound(state(CallAudioState.Active(false)), line(), null))
        assertEquals(listOf(R.string.call_other_app), CallTexts.sound(state(), line { copy(isHeldHere = true) }, null))
        assertEquals(listOf(R.string.call_sound_connecting), CallTexts.sound(state(CallAudioState.Connecting), line(), null))
        // The SIM phone said why before.
        assertEquals(listOf(R.string.call_speak_there, R.string.call_helper_debugging), CallTexts.sound(state(CallAudioState.Connecting), line(), SoundProblem.WIRELESS_DEBUGGING_OFF))
        // What fails on this phone has its own words.
        assertEquals(listOf(R.string.call_no_sound_device), CallTexts.sound(state(CallAudioState.Unavailable(CallAudioState.Problem.DEVICE)), line(), SoundProblem.HELPER_OFF))
        for (problem in CallAudioState.Problem.entries) assertEquals(1, CallTexts.sound(state(CallAudioState.Unavailable(problem)), line(), null).size)
        assertEquals("every word has its text", SoundProblem.entries.size - 1, SoundProblem.entries.map(CallTexts::helper).toSet().size)
    }

    @Test
    fun theWayOfTheSound() {
        assertNull(CallTexts.way(state(CallAudioState.Connecting)))
        assertEquals(R.string.call_over_wifi to false, CallTexts.way(state { copy(over = TransportKind.TCP) }))
        assertEquals(R.string.call_over_bluetooth to true, CallTexts.way(state { copy(way = SoundWay(TransportKind.GATT, WayLevel.WEAK, WayReason.OTHER_WEAK)) }))
        assertEquals(R.string.call_way_both to false, CallTexts.way(state { copy(way = SoundWay(TransportKind.GATT, WayLevel.FAIR, WayReason.FIRST, isDoubled = true)) }))
        assertEquals(R.string.call_way_all_weak to false, CallTexts.way(state { copy(way = SoundWay(TransportKind.GATT, WayLevel.BAD, WayReason.BOTH_WEAK, isWeak = true)) }))
    }

    @Test
    fun outputsAndProblems() {
        assertEquals(R.string.call_earpiece, CallTexts.output(SoundOutput("e", SoundOutput.Kind.EARPIECE)))
        assertNull("its own name", CallTexts.output(SoundOutput("b", SoundOutput.Kind.BLUETOOTH, "Buds")))
        assertEquals(R.string.call_headset, CallTexts.output(SoundOutput("b", SoundOutput.Kind.BLUETOOTH)))
        assertEquals(CallProblem.entries.size, CallProblem.entries.map(CallTexts::problem).toSet().size)
    }

    @Test
    fun whatCallsStillNeed() {
        assertEquals(emptyList<CallNeed>(), CallSetup.needs(microphone = true, notifications = true, fullScreen = true))
        assertEquals(CallNeed.entries, CallSetup.needs(microphone = false, notifications = false, fullScreen = false))
    }

    @Test
    fun bothLanguagesHaveTheTextsOfCalls() {
        fun names(dir: String) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$dir/calls.xml")).getElementsByTagName("string")
            .let { list -> (0 until list.length).associate { list.item(it).attributes.getNamedItem("name").nodeValue to list.item(it).textContent } }
        val en = names("values")
        val fa = names("values-fa")
        assertEquals(en.keys, fa.keys)
        for ((name, text) in en) assertEquals(name, text.count { it == '%' }, fa.getValue(name).count { it == '%' })
        assertTrue(en.size > 80)
    }
}
