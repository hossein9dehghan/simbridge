package dev.simbridge.link.call

import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.State
import org.junit.Assert.assertEquals
import org.junit.Test

class TakenCallTest {
    private val log = ArrayList<String>()
    private val later = ArrayList<Pair<Long, () -> Unit>>()
    private val port = object : CallAudioPort {
        override fun open(callbacks: CallAudioPort.Callbacks): AutoCloseable? = null
        override fun take() { log += "take" }
        override fun changed(active: Boolean) { log += "changed $active" }
        override fun over() { log += "over" }
        override fun ended() { log += "ended" }
        override fun rings() { log += "rings" }
        override fun ringsNoMore() { log += "rings no more" }
    }
    private val call = TakenCall({ ms, action -> later += ms to action }) { port }

    private fun state(state: State, id: String = "c", client: String = "", onPhone: Boolean = false) =
        call.onCall(CallState.newBuilder().setCallId(id).setState(state).setClientCallId(client).setOnPhone(onPhone).build())

    private fun pass(ms: Long) = later.filter { it.first == ms }.also { later.removeAll(it) }.forEach { it.second() }

    @Test fun dialled() {
        call.onSessions(setOf("p"))
        call.taking("p", "", "mine")
        assertEquals(listOf("take"), log)
        state(State.DIALING, client = "other", id = "x")
        state(State.DIALING, client = "mine")
        state(State.DIALING, client = "mine")
        state(State.ACTIVE, client = "mine")
        state(State.ACTIVE, client = "mine")
        assertEquals(listOf("take", "changed false", "changed true"), log)
        pass(TakenCall.UNKNOWN_MS)
        state(State.ENDED)
        state(State.ENDED)
        assertEquals(listOf("take", "changed false", "changed true", "ended", "over"), log)
    }

    @Test fun answered() {
        call.taking("p", "c", "")
        state(State.RINGING)
        state(State.ACTIVE)
        state(State.ACTIVE, id = "another")
        assertEquals(listOf("take", "rings", "rings no more", "changed true"), log)
    }

    @Test fun nothingWithoutAWishOfAnIphone() {
        state(State.RINGING)
        state(State.ACTIVE) // answered on this phone
        state(State.ENDED)
        call.onSessions(emptySet())
        call.onCarried("c")
        call.onCarried(null)
        assertEquals(listOf("rings", "rings no more"), log)
    }

    @Test fun everyCallThatRingsIsToldOnce() {
        state(State.RINGING)
        state(State.RINGING)
        state(State.RINGING, id = "d")
        state(State.ENDED)
        assertEquals(listOf("rings", "rings"), log)
        state(State.ENDED, id = "d")
        assertEquals(listOf("rings", "rings", "rings no more"), log)
    }

    @Test fun theUserGoesOnHere() {
        call.taking("p", "c", "")
        state(State.ACTIVE)
        state(State.ACTIVE, onPhone = true)
        state(State.ACTIVE)
        assertEquals(listOf("take", "changed true", "over"), log)
        call.taking("p", "c", "") // and back
        assertEquals("take", log.last())
    }

    @Test fun onHoldThePhonesSoundIsAnotherCalls() {
        call.taking("p", "c", "")
        state(State.ACTIVE)
        state(State.HOLDING)
        state(State.ACTIVE)
        assertEquals(listOf("take", "changed true", "over", "take", "changed true"), log)
    }

    private fun two() {
        call.taking("p", "c", "")
        state(State.ACTIVE)
        state(State.RINGING, id = "d")
        call.taking("p", "d", "")
        state(State.HOLDING)
        state(State.ACTIVE, id = "d")
    }

    @Test fun aSecondCallThatTheIphoneAnswersIsNoEnd() {
        two()
        assertEquals(listOf("take", "changed true", "rings", "take", "changed false", "rings no more", "changed true"), log)
    }

    @Test fun aSwapIsNoEndWhoeverIsToldFirst() {
        two()
        log.clear()
        call.taking("p", "c", "")
        state(State.HOLDING, id = "d")
        state(State.ACTIVE)
        call.taking("p", "d", "")
        state(State.ACTIVE, id = "d")
        state(State.HOLDING)
        // On this phone, without a wish of the iPhone.
        state(State.HOLDING, id = "d")
        state(State.ACTIVE)
        pass(TakenCall.SWAP_MS)
        assertEquals(listOf("changed false", "changed true", "changed true", "changed true", "changed true"), log)
    }

    @Test fun bothOnHoldIsAnEnd() {
        two()
        log.clear()
        state(State.HOLDING, id = "d")
        assertEquals(emptyList<String>(), log)
        pass(TakenCall.SWAP_MS)
        assertEquals(listOf("over"), log)
        call.taking("p", "c", "")
        state(State.ACTIVE)
        assertEquals(listOf("over", "take", "changed true"), log)
    }

    @Test fun oneEndsAndAndroidTakesTheOtherBack() {
        two()
        log.clear()
        state(State.ENDED, id = "d")
        state(State.ACTIVE)
        pass(TakenCall.SWAP_MS)
        assertEquals(listOf("changed false", "changed true"), log)
        state(State.ENDED)
        assertEquals(listOf("ended", "over"), log.takeLast(2))
    }

    @Test fun oneEndsAndTheOtherStaysOnHold() {
        two()
        log.clear()
        state(State.ENDED, id = "d")
        pass(TakenCall.SWAP_MS)
        assertEquals(listOf("changed false", "over"), log)
        state(State.ENDED)
        assertEquals("nothing is taken any more", listOf("changed false", "over"), log)
    }

    @Test fun oneOfTwoGoesOnHere() {
        two()
        log.clear()
        state(State.HOLDING, onPhone = true) // the one on hold
        assertEquals(emptyList<String>(), log)
        two()
        log.clear()
        state(State.ACTIVE, id = "d", onPhone = true)
        assertEquals(listOf("over"), log)
    }

    @Test fun aSwapThatAndroidRefuses() {
        two()
        log.clear()
        call.taking("p", "c", "")
        call.failed()
        assertEquals(emptyList<String>(), log)
        state(State.ENDED, id = "d")
        pass(TakenCall.SWAP_MS)
        assertEquals(listOf("changed false", "over"), log)
    }

    @Test fun refusedOrNeverSeen() {
        call.taking("p", "", "mine")
        call.failed()
        assertEquals(listOf("take", "over"), log)
        log.clear()
        call.taking("p", "", "mine")
        pass(TakenCall.UNKNOWN_MS)
        assertEquals(listOf("take", "over"), log)
    }

    @Test fun aLostIphone() {
        call.onSessions(setOf("p"))
        call.taking("p", "c", "")
        state(State.ACTIVE)
        log.clear()
        call.onSessions(setOf("q"))
        call.onSessions(setOf("p")) // back in time
        pass(TakenCall.LOST_MS)
        assertEquals(emptyList<String>(), log)
        call.onCarried("c")
        call.onSessions(emptySet())
        pass(TakenCall.LOST_MS)
        assertEquals("its sound goes on", emptyList<String>(), log)
        call.onCarried(null)
        pass(TakenCall.LOST_MS)
        assertEquals(listOf("over"), log)
    }

    @Test fun withoutAPort() {
        val none = TakenCall({ _, _ -> }) { null }
        none.taking("p", "c", "")
        none.failed()
    }
}
