package dev.simbridge.link.second

import dev.simbridge.link.eventually
import dev.simbridge.link.harness.FakeSound
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.call.CallEnd
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.RejectOutcome
import dev.simbridge.remote.call.ShownState
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.RemoteState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Calls and their sound between the real SIM side and the real second side, in real time over loopback sockets. Telecom and the hardware of both are fakes. */
class SecondPhoneCallsTest {
    /** A call that never comes must not hold up the others. */
    @get:Rule
    val limit: Timeout = Timeout.seconds(150)

    private val sim = RealSimPhone()
    private val second by lazy { RealSecondPhone(sim) }

    @After
    fun close() {
        sim.phone { finish(1, EndReason.REMOTE) }
        sim.phone { finish(2, EndReason.REMOTE) }
        eventually("no ghost calls") { second.system.shown.isEmpty() }
        eventually("the phone's sound is nobody's") { sim.carried == null }
        second.close()
        sim.close()
        assertEquals(emptyList<Throwable>(), second.problems)
    }

    private fun paired(mode: ConnectionMode = ConnectionMode.AUTOMATIC) {
        sim.sound.mode = FakeSound.Mode.TONE
        second.link.setMode(mode)
        assertNull(second.pair())
        eventually("a session") { second.link.state.value.phase == RemoteState.Phase.CONNECTED }
    }

    /** Both ways are open, as while the app is looked at. */
    private fun bothWays() {
        second.link.setForeground(true)
        eventually("both ways") { second.link.state.value.open.size == 2 }
    }

    private val line: CallLine get() = second.calls.lines.single()
    private fun shown() = second.system.shown.values.toList()

    private fun ringing(number: String = "+15550100") {
        sim.phone { ring(number = number) }
        eventually("it rings") { ShownState.RINGING in shown() }
    }

    /** Answered here, with sound in both directions. */
    private fun talking() {
        ringing()
        second.touch { answer(second.system.last) }
        eventually("active") { shown() == listOf(ShownState.ACTIVE) }
        sound()
    }

    /** Sound arrives on both sides from now on. */
    private fun sound() {
        eventually("sound here") { second.calls.audio == CallAudioState.Active(isHeard = true) }
        val heard = second.hardware.heard.get()
        val received = sim.sound.received
        eventually("the other party is heard") { second.hardware.heard.get() > heard + 10 }
        eventually("the voice arrives: ${sim.sound.level()} dB") { sim.sound.received > received + 10 && sim.sound.level() > -25 }
    }

    @Test
    fun anIncomingCall() {
        paired()
        talking()
        assertEquals(line.call.callId, sim.carried)
        assertTrue(sim.done.any { it == "PHONE answer 1" })
        sim.phone { finish(1, EndReason.REMOTE) }
        eventually("over") { shown().isEmpty() && second.calls.lines.isEmpty() }
        assertEquals(listOf(CallEnd.REMOTE), second.system.ends)
        val heard = second.hardware.heard.get()
        Thread.sleep(300)
        assertTrue("silence", second.hardware.heard.get() - heard < 5)
    }

    @Test
    fun rejectedMissedAndAnsweredThere() {
        paired()
        ringing()
        second.touch { end(second.system.last) }
        eventually("rejected") { "PHONE reject 1" in sim.done && second.calls.lines.isEmpty() }
        sim.phone { ring() }
        eventually("it rings") { shown() == listOf(ShownState.RINGING) }
        sim.phone { finish(2, EndReason.MISSED) }
        eventually("missed") { second.system.ends.lastOrNull() == CallEnd.UNANSWERED }
        sim.phone { ring() }
        eventually("it rings again") { shown() == listOf(ShownState.RINGING) }
        sim.phone { connect(3) }
        eventually("answered there") { second.system.ends.last() == CallEnd.ANSWERED_ELSEWHERE }
        assertTrue(second.calls.away!!.canTake)
        sim.phone { finish(3, EndReason.LOCAL) }
        eventually("over") { second.calls.lines.isEmpty() }
    }

    @Test
    fun rejectedWithAText() {
        paired()
        ringing()
        var outcome: RejectOutcome? = null
        second.touch { reject(second.system.last, "Later", "client-0001") { outcome = it } }
        eventually("rejected") { outcome == RejectOutcome.REJECTED }
        eventually("sent") { sim.sent.toList() == listOf("Later") }
    }

    @Test
    fun anOutgoingCall() {
        paired()
        second.touch { place("+1 555 0101", 2) }
        eventually("dialling") { "PHONE place sim=2 digits=8" in sim.done || sim.done.any { it.startsWith("PHONE place sim=2") } }
        eventually("active: ${sim.done} ${second.system.log} ${second.troubles}") { shown() == listOf(ShownState.ACTIVE) }
        sound()
        second.touch { end(second.system.last) }
        eventually("hung up") { "PHONE end 1" in sim.done && second.calls.lines.isEmpty() }
        assertTrue(second.troubles.isEmpty())
        second.touch { place("112", 0) }
        eventually("never from here") { second.troubles.toList() == listOf(CallProblem.EMERGENCY) }
        second.touch { place("110", 0) }
        eventually("a number that only the phone knows") { second.troubles.last() == CallProblem.EMERGENCY || second.troubles.last() == CallProblem.REFUSED }
    }

    @Test
    fun tonesAndMute() {
        paired()
        talking()
        val id = line.id
        for (digit in "12#") second.touch { playTones(id, digit.toString()) }
        eventually("tones") { sim.done.filter { it.startsWith("PHONE tone 1") }.size == 3 }
        second.touch { setMuted(id, true) }
        eventually("muted") { line.call.isMuted }
        Thread.sleep(300)
        val received = sim.sound.received
        Thread.sleep(300)
        assertEquals("nothing of the voice", received, sim.sound.received)
        second.touch { setMuted(id, false) }
        eventually("heard again") { sim.sound.received > received + 10 }
    }

    @Test
    fun holdingAndTwoCalls() {
        paired()
        talking()
        val first = line.id
        second.touch { setHeld(first, true) }
        eventually("held") { shown() == listOf(ShownState.HOLDING) }
        eventually("no sound of it") { sim.carried == null }
        second.touch { setHeld(first, false) }
        eventually("back") { shown() == listOf(ShownState.ACTIVE) }
        sound()
        // The second one.
        sim.phone { ring(number = "+15550102") }
        eventually("a second call") { second.calls.ringing?.canAnswerHolding == true }
        val other = second.calls.ringing!!.id
        second.touch { answer(other) }
        eventually("hold and answer") { shown() == listOf(ShownState.HOLDING, ShownState.ACTIVE) }
        eventually("the sound is the second's") { sim.carried != null && sim.carried == second.calls.talking?.call?.callId && second.calls.talking?.id == other }
        sound()
        eventually("can swap") { second.calls.canSwap }
        second.touch { swap() }
        eventually("swapped") { shown() == listOf(ShownState.ACTIVE, ShownState.HOLDING) && second.calls.talking?.id == first }
        sound()
        second.touch { end(first) }
        eventually("the other is left") { second.calls.lines.singleOrNull()?.id == other }
        eventually("Android takes it back by itself") { shown() == listOf(ShownState.ACTIVE) }
        sound()
        assertTrue(second.troubles.isEmpty())
    }

    @Test
    fun endAndAnswer() {
        paired()
        talking()
        sim.phone { ring(number = "+15550102") }
        eventually("a second call") { second.calls.ringing != null }
        second.touch { answer(second.system.last, holding = false) }
        eventually("the first is over, the second talks") { "PHONE end 1" in sim.done && shown() == listOf(ShownState.ACTIVE) && line.call.state == LiveCall.State.ACTIVE }
        sound()
    }

    @Test
    fun theConnectionIsLostInACall() {
        paired()
        bothWays()
        talking()
        val id = line.id
        sim.radio.away = true
        sim.cutWifi(true)
        eventually("lost") { second.calls.isLinkLost }
        assertEquals("it stays on the screen", listOf(ShownState.ACTIVE), shown())
        assertFalse("nobody hung up", sim.done.any { it.startsWith("PHONE end") })
        Thread.sleep(500)
        sim.radio.away = false
        sim.cutWifi(false)
        eventually("back") { !second.calls.isLinkLost }
        assertEquals("the same call", id, line.id)
        sound()
    }

    @Test
    fun theCallEndsWhileTheConnectionIsLost() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        talking()
        sim.radio.away = true
        eventually("lost") { second.calls.isLinkLost }
        sim.phone { finish(1, EndReason.REMOTE) }
        sim.radio.away = false
        eventually("the snapshot says it") { shown().isEmpty() && second.calls.lines.isEmpty() }
    }

    @Test
    fun overBluetoothWithOpus() {
        paired(ConnectionMode.BLUETOOTH_ONLY)
        talking()
        assertEquals(listOf(TransportKind.L2CAP to true), sim.bridge.ways())
        // The air holds its breath now and then.
        repeat(4) {
            sim.air.stall(300)
            Thread.sleep(600)
        }
        sound()
        val (undecodable, _) = sim.bridge.lost()
        assertEquals(0L, undecodable)
        assertFalse(second.calls.isLinkLost)
    }

    @Test
    fun fromWifiToBluetoothAndBackInOneCall() {
        paired()
        bothWays()
        talking()
        eventually("a second way waits") { sim.bridge.ways().map { it.first }.toSet() == setOf(TransportKind.TCP, TransportKind.L2CAP) }
        val port = sim.sound.sent
        val ends = second.system.ends.size
        sim.loseWifi(true)
        eventually("over Bluetooth") { second.calls.way?.kind == TransportKind.GATT }
        sound()
        assertTrue("the phone's sound went on", sim.sound.sent > port)
        sim.loseWifi(false)
        eventually("back over Wi-Fi", 60_000) { second.calls.way?.kind == TransportKind.TCP }
        sound()
        assertEquals(ends, second.system.ends.size)
    }

    @Test
    fun goingOnOnTheSimPhoneAndBack() {
        paired()
        talking()
        second.touch { giveToPhone(second.system.last) }
        eventually("given") { second.calls.away?.call?.isOnPhone == true && shown().isEmpty() }
        eventually("its sound too") { sim.carried == null }
        assertFalse(sim.done.any { it.startsWith("PHONE end") })
        second.touch { takeHere(calls.single().id) }
        eventually("back here") { shown() == listOf(ShownState.ACTIVE) }
        sound()
        assertEquals(1, sim.done.count { it.startsWith("PHONE RINGING") || it.startsWith("PHONE DIALING") })
    }

    @Test
    fun aPhoneWithoutItsHelper() {
        paired()
        sim.hasSound = false
        ringing()
        second.touch { answer(second.system.last) }
        eventually("active") { shown() == listOf(ShownState.ACTIVE) }
        Thread.sleep(1_000)
        assertEquals(CallAudioState.Connecting, second.calls.audio)
        // The helper starts in the middle of the call.
        sim.hasSound = true
        sound()
    }

    @Test
    fun hardwareThatStandsStillIsStartedAgain() {
        paired()
        talking()
        val opened = second.hardware.opened.get()
        second.hardware.stands = true
        eventually("a new start") { second.hardware.opened.get() == opened + 1 }
        second.hardware.stands = false
        sound()
        assertEquals("once", opened + 1, second.hardware.opened.get())
    }

    @Test
    fun anotherCallOfThisPhone() {
        paired()
        talking()
        val id = line.id
        second.touch { second.system.events.onHold(id, true) }
        second.touch { second.system.events.onOtherCall(true) }
        eventually("held there too") { line.call.state == LiveCall.State.HOLDING }
        second.touch { second.system.events.onOtherCall(false) }
        eventually("taken back") { shown() == listOf(ShownState.ACTIVE) }
        sound()
    }
}
