package dev.simbridge.link.second

import dev.simbridge.link.eventually
import dev.simbridge.link.harness.FakeSound
import dev.simbridge.protocol.v1.CallState.EndReason
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.call.CallEnd
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.ShownState
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.sync.Announcer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList

/** Two real second sides on one real SIM side at once (several.md), in real time over loopback sockets. Telecom and the hardware are fakes. */
class TwoDevicesTest {
    @get:Rule
    val limit: Timeout = Timeout.seconds(150)

    private val sim = RealSimPhone()
    private val one by lazy { RealSecondPhone(sim) }
    private val two by lazy { RealSecondPhone(sim) }
    private val cleared = HashMap<RealSecondPhone, CopyOnWriteArrayList<List<Long>>>()
    private val notices = HashMap<RealSecondPhone, CopyOnWriteArrayList<Notice>>()

    @After
    fun close() {
        sim.phone { finish(1, EndReason.REMOTE) }
        for (it in listOf(one, two)) eventually("no ghost calls") { it.system.shown.isEmpty() }
        one.close()
        two.close()
        sim.close()
        assertEquals(emptyList<Throwable>(), one.problems + two.problems)
    }

    private fun paired() {
        sim.sound.mode = FakeSound.Mode.TONE
        for (it in listOf(one, two)) {
            cleared[it] = CopyOnWriteArrayList()
            notices[it] = CopyOnWriteArrayList()
            it.phone.announcer = object : Announcer {
                override suspend fun message(notice: Notice) {
                    notices.getValue(it) += notice
                }

                override suspend fun clear(kind: RowKind, ids: List<Long>) {
                    if (kind == RowKind.SMS) cleared.getValue(it) += ids
                }
            }
            it.link.setMode(ConnectionMode.WIFI_ONLY)
            assertNull(it.pair())
            eventually("a session") { it.link.state.value.phase == RemoteState.Phase.CONNECTED && it.phone.info.state.value.sims.isNotEmpty() }
        }
        assertEquals(2, sim.pairedCount)
    }

    private fun shown(it: RealSecondPhone) = it.system.shown.values.toList()

    private fun ringing() {
        sim.phone { ring() }
        for (it in listOf(one, two)) eventually("it rings") { shown(it) == listOf(ShownState.RINGING) }
    }

    private fun sound(it: RealSecondPhone) {
        eventually("sound") { it.calls.audio == CallAudioState.Active(isHeard = true) }
        val heard = it.hardware.heard.get()
        val received = sim.sound.received
        eventually("the other party is heard") { it.hardware.heard.get() > heard + 10 }
        eventually("the voice arrives") { sim.sound.received > received + 10 }
    }

    @Test
    fun bothAnswerAtOnceAndOneHasTheCall() {
        paired()
        ringing()
        val first = one.system.last
        val second = two.system.last
        one.touch { answer(first) }
        two.touch { answer(second) }
        eventually("one has it") { listOf(shown(one), shown(two)).sortedBy { it.size } == listOf(emptyList(), listOf(ShownState.ACTIVE)) }
        val (winner, loser) = if (shown(one).isNotEmpty()) one to two else two to one
        sound(winner)
        eventually("the other ended it as answered elsewhere") { loser.system.ends.lastOrNull() == CallEnd.ANSWERED_ELSEWHERE }
        assertTrue("and has no sound", loser.calls.audio == CallAudioState.None)
        assertTrue(loser.calls.away?.call?.isElsewhere == true)
        assertEquals(1, sim.done.count { it == "PHONE answer 1" })
        assertFalse("nobody hung up", sim.done.any { it.startsWith("PHONE end") || it.startsWith("PHONE reject") })
        assertEquals(listOf("take"), sim.sound.silence.toList())
        assertTrue(winner.troubles.isEmpty())
        assertTrue(loser.troubles.all { it == CallProblem.OTHER_DEVICE })
    }

    @Test
    fun continueHereTakesItFromTheOtherWithoutHangingUp() {
        paired()
        ringing()
        one.touch { answer(one.system.last) }
        eventually("active on one") { shown(one) == listOf(ShownState.ACTIVE) && shown(two).isEmpty() }
        sound(one)
        eventually("two may take it") { two.calls.away?.canTake == true }
        two.touch { takeHere(calls.single().id) }
        eventually("here now") { shown(two) == listOf(ShownState.ACTIVE) }
        sound(two)
        eventually("one is told") { shown(one).isEmpty() && one.troubles.contains(CallProblem.OTHER_DEVICE) }
        assertEquals(CallEnd.ANSWERED_ELSEWHERE, one.system.ends.last())
        eventually("one's sound stops") { one.calls.audio == CallAudioState.None }
        assertTrue(one.calls.away!!.call.isElsewhere)
        assertFalse("the call itself was never touched", sim.done.any { it.startsWith("PHONE end") })
        // The SIM phone stayed silent and dark all the while (audio.md).
        assertEquals(listOf("take"), sim.sound.silence.toList())
        // And back to the first.
        one.touch { takeHere(calls.single().id) }
        eventually("back on one") { shown(one) == listOf(ShownState.ACTIVE) && shown(two).isEmpty() }
        sound(one)
        assertEquals(listOf("take"), sim.sound.silence.toList())
        // Hanging up is for any device.
        two.touch { end(calls.single().id) }
        eventually("hung up from the other") { "PHONE end 1" in sim.done && one.calls.lines.isEmpty() }
        eventually("silent no more") { sim.sound.silence.toList() == listOf("take", "over") }
    }

    @Test
    fun aTextSentOnOneIsOnTheOtherAtOnce() {
        paired()
        val thread = one.phone.messages.open("+15550100")
        one.run { one.phone.messageSync.send("from one", thread, 0) }
        eventually("on two") {
            two.phone.messages.conversations().flatMap { c -> two.phone.messages.latest(c.id, 10).messages }.any { it.text == "from one" && it.outgoing }
        }
        assertTrue("no notification for it", notices.getValue(two).isEmpty())
        assertEquals(0, two.phone.messages.unreadCount())
    }

    @Test
    fun readOnOneIsReadOnTheOtherWhateverTheSimPhoneAllows() {
        sim.access = PhoneAccess.State.OFF
        paired()
        val id = sim.receive("+15550100", "for both")
        for (it in listOf(one, two)) eventually("unread on each") { it.phone.messages.unreadCount() == 1 && notices.getValue(it).size == 1 }
        one.run { one.phone.markRead(one.phone.messages.conversations().single().id) }
        eventually("read on two") { two.phone.messages.unreadCount() == 0 }
        assertEquals(listOf(notices.getValue(two).single().message), cleared.getValue(two).flatten())
        assertFalse("the SIM phone's own stays as it was", sim.inbox.all().first { it.id == id }.read)
    }
}
