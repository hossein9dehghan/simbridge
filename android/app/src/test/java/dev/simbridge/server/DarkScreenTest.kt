package dev.simbridge.server

import dev.simbridge.server.DarkScreen.Companion.RING_MS
import dev.simbridge.server.DarkScreen.Companion.SETTLE_MS
import dev.simbridge.server.DarkScreen.Companion.SOUND_MS
import dev.simbridge.server.DarkScreen.Companion.WINDOW_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DarkScreenTest {
    private class Due(val at: Long, val action: () -> Unit)

    private var now = 1_000_000L
    private val due = ArrayList<Due>()
    private var sleeps = 0

    private val phone = object : DarkScreen.Screen {
        override var on = false
        override var busy = false
        var works = true
        override fun sleep() {
            sleeps++
            if (!works) return
            on = false
            dark.turnedOff()
        }
    }
    private val dark: DarkScreen = DarkScreen(phone, later = { ms, action -> due += Due(now + ms, action) }, nowMs = { now }).apply { begin() }

    private fun pass(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
            due.remove(next)
            now = next.at
            next.action()
        }
        now = end
    }

    private fun lights() {
        phone.on = true
        dark.turnedOn()
    }

    private fun goesDark() {
        phone.on = false
        dark.turnedOff()
    }

    private fun onAndDarkAgain() {
        val before = sleeps
        lights()
        pass(SETTLE_MS)
        assertEquals(before + 1, sleeps)
        assertFalse(phone.on)
    }

    private fun staysOn() {
        pass(60_000)
        assertTrue(phone.on)
    }

    /** Dialled by the iPhone in the dark, answered, and its sound runs. */
    private fun carried() {
        dark.take()
        dark.changed(false)
        dark.sound()
        pass(400)
        onAndDarkAgain()
        pass(5_000)
        dark.changed(true)
    }

    @Test fun dialledInTheDark() {
        dark.take()
        pass(400)
        onAndDarkAgain() // the call screen
        dark.changed(false)
        dark.sound()
        pass(5_000)
        dark.changed(true)
        pass(100)
        onAndDarkAgain()
        pass(120_000)
        dark.ended()
        dark.over()
        pass(300)
        onAndDarkAgain() // "call ended"
        assertEquals(3, sleeps)
    }

    @Test fun nothingIsDoneAtADisplayThatStaysOff() {
        carried()
        dark.ended()
        dark.over()
        pass(60_000)
        assertEquals(1, sleeps)
    }

    @Test fun aDisplayThatWasOnIsLeftAloneForTheWholeCall() {
        lights()
        pass(10_000)
        dark.take()
        dark.changed(false)
        dark.changed(true)
        dark.sound()
        pass(1_000)
        goesDark()
        dark.ended()
        dark.over()
        lights()
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun answeredInTheDark() {
        dark.rings()
        pass(300)
        lights()
        pass(4_000)
        assertEquals("it rings, and the phone behaves as always", 0, sleeps)
        dark.take()
        pass(150)
        assertEquals(0, sleeps)
        dark.ringsNoMore()
        dark.changed(true)
        pass(SETTLE_MS)
        assertEquals(1, sleeps)
        assertFalse(phone.on)
        pass(500)
        onAndDarkAgain()
    }

    @Test fun itRingsOnUntilAndroidHasAnswered() {
        dark.rings()
        lights()
        pass(3_000)
        dark.take()
        pass(1_500)
        assertEquals(0, sleeps)
        dark.ringsNoMore()
        dark.changed(true)
        pass(SETTLE_MS)
        assertEquals(1, sleeps)
    }

    @Test fun theDisplayMayComeOnBeforeAndroidTellsOfTheCall() {
        lights()
        pass(RING_MS - 1)
        dark.rings()
        pass(5_000)
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        pass(SETTLE_MS)
        assertEquals(1, sleeps)
    }

    @Test fun onBeforeItRang() {
        lights()
        pass(RING_MS)
        dark.rings()
        pass(5_000)
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun onBeforeWeLooked() {
        phone.on = true
        dark.begin()
        dark.rings()
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun onAndNotToldYet() {
        phone.on = true // the broadcast is on its way
        dark.rings()
        dark.turnedOn()
        pass(3_000)
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        pass(SETTLE_MS)
        assertEquals(1, sleeps)
    }

    @Test fun unlockedWhileItRang() {
        dark.rings()
        lights()
        pass(1_000)
        dark.unlocked()
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun notTheIphonesCall() {
        dark.rings()
        lights()
        pass(2_000)
        dark.ringsNoMore() // answered here, or missed
        dark.changed(true)
        dark.ended()
        dark.over()
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun theUserWakesItInTheCall() {
        carried()
        pass(WINDOW_MS)
        lights()
        pass(1_000)
        dark.changed(true)
        dark.ended()
        dark.over()
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun theUserWakesItAndItIsDarkAgainAtTheEnd() {
        carried()
        pass(20_000)
        lights()
        pass(20_000)
        goesDark()
        pass(20_000)
        dark.ended()
        dark.over()
        lights()
        staysOn()
        assertEquals("left alone for the rest of the call", 1, sleeps)
    }

    @Test fun onAgainInTheSameMomentMayBeTheUser() {
        dark.take()
        pass(300)
        onAndDarkAgain()
        pass(300)
        lights()
        staysOn()
        dark.changed(true) // nothing of the call has turned it on
        dark.sound()
        staysOn()
        assertEquals(1, sleeps)
        goesDark()
        dark.ended()
        dark.over()
        onAndDarkAgain()
    }

    @Test fun unlockedInTheCall() {
        carried()
        pass(100)
        lights()
        dark.unlocked()
        staysOn()
        dark.ended()
        dark.over()
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun takenBackOrLost() {
        carried()
        dark.over()
        pass(100)
        lights()
        staysOn()
        dark.ended()
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun withoutSoundSomebodyTalksHere() {
        dark.take()
        dark.changed(true)
        pass(SOUND_MS)
        dark.ended()
        dark.over()
        lights()
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun neverActiveEndsDarkToo() {
        dark.take()
        dark.changed(false)
        pass(30_000)
        dark.ended() // nobody answered
        dark.over()
        onAndDarkAgain()
    }

    @Test fun anotherAppsCall() {
        phone.busy = true
        dark.take()
        phone.busy = false
        lights()
        staysOn()
        goesDark()
        pass(60_000)

        dark.take()
        phone.busy = true
        lights()
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun anotherCallRings() {
        carried()
        pass(10_000)
        dark.rings()
        lights()
        staysOn()
        dark.ringsNoMore()
        dark.ended()
        dark.over()
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun aSecondCallThatTheIphoneAnswersToo() {
        carried()
        pass(10_000)
        dark.rings()
        lights()
        pass(3_000)
        assertEquals("not answered yet", 1, sleeps)
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        pass(SETTLE_MS)
        assertEquals(2, sleeps)
        assertFalse(phone.on)
        dark.changed(true) // swapped
        onAndDarkAgain()
        dark.changed(false) // one of them ended
        onAndDarkAgain()
        dark.ended()
        onAndDarkAgain()
    }

    @Test fun aSecondCallWhileTheUserLooks() {
        carried()
        pass(10_000)
        lights()
        pass(5_000)
        dark.rings()
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun twoRing() {
        dark.rings()
        dark.rings()
        lights()
        pass(3_000)
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun theNextCallRightAfterOne() {
        carried()
        dark.ended()
        dark.over()
        pass(100)
        lights()
        dark.take() // before the display could go off
        pass(SETTLE_MS)
        assertEquals(2, sleeps)
        pass(WINDOW_MS)
        lights()
        staysOn()
        assertEquals(2, sleeps)
    }

    @Test fun afterTheEndTheDisplayIsTheUsers() {
        carried()
        dark.ended()
        dark.over()
        pass(WINDOW_MS)
        lights()
        staysOn()
        assertEquals(1, sleeps)
    }

    @Test fun whatDidNotWorkIsTriedWithTheNextChange() {
        phone.works = false
        dark.take()
        lights()
        pass(60_000)
        assertEquals(1, sleeps)
        phone.works = true
        dark.changed(false)
        pass(SETTLE_MS)
        assertEquals(2, sleeps)
        assertFalse(phone.on)
    }

    @Test fun theHelperCameWhileItRang() {
        dark.rings()
        lights()
        dark.begin()
        dark.take()
        dark.ringsNoMore()
        dark.changed(true)
        staysOn()
        assertEquals(0, sleeps)
    }

    @Test fun switchedOffOrWithoutTheHelper() {
        carried()
        dark.forget()
        dark.ended()
        dark.over()
        lights()
        staysOn()
        assertEquals(1, sleeps)
    }
}
