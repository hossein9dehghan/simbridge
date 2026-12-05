package dev.simbridge.shell

import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.server.SilenceReport.Known
import dev.simbridge.server.SilenceReport.Mic
import dev.simbridge.server.SilenceReport.TestOutcome
import dev.simbridge.server.SilenceReport.TestState
import dev.simbridge.server.SilenceReport.TestStep
import dev.simbridge.shell.Setting.FAKE_HEADSET
import dev.simbridge.shell.Setting.MIC_MUTE
import dev.simbridge.shell.Setting.VOICE_MUTE
import dev.simbridge.shell.Setting.VOICE_VOLUME_EARPIECE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import kotlin.random.Random

/** [SilenceFinder] with the real [Silencer] on a phone and in calls that the test makes. */
class SilenceFinderTest {
    /** What a phone does with each method, and what its calls sound like then. */
    private inner class FakePhone : SilencePhone, FinderPhone {
        val now = linkedMapOf(MIC_MUTE to 0, VOICE_MUTE to 0, FAKE_HEADSET to 0, VOICE_VOLUME_EARPIECE to 7)
        var call = false
        var emergency = false
        var otherApp = false
        val refuses = HashSet<Setting>()
        var headset = false
        val log = ArrayList<String>()

        /** The methods with which the capture gives zeros, ends, or blocks; with which the voice goes no further, or elsewhere. */
        val zeros = HashSet<Setting>()
        val stops = HashSet<Setting>()
        val mutesVoice = HashSet<Setting>()
        val astray = HashSet<Setting>()
        val hidesVoice = HashSet<Setting>()

        /** The phone undoes it, as often as it is made. */
        val fights = HashSet<Setting>()

        // After the call.
        var loud: Boolean? = true
        var free: Boolean? = true
        var hard = 0
        var hardHelps = true

        // What it sends.
        var uplink: ((Int) -> Unit)? = null
        var showsUplink = false
        var uplinkHarms = false
        var opened = 0

        override fun inCall() = call && !emergency && !otherApp
        override fun read(setting: Setting): Int? = if (setting == FAKE_HEADSET && headset) null else now[setting]
        override fun write(setting: Setting, value: Int): Boolean {
            log += "$setting=$value"
            if (setting in refuses) return false
            now[setting] = value
            return true
        }

        override fun minVoiceVolume() = 0
        override fun lowestVolumes() = mapOf(VOICE_VOLUME_EARPIECE to 1)
        override fun inUse() = VOICE_VOLUME_EARPIECE
        override fun renew(setting: Setting, sure: Boolean, between: () -> Unit) = between()
        override fun route() = 1
        override fun mayTake() = !otherApp && !emergency
        fun on(setting: Setting) = now[setting] == 1 && setting in SWITCHES

        override fun hasRealHeadset() = headset
        override fun isIdle() = !call
        override fun ringsLoud() = loud
        override fun outputIsFree() = free
        override fun undoHard(way: Way) {
            hard++
            if (hardHelps) {
                loud = true
                free = true
            }
        }

        override fun openUplink(heard: (Int) -> Unit): Closeable? {
            if (!showsUplink && !uplinkHarms) return null
            opened++
            uplink = heard
            return Closeable { uplink = null }
        }
    }

    private val SWITCHES = setOf(MIC_MUTE, VOICE_MUTE, FAKE_HEADSET)
    private val phone = FakePhone()
    private var stored: String? = null
    private val store = object : NotesStore {
        override fun load() = stored
        override fun save(text: String) {
            stored = text
        }
    }

    private class FakeGuard : SilenceGuard {
        val kept = LinkedHashMap<Setting, Int>()
        override fun keep(setting: Setting, original: Int, value: Int?) {
            kept.putIfAbsent(setting, original)
        }

        override fun clear(setting: Setting) {
            kept.remove(setting)
        }

        override fun here() = Unit
        override fun finish() = true
    }

    private val guards = ArrayList<FakeGuard>()
    private var guardFails = false
    private var now = 0L
    private var model = "Pixel 99"
    private var build = "brand/pixel:17/ABC/1:user"
    private var sco: Boolean? = true

    private lateinit var finder: SilenceFinder
    private lateinit var silencer: Silencer

    /** The process begins. */
    private fun process() {
        finder = SilenceFinder(PhoneProfile(model, build, "google") { sco }, phone, store) { now }
        silencer = Silencer({ finder.methods() }, phone, { if (guardFails) throw IOException() else FakeGuard().also { guards += it } }, { now }, {}, ownThread = false, judge = finder)
    }

    private val random = Random(1)

    /** The other party is heard, the iPhone is heard; each can be switched off by the test. */
    private var party = -30
    private var speaks = true
    private var sound = false
    private var owner = Any()
    private val voice = ArrayDeque<Int>()
    private var word = 0
    private var wordDb = -20

    /** One step of 100 ms: five frames each way, then [Silencer.step]. */
    private fun step(): Boolean {
        for (i in 0 until 5) {
            now += 20
            if (sound) frame()
        }
        val more = silencer.step()
        for (s in phone.fights) if (phone.on(s)) phone.now[s] = 0
        return more
    }

    private fun frame() {
        if (word-- <= 0) {
            word = random.nextInt(4, 14)
            wordDb = if (speaks && random.nextBoolean()) random.nextInt(-30, -10) else -70
        }
        val said = if (speaks) wordDb + random.nextInt(-3, 4) else -120
        val stuck = phone.mutesVoice.any { phone.on(it) }
        if (!stuck) finder.said(said)
        finder.goes(phone.astray.none { phone.on(it) })
        val harmed = phone.uplinkHarms && phone.uplink != null
        if (phone.stops.none { phone.on(it) } && !harmed) silencer.level(if (phone.zeros.any { phone.on(it) }) -120 else party)
        voice.addLast(if (stuck || phone.hidesVoice.any { phone.on(it) }) -120 else said)
        while (voice.size > 12) voice.removeFirst()
        if (phone.showsUplink) phone.uplink?.invoke(if (voice.size == 12 && voice.first() > -60) voice.first() - 10 else -80)
    }

    private fun pass(ms: Long) {
        repeat((ms / 100).toInt()) { step() }
    }

    private fun begin(early: Boolean = true) {
        phone.call = true
        if (early) silencer.take(0)
        step()
        silencer.call(active = true)
        sound = true
        owner = Any()
        silencer.hold(owner)
    }

    private fun end() {
        sound = false
        silencer.release(owner)
        silencer.drop()
        phone.call = false
    }

    private fun known(way: TestStep) = finder.report().ways[way]
    private fun assertBack() {
        assertEquals(mapOf(MIC_MUTE to 0, VOICE_MUTE to 0, FAKE_HEADSET to 0, VOICE_VOLUME_EARPIECE to 7), phone.now)
        assertTrue(guards.all { it.kept.isEmpty() })
    }

    @Test fun worksAtOnceAndIsRemembered() {
        process()
        begin()
        assertEquals("nothing before it was heard as it is", PhoneSilence.NONE, silencer.state)
        pass(800)
        assertFalse(phone.on(FAKE_HEADSET))
        pass(700)
        assertTrue(phone.on(FAKE_HEADSET))
        assertEquals(PhoneSilence(mic = true, ear = true), silencer.state)
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
        pass(5_000)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        assertTrue(finder.report().isKnown)
        end()
        pass(500)
        assertBack()
        pass(5_000)
        assertFalse(finder.busy)

        // The next one is silent from the beginning.
        phone.call = true
        silencer.take(0)
        step()
        assertTrue(phone.on(FAKE_HEADSET))
        // Also in another process.
        phone.call = false
        pass(20_000)
        process()
        assertEquals(Way.HEADSET.methods(mic = false), finder.methods())
    }

    @Test fun deadDownlinkIsUndoneSoonAndTheNextOneComes() {
        phone.zeros += FAKE_HEADSET
        process()
        begin()
        pass(1_500)
        assertTrue(phone.on(FAKE_HEADSET))
        val from = now
        while (phone.on(FAKE_HEADSET)) step()
        assertTrue("${now - from}", now - from <= 2_000)
        pass(500)
        assertEquals(Known.NO_SOUND, known(TestStep.HEADSET))
        pass(2_000)
        assertTrue(phone.on(VOICE_MUTE))
        assertEquals("the room is heard: nothing says that the voice would go on", PhoneSilence(mic = false, ear = true), silencer.state)
        pass(6_000)
        assertEquals(Known.WORKS, known(TestStep.MUTE))
        end()
        pass(5_000)
        assertBack()
        begin()
        step()
        assertTrue(phone.on(VOICE_MUTE))
        assertFalse(phone.on(FAKE_HEADSET))
    }

    @Test fun framesThatStopAreAsBad() {
        phone.stops += FAKE_HEADSET
        process()
        begin()
        pass(1_500)
        assertTrue(phone.on(FAKE_HEADSET))
        pass(1_500)
        assertFalse(phone.on(FAKE_HEADSET))
        pass(1_000)
        assertEquals(Known.NO_SOUND, known(TestStep.HEADSET))
    }

    @Test fun captureThatEndsOrIsRefusedIsBlamedOnceItRunsAgain() {
        process()
        begin()
        pass(1_500)
        silencer.broke(capture = true)
        silencer.release(owner)
        sound = false
        pass(8_000)
        assertFalse(phone.on(FAKE_HEADSET))
        assertEquals("not known before it runs again", Known.NOT_TRIED, known(TestStep.HEADSET))
        sound = true
        silencer.hold(owner)
        pass(1_000)
        assertEquals(Known.NO_SOUND, known(TestStep.HEADSET))
    }

    @Test fun captureThatDoesNotOpenWithWhatWasRemembered() {
        stored = SilenceNotes(build).with(Way.HEADSET, WayNote(works = true)).encode()
        process()
        phone.call = true
        silencer.take(0)
        step()
        assertTrue(phone.on(FAKE_HEADSET))
        silencer.hold(owner)
        silencer.broke(capture = true)
        silencer.release(owner)
        step()
        assertFalse("the next try is without it", phone.on(FAKE_HEADSET))
        sound = true
        silencer.hold(owner)
        pass(1_000)
        val note = SilenceNotes.decode(stored!!, build).of(Way.HEADSET)
        assertTrue("one bad call is not the end of what worked", note.works && note.faults == 2)
    }

    @Test fun voiceThatGoesNoFurther() {
        phone.mutesVoice += FAKE_HEADSET
        process()
        begin()
        pass(1_500)
        assertTrue(phone.on(FAKE_HEADSET))
        pass(1_300)
        assertFalse(phone.on(FAKE_HEADSET))
        pass(1_000)
        assertEquals(Known.NO_VOICE, known(TestStep.HEADSET))
    }

    @Test fun voiceThatGoesElsewhere() {
        phone.astray += FAKE_HEADSET
        process()
        begin()
        pass(4_000)
        assertEquals(Known.NO_VOICE, known(TestStep.HEADSET))
    }

    @Test fun refusedIsNotTriedAgain() {
        phone.refuses += FAKE_HEADSET
        process()
        begin()
        pass(4_000)
        assertEquals(Known.REFUSED, known(TestStep.HEADSET))
        assertTrue(phone.on(VOICE_MUTE))
        end()
        pass(5_000)
        phone.log.clear()
        begin()
        pass(8_000)
        assertFalse(phone.log.any { it.startsWith("FAKE_HEADSET") })
    }

    @Test fun routeThatFightsBackIsLeft() {
        phone.fights += FAKE_HEADSET
        process()
        begin()
        pass(6_000)
        assertEquals("half: it may have been a user", 2, SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults)
        end()
        pass(6_000)
        begin()
        pass(3_000)
        assertEquals(Known.FOUGHT, known(TestStep.HEADSET))
        pass(3_000)
        assertTrue(phone.on(VOICE_MUTE))
    }

    @Test fun whoeverPressesSpeakerOnceDoesNotEndIt() {
        process()
        begin()
        pass(6_500)
        phone.now[FAKE_HEADSET] = 0
        pass(300)
        assertTrue(phone.on(FAKE_HEADSET))
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
    }

    @Test fun silenceOfTheOtherPartyIsNobodysFault() {
        process()
        begin()
        pass(1_500)
        party = -120
        pass(10_000)
        assertEquals("not heard either without it: only a doubt", 1, SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults)
        assertFalse("not silenced while nothing is heard", phone.on(FAKE_HEADSET))
        party = -30
        pass(3_000)
        assertTrue("tried again", phone.on(FAKE_HEADSET))
        end()
        pass(5_000)
        assertBack()
    }

    @Test fun nothingIsSilencedBeforeTheOtherPartyWasHeard() {
        party = -120
        process()
        begin()
        pass(30_000)
        assertTrue(phone.log.isEmpty())
        party = -30
        pass(3_000)
        assertTrue(phone.on(FAKE_HEADSET))
    }

    @Test fun silenceWhileDiallingIsNotHeldAgainstWhatWorks() {
        stored = SilenceNotes(build).with(Way.HEADSET, WayNote(works = true)).encode()
        process()
        party = -120
        phone.call = true
        silencer.take(0)
        sound = true
        silencer.hold(owner)
        pass(15_000)
        assertTrue(phone.on(FAKE_HEADSET))
        silencer.call(active = true)
        party = -30
        pass(10_000)
        assertTrue(phone.on(FAKE_HEADSET))
        party = -120
        pass(5_000)
        assertTrue("a pause", phone.on(FAKE_HEADSET))
        pass(5_000)
        party = -30
        pass(5_000)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        assertTrue("and silent again", phone.on(FAKE_HEADSET))
    }

    @Test fun afterTenSecondsOneChangeAndThenBothPlay() {
        phone.stops += FAKE_HEADSET
        phone.stops += VOICE_MUTE
        process()
        party = -120
        begin()
        pass(11_000)
        party = -30
        pass(6_000)
        assertEquals(Known.NO_SOUND, known(TestStep.HEADSET))
        phone.log.clear()
        pass(20_000)
        assertTrue("$${phone.log}", phone.log.isEmpty())
        assertEquals(Known.NOT_TRIED, known(TestStep.MUTE))
        assertEquals(PhoneSilence.NONE, silencer.state)
        assertFalse(finder.report().isHopeless)
        end()
        pass(5_000)
        begin()
        pass(6_000)
        assertTrue(finder.report().isHopeless)
        assertBack()
    }

    @Test fun whereNothingWorksNothingIsTouchedAnyMore() {
        stored = SilenceNotes(build).with(Way.HEADSET, WayNote().failed(Fault.REFUSED)).with(Way.MUTE, WayNote().failed(Fault.NO_SOUND)).encode()
        process()
        begin()
        pass(20_000)
        end()
        pass(10_000)
        assertTrue(phone.log.isEmpty())
        assertTrue(finder.report().isHopeless)
        assertFalse(finder.report().isKnown)
    }

    @Test fun withoutSuchAnOutputTheHeadsetIsNotThere() {
        sco = false
        process()
        begin()
        pass(8_000)
        assertFalse(phone.log.any { it.startsWith("FAKE_HEADSET") })
        assertEquals(Known.NOT_THERE, known(TestStep.HEADSET))
        assertEquals(Known.WORKS, known(TestStep.MUTE))
    }

    @Test fun emergencyCallIsNeverTouched() {
        process()
        phone.emergency = true
        begin()
        pass(10_000)
        assertTrue(phone.log.isEmpty())
        end()
        pass(5_000)
        assertFalse(finder.startTest())

        // It becomes one, or another app's, in the middle.
        phone.emergency = false
        begin()
        pass(2_000)
        assertTrue(phone.on(FAKE_HEADSET))
        phone.emergency = true
        pass(300)
        assertBack()
        assertEquals("nobody's fault", 0, SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults)
    }

    @Test fun callOfAnotherAppIsNeverTouched() {
        process()
        phone.otherApp = true
        begin()
        pass(10_000)
        assertTrue(phone.log.isEmpty())
    }

    @Test fun realHeadsetPluggedInTakesOver() {
        process()
        begin()
        pass(2_000)
        assertTrue(phone.on(FAKE_HEADSET))
        phone.headset = true
        pass(300)
        assertFalse(phone.on(FAKE_HEADSET))
        pass(7_000)
        assertTrue(phone.on(VOICE_MUTE))
        assertEquals(0, SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults)
        end()
        pass(5_000)
        assertEquals(0, phone.now[VOICE_MUTE])
        phone.headset = false
        begin()
        assertEquals("what is known by now", Way.MUTE.methods(mic = false), finder.methods())
    }

    @Test fun secondCallThatRingsChangesNothing() {
        process()
        begin()
        pass(2_000)
        silencer.call(active = false)
        pass(900)
        silencer.call(active = true)
        pass(6_000)
        assertTrue(phone.on(FAKE_HEADSET))
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
    }

    @Test fun onHoldTheSoundIsAwayAndNobodysFault() {
        process()
        begin()
        pass(2_000)
        sound = false
        silencer.release(owner)
        silencer.drop()
        pass(8_000)
        assertBack()
        sound = true
        silencer.hold(owner)
        pass(3_000)
        assertTrue(phone.on(FAKE_HEADSET))
        assertEquals(0, SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults)
    }

    @Test fun callThatEndsInTheMiddleOfATry() {
        process()
        begin()
        pass(1_600)
        assertTrue(phone.on(FAKE_HEADSET))
        end()
        pass(300)
        assertBack()
        assertTrue("it is looked after", finder.busy)
        pass(5_000)
        assertFalse(finder.busy)
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
        assertEquals(0, phone.hard)
    }

    @Test fun callThatEndsWhileItIsFoundOutWhoseFaultItWas() {
        phone.stops += FAKE_HEADSET
        process()
        begin()
        pass(2_600)
        assertFalse(phone.on(FAKE_HEADSET))
        phone.stops.clear()
        end()
        pass(5_000)
        assertTrue(SilenceNotes.decode(stored!!, build).of(Way.HEADSET).faults in 1..4)
        assertBack()
    }

    @Test fun processThatDiesTwiceWithIt() {
        process()
        begin()
        pass(1_600)
        assertTrue(phone.on(FAKE_HEADSET))
        assertEquals(Way.HEADSET, SilenceNotes.decode(stored!!, build).open)
        // The guard puts things back; the next process looks after the rest.
        phone.now[FAKE_HEADSET] = 0
        phone.call = false
        sound = false
        process()
        assertTrue(finder.busy)
        silencer.look()
        pass(5_000)
        assertFalse(finder.busy)
        assertEquals("once may be anything", Known.NOT_TRIED, known(TestStep.HEADSET))
        begin()
        pass(1_600)
        assertTrue(phone.on(FAKE_HEADSET))
        phone.now[FAKE_HEADSET] = 0
        phone.call = false
        process()
        assertEquals(Known.DIED, known(TestStep.HEADSET))
        // After the call it was nobody's fault.
        stored = SilenceNotes(build, open = Way.MUTE, after = true).encode()
        process()
        assertEquals(Known.NOT_TRIED, known(TestStep.MUTE))
    }

    @Test fun outputThatIsNotFreeAfterTheCallIsNeverRiskedAgain() {
        process()
        begin()
        pass(6_500)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        phone.loud = false
        end()
        pass(4_000)
        assertEquals("the tones of the end may last", 0, phone.hard)
        pass(4_000)
        assertEquals(1, phone.hard)
        assertEquals(Known.OUTPUT, known(TestStep.HEADSET))
        pass(5_000)
        assertFalse(finder.busy)
        assertEquals(1, phone.hard)
        begin()
        assertEquals(SilenceMethods.NONE, finder.methods())
    }

    @Test fun outputThatStaysStuckIsTriedSomeTimesOnly() {
        process()
        begin()
        pass(2_000)
        phone.free = false
        phone.hardHelps = false
        end()
        pass(60_000)
        assertEquals(SilenceFinder.HARD_TRIES, phone.hard)
        assertFalse(finder.busy)
    }

    @Test fun phoneThatDoesNotSayIsBelieved() {
        process()
        phone.loud = null
        phone.free = null
        begin()
        pass(6_500)
        end()
        pass(6_000)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        assertFalse(finder.busy)
    }

    @Test fun theNextCallIsNotDisturbedByLookingAfterTheLast() {
        process()
        begin()
        pass(2_000)
        phone.loud = false
        end()
        pass(1_000)
        begin()
        pass(10_000)
        assertEquals(0, phone.hard)
        end()
        pass(9_000)
        assertEquals(1, phone.hard)
    }

    @Test fun rememberedAnswersEndWithTheVersionOfTheSystem() {
        process()
        begin()
        pass(6_500)
        end()
        pass(5_000)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        build = "brand/pixel:18/XYZ/2:user"
        process()
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
        assertEquals(SilenceMethods.NONE, finder.methods())
    }

    @Test fun forgottenByTheUser() {
        stored = SilenceNotes(build).with(Way.HEADSET, WayNote().failed(Fault.REFUSED)).encode()
        process()
        assertEquals(Known.REFUSED, known(TestStep.HEADSET))
        finder.forget()
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
        process()
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
    }

    // --- The microphone

    @Test fun microphoneIsMutedOnlyWhereTheVoiceIsSeenToGoOn() {
        sco = false
        phone.showsUplink = true
        process()
        begin()
        pass(40_000)
        assertEquals(Mic.REACHES, finder.report().mic)
        assertEquals(PhoneSilence(mic = true, ear = true), silencer.state)
        assertEquals("looked at once", 1, phone.opened)
        assertEquals(null, phone.uplink)
        end()
        pass(5_000)
        assertBack()
        begin()
        step()
        assertTrue(phone.on(MIC_MUTE))
    }

    @Test fun microphoneWhoseMuteEndsTheVoice() {
        sco = false
        phone.showsUplink = true
        phone.hidesVoice += MIC_MUTE
        process()
        begin()
        var muted = 0L
        repeat(400) {
            step()
            if (phone.on(MIC_MUTE)) muted += 100
        }
        assertEquals(Mic.STOPS, finder.report().mic)
        assertTrue("$muted", muted in 100..3_000)
        assertFalse(phone.on(MIC_MUTE))
        assertTrue(phone.on(VOICE_MUTE))
        assertEquals(Known.WORKS, known(TestStep.MUTE))
    }

    @Test fun phoneThatDoesNotShowWhatItSends() {
        sco = false
        process()
        begin()
        pass(10_000)
        assertEquals(Mic.NOT_SEEN, finder.report().mic)
        assertFalse(phone.log.any { it.startsWith("MIC_MUTE") })
    }

    @Test fun lookingThatDisturbsTheCallIsNotDoneAgain() {
        sco = false
        phone.uplinkHarms = true
        process()
        begin()
        pass(10_000)
        assertEquals(Mic.HARMFUL, finder.report().mic)
        assertEquals("not the way's fault", Known.WORKS, known(TestStep.MUTE))
        assertTrue(phone.on(VOICE_MUTE))
        assertEquals(1, phone.opened)
    }

    // --- The test by the user

    @Test fun testOfEveryWay() {
        phone.zeros += VOICE_MUTE
        process()
        assertFalse("no call", finder.startTest())
        begin()
        pass(1_000)
        assertTrue(finder.startTest())
        assertFalse("once at a time", finder.startTest())
        assertEquals(TestState.RUNNING, finder.report().test)
        assertEquals(TestStep.PLAIN, finder.report().step)
        assertTrue(finder.report().leftMs in 15_000..30_000)
        step()
        assertFalse(phone.on(FAKE_HEADSET))
        val from = now
        while (finder.report().test == TestState.RUNNING) step()
        assertTrue("${now - from}", now - from in 10_000..30_000)
        val r = finder.report()
        assertEquals(TestState.DONE, r.test)
        assertEquals(mapOf(TestStep.PLAIN to TestOutcome.WORKS, TestStep.HEADSET to TestOutcome.WORKS, TestStep.MUTE to TestOutcome.NO_SOUND), r.results.mapValues { it.value.outcome })
        assertEquals(Known.WORKS, r.ways[TestStep.HEADSET])
        assertEquals(Known.NO_SOUND, r.ways[TestStep.MUTE])
        pass(3_000)
        assertTrue("and the call goes on with what works", phone.on(FAKE_HEADSET))
        assertFalse(phone.on(VOICE_MUTE))
        end()
        pass(6_000)
        assertBack()
    }

    @Test fun testThatIsCancelledPutsEverythingBack() {
        process()
        begin()
        pass(1_000)
        finder.startTest()
        pass(8_000)
        assertTrue(phone.on(FAKE_HEADSET))
        finder.stopTest()
        pass(200)
        assertFalse(phone.on(FAKE_HEADSET))
        assertEquals(TestState.STOPPED, finder.report().test)
        assertEquals(Known.NOT_TRIED, known(TestStep.MUTE))
        end()
        pass(6_000)
        assertBack()
    }

    @Test fun testEndsWithTheCall() {
        process()
        begin()
        pass(1_000)
        finder.startTest()
        pass(7_000)
        end()
        pass(300)
        assertEquals(TestState.CALL_ENDED, finder.report().test)
        assertBack()
        pass(6_000)
        assertFalse(finder.busy)
    }

    @Test fun testThatNobodySpeaksInSaysNothing() {
        party = -120
        process()
        begin()
        pass(1_000)
        finder.startTest()
        while (finder.report().test == TestState.RUNNING) step()
        assertTrue(finder.report().results.values.all { it.outcome == TestOutcome.UNCLEAR })
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
    }

    @Test fun testWithTheMicrophone() {
        sco = false
        phone.showsUplink = true
        process()
        begin()
        pass(1_000)
        finder.startTest()
        while (finder.report().test == TestState.RUNNING) step()
        val r = finder.report()
        assertEquals(TestOutcome.WORKS, r.results[TestStep.MUTE]?.outcome)
        if (TestStep.MIC in r.results) assertEquals(Mic.REACHES, r.mic) // the voice of the test may not be found in 5 s
        assertEquals(null, phone.uplink)
    }

    @Test fun whatTheUserHeardCounts() {
        process()
        begin()
        pass(6_500)
        assertEquals(Known.WORKS, known(TestStep.HEADSET))
        finder.listened(TestStep.HEADSET, silent = false)
        assertEquals(Known.AUDIBLE, known(TestStep.HEADSET))
        finder.listened(TestStep.HEADSET, silent = true)
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
        end()
        pass(5_000)
        begin()
        pass(6_500)
        assertEquals(Known.HEARD_SILENT, known(TestStep.HEADSET))
    }

    // --- The phone that people listened to

    @Test fun theConfirmedModelIsSilencedAsItIsWritten() {
        model = "SM-A546E"
        phone.zeros += FAKE_HEADSET // nothing of it is judged
        phone.loud = false
        process()
        assertEquals(SilenceMethods.TESTED, finder.methods())
        begin()
        step()
        assertTrue(phone.on(MIC_MUTE) && phone.on(FAKE_HEADSET))
        assertFalse(phone.on(VOICE_MUTE))
        pass(30_000)
        assertTrue(phone.on(MIC_MUTE) && phone.on(FAKE_HEADSET))
        assertFalse(finder.judging)
        end()
        pass(500)
        assertBack()
        pass(10_000)
        assertFalse(finder.busy)
        assertEquals(0, phone.hard)
        assertEquals("nothing is kept about it", null, stored)
        assertEquals(0, phone.opened)
        assertTrue(finder.report().confirmed)
    }

    @Test fun theTestOnTheConfirmedModelChangesNothing() {
        model = "SM-A546E"
        phone.zeros += VOICE_MUTE
        process()
        begin()
        pass(1_000)
        finder.startTest()
        step()
        assertFalse("first as it is", phone.on(MIC_MUTE) || phone.on(FAKE_HEADSET))
        while (finder.report().test == TestState.RUNNING) step()
        step()
        assertEquals(TestOutcome.NO_SOUND, finder.report().results[TestStep.MUTE]?.outcome)
        assertTrue(phone.on(MIC_MUTE) && phone.on(FAKE_HEADSET))
        finder.listened(TestStep.HEADSET, silent = false)
        assertEquals(SilenceMethods.TESTED, finder.methods())
        end()
        pass(500)
        assertBack()
        assertEquals(null, stored)
    }

    @Test fun withoutAGuardNothingIsChanged() {
        guardFails = true
        process()
        begin()
        pass(10_000)
        assertBack()
        assertTrue(phone.log.isEmpty())
        assertEquals(Known.NOT_TRIED, known(TestStep.HEADSET))
    }
}
