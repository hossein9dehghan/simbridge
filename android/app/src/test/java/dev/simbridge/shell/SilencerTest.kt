package dev.simbridge.shell

import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.shell.Setting.FAKE_HEADSET
import dev.simbridge.shell.Setting.MIC_MUTE
import dev.simbridge.shell.Setting.VOICE_MUTE
import dev.simbridge.shell.Setting.VOICE_VOLUME
import dev.simbridge.shell.Setting.VOICE_VOLUME_EARPIECE
import dev.simbridge.shell.Setting.VOICE_VOLUME_HEADSET
import dev.simbridge.shell.Setting.VOICE_VOLUME_SPEAKER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SilencerTest {
    /** Settings as on a phone; [log] has every write. */
    private class FakePhone : SilencePhone {
        val now = linkedMapOf(MIC_MUTE to 0, VOICE_MUTE to 0, VOICE_VOLUME to 5, FAKE_HEADSET to 0)
        val refuses = HashSet<Setting>()
        val unreadable = HashSet<Setting>()
        val log = ArrayList<String>()
        var call = true
        var via = 1

        /** With volumes of single devices: the lowest of each, and the one in use. */
        var lowest = emptyMap<Setting, Int>()
        var used = VOICE_VOLUME_EARPIECE

        /** What volumes read as while the call is mute, if not as they are. */
        var readsWhenMute: Int? = null

        var least = 0
        var warmed = 0
        var onWrite: (Setting) -> Unit = {}

        /** The loudest that could be heard since. */
        var heard = 0
        override fun lowestVolumes() = lowest

        private fun listen() {
            if (lowest.isNotEmpty() && now[VOICE_MUTE] == 0) heard = maxOf(heard, now.getValue(used))
        }

        override fun inCall() = call
        override fun read(setting: Setting) = when {
            setting in unreadable -> null
            setting in Setting.DEVICE_VOLUMES && now[VOICE_MUTE] == 1 -> readsWhenMute ?: now[setting]
            else -> now[setting]
        }
        override fun write(setting: Setting, value: Int): Boolean {
            log += "$setting=$value"
            if (setting in refuses) return false
            set(setting, if (setting in Setting.DEVICE_VOLUMES) maxOf(value, least) else value)
            onWrite(setting)
            return read(setting) == value
        }

        /** As Android does it: the volume of the device in use makes or ends the mute. */
        fun set(setting: Setting, value: Int) {
            now[setting] = value
            if (setting == used) now[VOICE_MUTE] = if (value == 0) 1 else 0
            if (setting == VOICE_MUTE || setting == used) hardware = if (now[VOICE_MUTE] == 1) 0 else lowest[used]?.let { now[used] } ?: now[VOICE_VOLUME] ?: 0
            if (setting == used) blips += now.getValue(used)
            listen()
        }

        /** With each volume that ended a mute: how loud that was. */
        val blips = ArrayList<Int>()

        /** As the test phone at 16:47:14: nothing that can be read changes. */
        fun resend() {
            hardware = now.getValue(used)
            heard = maxOf(heard, hardware)
        }

        /** What the capture, which comes after the volume, hears of speech. */
        fun level() = if (hardware == 0) -45 else if (hardware <= 1) -27 else -9

        /** The call takes another way, and its volume is applied without the mute for a moment. */
        fun route(to: Setting) {
            used = to
            via = to.ordinal
            heard = maxOf(heard, now.getValue(to))
        }

        override fun warm() {
            warmed++
        }

        override fun minVoiceVolume() = 0
        override fun renew(setting: Setting, sure: Boolean, between: () -> Unit) {
            log += "$setting again"
            if (setting != VOICE_MUTE) return
            if (lowest.isNotEmpty()) heard = maxOf(heard, now.getValue(used))
            val was = now.getValue(VOICE_MUTE)
            now[VOICE_MUTE] = 0
            between()
            now[VOICE_MUTE] = was
            hardware = 0
        }

        /** What the hardware plays the call with; the phone may send it again without a word. */
        var hardware = 7
        var audioMode = 2
        var may = true
        override fun mode() = audioMode
        override fun inUse() = used.takeIf { it in lowest }
        override fun mayTake() = may

        override fun route() = via
    }

    private inner class FakeGuard : SilenceGuard {
        val kept = LinkedHashMap<Setting, Pair<Int, Int>>()
        val values = HashMap<Setting, Int?>()
        val unread = HashSet<Setting>()
        var batches = 0
        var dead = false
        var finished = false
        var heres = 0

        private fun check() {
            if (dead || finished) throw IOException("gone")
        }

        override fun keep(setting: Setting, original: Int, value: Int?) {
            check()
            if (value != null && setting !in kept) assertTrue("kept before it is changed", phone.read(setting) == original)
            if (value == null) unread += setting
            values[setting] = value
            kept.putIfAbsent(setting, original to (value ?: -1))
        }

        override fun keepAll(all: List<Change>) {
            if (all.isNotEmpty()) batches++
            super.keepAll(all)
        }

        override fun clear(setting: Setting) {
            check()
            kept.remove(setting)
        }

        override fun here() {
            check()
            heres++
        }

        override fun finish(): Boolean {
            finished = true
            return true
        }
    }

    private val phone = FakePhone()
    private val guards = ArrayList<FakeGuard>()
    private var guardFails = false
    private var now = 0L
    private val before = phone.now.toMap()

    /** Volumes of single devices, lowest 1 (or 0). */
    private fun devices(lowest: Int = 1): Map<Setting, Int> {
        phone.now += mapOf(VOICE_VOLUME_EARPIECE to 7, VOICE_VOLUME_SPEAKER to 13, VOICE_VOLUME_HEADSET to 9)
        phone.lowest = phone.now.keys.filter { it in Setting.DEVICE_VOLUMES }.associateWith { lowest }
        return phone.now.toMap()
    }

    private fun silencer(mic: List<Setting> = listOf(MIC_MUTE), ear: List<Setting> = listOf(VOICE_MUTE)) = Silencer(
        { SilenceMethods(mic, ear) }, phone,
        { if (guardFails) throw IOException("no guard") else FakeGuard().also { guards += it } },
        { now }, {}, ownThread = false,
    )

    private fun Silencer.pass(ms: Long): Boolean {
        var more = true
        repeat((ms / Silencer.STEP_MS).toInt()) {
            now += Silencer.STEP_MS
            more = step()
        }
        return more
    }

    private fun assertRestored(why: String = "") {
        assertEquals(why, before, phone.now)
        assertTrue(why, guards.all { it.kept.isEmpty() })
    }

    @Test fun silencesWhileHeldAndPutsBack() {
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
        assertEquals(1, phone.now[VOICE_MUTE])
        assertEquals(mapOf(MIC_MUTE to (0 to 1), VOICE_MUTE to (0 to 1)), guards.single().kept)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        s.pass(60_000)
        assertEquals("nothing is written twice", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log)
        assertTrue("the guard hears of us", guards.single().heres in 15..25)
        s.release("run")
        s.pass(100)
        assertRestored()
        assertEquals(PhoneSilence.NONE, s.state)
        assertFalse("and it ends", s.pass(11_000))
        assertTrue(guards.single().finished)
    }

    @Test fun nothingHappensWithoutAMethodOutsideACallOrWithoutAGuard() {
        val none = Silencer({ SilenceMethods.NONE }, phone, { error("no guard") }, { now }, {}, ownThread = false)
        none.hold("run")
        assertFalse(none.pass(1_000))
        phone.call = false
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        assertTrue(guards.isEmpty())
        phone.call = true
        guardFails = true
        s.pass(60_000)
        assertTrue(phone.log.isEmpty())
        assertEquals(PhoneSilence.NONE, s.state)
    }

    @Test fun theGuardIsTriedAFewTimesInACallAndAgainInTheNext() {
        val s = silencer()
        guardFails = true
        s.hold("run")
        s.pass(60_000)
        guardFails = false
        s.pass(60_000)
        assertTrue("enough was tried", guards.isEmpty())
        phone.call = false
        s.pass(100)
        phone.call = true
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
    }

    @Test fun theFirstMethodThatThePhoneAcceptsIsUsed() {
        phone.refuses += VOICE_MUTE
        phone.unreadable += MIC_MUTE
        val s = silencer(mic = listOf(MIC_MUTE, FAKE_HEADSET), ear = listOf(VOICE_MUTE, VOICE_VOLUME, FAKE_HEADSET))
        s.hold("run")
        s.pass(100)
        assertEquals(1, phone.now[FAKE_HEADSET])
        assertEquals(0, phone.now[VOICE_VOLUME])
        assertEquals(0, phone.now[VOICE_MUTE])
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        phone.refuses.clear()
        s.release("run")
        s.pass(100)
        assertRestored()
    }

    @Test fun oneMethodForBoth() {
        val s = silencer(mic = listOf(FAKE_HEADSET), ear = listOf(FAKE_HEADSET, VOICE_MUTE))
        s.hold("run")
        s.pass(100)
        assertEquals(listOf("FAKE_HEADSET=1"), phone.log)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
    }

    @Test fun whatDoesNotWorkIsNotClaimed() {
        phone.refuses += MIC_MUTE
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertEquals(PhoneSilence(ear = true), s.state)
    }

    @Test fun whatWasAlreadySilentIsNotOursToEnd() {
        phone.now[MIC_MUTE] = 1
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertTrue(s.state.mic)
        assertFalse(MIC_MUTE in guards.single().kept)
        s.release("run")
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
    }

    @Test fun whatIsPressedOnThePhoneDoesNotEndIt() {
        val acts = listOf<Pair<String, () -> Unit>>(
            "unmutes" to { phone.now[MIC_MUTE] = 0 },
            "turns the sound on" to { phone.now[VOICE_MUTE] = 0 },
            "both" to { phone.now[MIC_MUTE] = 0; phone.now[VOICE_MUTE] = 0 },
            "turns the volume up" to { phone.now[VOICE_VOLUME] = 7 },
            "speaker, which unmutes" to { phone.via = 5; phone.now[VOICE_MUTE] = 0; phone.now[MIC_MUTE] = 0 },
            "another earphone" to { phone.via = 7 },
        )
        for ((what, act) in acts) {
            before.forEach { (s, v) -> phone.now[s] = v }
            phone.via = 1
            guards.clear()
            val s = silencer()
            s.hold("run")
            s.pass(5_000)
            repeat(3) {
                act()
                s.pass(100)
                assertEquals("$what: at the next step", 1, phone.now[MIC_MUTE])
                assertEquals(what, 1, phone.now[VOICE_MUTE])
                assertEquals(what, PhoneSilence(mic = true, ear = true), s.state)
                s.pass(5_000)
            }
            s.release("run")
            s.pass(100)
            assertEquals(what, 0, phone.now[MIC_MUTE])
            assertEquals(what, 0, phone.now[VOICE_MUTE])
            assertTrue(what, guards.single().kept.isEmpty())
            if (what == "turns the volume up") assertEquals("what we do not hold is left alone", 7, phone.now[VOICE_VOLUME])
        }
    }

    /** Some phones forget a mute when the sound takes another way, and go on claiming it. */
    @Test fun anotherWayOfTheSoundIsSilencedAgain() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.log.clear()
        phone.via = 5
        s.pass(300)
        assertEquals("at once", listOf("MIC_MUTE again", "VOICE_MUTE again"), phone.log)
        s.pass(200)
        assertEquals("and when the phone is done", 4, phone.log.size)
        s.pass(10_000)
        assertEquals("and once more; after that not, because it can be heard here", 6, phone.log.size)
    }

    @Test fun onlyWhoDoesNotGiveInWins() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        repeat(Silencer.FIGHT) {
            phone.now[VOICE_MUTE] = 0
            s.pass(500)
            assertTrue("change ${it + 1}", s.state.ear)
        }
        phone.now[VOICE_MUTE] = 0
        s.pass(100)
        assertEquals(PhoneSilence(takenBack = true), s.state)
        assertEquals(0, phone.now[VOICE_MUTE])
        assertEquals("the rest goes back too", 0, phone.now[MIC_MUTE])
        assertTrue(guards.single().kept.isEmpty())
        // Not again in this call, also when the sound takes another way.
        phone.log.clear()
        s.release("run")
        s.hold("run 2")
        s.pass(30_000)
        s.prepare()
        s.pass(1_000)
        assertTrue(phone.log.isEmpty())
        phone.call = false
        s.pass(100)
        phone.call = true
        s.pass(100)
        assertTrue("the next call", s.state.mic && s.state.ear)
    }

    @Test fun manyChangesInALongCallAreNotAFight() {
        val s = silencer()
        s.hold("run")
        repeat(100) {
            s.pass(1_100)
            phone.now[MIC_MUTE] = 0
            s.pass(100)
            assertTrue("change $it", s.state.mic && phone.now[MIC_MUTE] == 1)
        }
    }

    @Test fun aPhoneThatRefusesIsGivenUpToo() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.refuses += MIC_MUTE
        phone.now[MIC_MUTE] = 0
        s.pass(1_500)
        assertEquals(PhoneSilence(takenBack = true), s.state)
        assertEquals(0, phone.now[VOICE_MUTE])
    }

    @Test fun whoEndsAMuteOfTheirOwnGetsThatBackInTheEnd() {
        phone.now[MIC_MUTE] = 1
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.now[MIC_MUTE] = 0
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
        assertEquals("also if we die now", 0 to 1, guards.single().kept[MIC_MUTE])
        s.release("run")
        s.pass(100)
        assertEquals(0, phone.now[MIC_MUTE])
    }

    @Test fun aVolumeThatIsHeldIsPutBackToo() {
        val s = silencer(ear = listOf(VOICE_VOLUME))
        s.hold("run")
        s.pass(3_000)
        phone.now[VOICE_VOLUME] = 2
        s.pass(100)
        assertEquals(0, phone.now[VOICE_VOLUME])
        s.release("run")
        s.pass(100)
        assertRestored()
    }

    @Test fun preparedItBeginsAtOnce() {
        phone.call = false
        val s = silencer()
        s.prepare()
        s.pass(100)
        assertEquals("the second process is there", 1, guards.size)
        assertTrue("and nothing else", phone.log.isEmpty() && guards.single().kept.isEmpty())
        s.pass(20_000)
        assertTrue("it hears of us", guards.single().heres in 5..8)
        assertFalse(guards.single().finished)
        phone.call = true
        s.hold("run")
        s.pass(100)
        assertTrue(s.state.mic)
        assertEquals("the same one", 1, guards.size)
        phone.call = false
        s.pass(100)
        assertRestored()
        assertTrue(guards.single().finished)
        s.release("run")
        assertFalse(s.pass(100))
    }

    @Test fun aCallThatIsNotCarriedCostsNothingLater() {
        phone.call = false
        val s = silencer()
        s.prepare()
        assertTrue(s.pass(Silencer.PREPARED_MS - 200))
        assertFalse(s.pass(400))
        assertTrue(guards.single().finished)
        s.prepare()
        s.pass(1_000)
        phone.call = true // answered on the phone
        s.pass(5_000)
        assertFalse(guards[1].finished)
        phone.call = false
        assertFalse("its end is the end of it", s.pass(200))
        assertTrue(guards[1].finished && phone.log.isEmpty())
    }

    @Test fun aGuardThatDoesNotStartInTimeIsTriedByTheCall() {
        phone.call = false
        guardFails = true
        val s = silencer()
        s.prepare()
        s.pass(5_000)
        assertFalse("not again and again", s.pass(100))
        guardFails = false
        phone.call = true
        s.hold("run")
        s.pass(1_100)
        assertTrue(s.state.mic)
        val none = Silencer({ SilenceMethods.NONE }, phone, { error("no guard") }, { now }, {}, ownThread = false)
        none.prepare()
        assertFalse(none.pass(1_000))
    }

    @Test fun aChangeAtTheVeryEndIsNotOverwrittenEither() {
        val s = silencer(ear = listOf(VOICE_VOLUME))
        s.hold("run")
        s.pass(3_000)
        phone.now[VOICE_VOLUME] = 2
        s.release("run")
        s.pass(100)
        assertEquals(2, phone.now[VOICE_VOLUME])
        assertEquals(0, phone.now[MIC_MUTE])
        assertTrue(guards.single().kept.isEmpty())
    }

    @Test fun theEndOfTheCallPutsBack() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.call = false
        s.pass(100)
        assertRestored()
        assertTrue(guards.single().finished)
    }

    @Test fun anotherWayOfTheSoundUsesTheSameGuard() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        s.release("run")
        s.hold("run 2")
        s.release("run") // late news of the first
        s.pass(1_000)
        assertEquals("no gap at all", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log)
        s.release("run 2")
        s.pass(2_000)
        assertRestored()
        s.hold("run 3")
        s.pass(100)
        assertTrue(s.state.mic)
        assertEquals(1, guards.size)
    }

    @Test fun withoutItsGuardNothingStaysChanged() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        guards.single().dead = true
        s.pass(5_000)
        assertEquals("with a new guard", 2, guards.size)
        assertTrue(s.state.mic && s.state.ear)
        assertEquals(mapOf(MIC_MUTE to (0 to 1), VOICE_MUTE to (0 to 1)), guards[1].kept)
        guards[1].dead = true
        guardFails = true
        s.pass(5_000)
        assertEquals(before, phone.now)
        assertEquals(PhoneSilence.NONE, s.state)
    }

    @Test fun whatCannotBePutBackIsLeftToTheGuard() {
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.refuses += VOICE_MUTE
        s.release("run")
        s.pass(100)
        assertEquals(0, phone.now[MIC_MUTE])
        assertTrue(guards.single().finished)
        assertEquals(setOf(VOICE_MUTE), guards.single().kept.keys)
    }

    @Test fun withItsOwnThread() {
        val s = Silencer({ SilenceMethods(listOf(MIC_MUTE), emptyList()) }, phone, { FakeGuard().also { guards += it } })
        s.hold("run")
        eventually { s.state.mic }
        s.release("run")
        eventually { phone.now[MIC_MUTE] == 0 && s.state == PhoneSilence.NONE }
    }

    private fun eventually(condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    // --- The volume of every device ---

    @Test fun everyDeviceIsAtItsLowestAfterTheMuteAndBackBeforeItEnds() {
        for (lowest in listOf(1, 0)) {
            val before = devices(lowest)
            phone.log.clear()
            guards.clear()
            phone.heard = 0
            val s = silencer()
            s.hold("run")
            s.pass(100)
            assertEquals(PhoneSilence(mic = true, ear = true), s.state)
            assertTrue(phone.lowest.keys.all { phone.now[it] == lowest } && phone.now[VOICE_MUTE] == 1)
            assertEquals(before.filterKeys { it in phone.lowest || it == VOICE_MUTE || it == MIC_MUTE }, guards.single().kept.mapValues { it.value.first })
            assertEquals("nothing but the lowest was heard", lowest, phone.heard)
            phone.heard = 0
            assertEquals("the device in use first", "VOICE_VOLUME_EARPIECE=$lowest", phone.log.first())
            assertTrue("the mutes last", phone.log.takeLast(2).all { "MUTE" in it })
            phone.log.clear()
            s.pass(30_000)
            assertTrue("no volume is written again", phone.log.none { it.startsWith("VOICE_VOLUME") || "=" in it })
            assertEquals("the mute is made again every 2 s", 15, phone.log.count { it == "VOICE_MUTE again" })
            assertEquals("at the lowest", lowest, phone.heard)
            s.release("run")
            s.pass(100)
            assertEquals("lowest $lowest", before, phone.now.toMap())
            assertTrue(guards.single().kept.isEmpty())
            val unmuted = phone.log.indexOf("VOICE_MUTE=0")
            assertTrue("volumes while it is still mute", unmuted < 0 || unmuted > phone.log.indexOfLast { it.startsWith("VOICE_VOLUME_") })
            assertEquals("the one in use last, because it ends the mute", "VOICE_VOLUME_EARPIECE=7", phone.log.last { it.startsWith("VOICE_VOLUME_") })
        }
    }

    @Test fun neitherAnotherWayNorTheMuteMadeAgainCanBeHeard() {
        devices()
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.heard = 0
        for (way in listOf(VOICE_VOLUME_SPEAKER, VOICE_VOLUME_EARPIECE, VOICE_VOLUME_HEADSET, VOICE_VOLUME_SPEAKER, VOICE_VOLUME_EARPIECE)) {
            phone.route(way)
            s.pass(1_500)
            assertEquals(1, phone.now[VOICE_MUTE])
        }
        assertTrue("the mute is still made again", "VOICE_MUTE again" in phone.log)
        assertEquals(1, phone.heard)
    }

    @Test fun aVolumeKeyIsPutBackAndTheMuteStays() {
        devices()
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.heard = 0
        phone.set(VOICE_VOLUME_EARPIECE, 2) // which ends the mute
        s.pass(100)
        assertEquals(1, phone.now[VOICE_VOLUME_EARPIECE])
        assertEquals(1, phone.now[VOICE_MUTE])
        phone.log.clear()
        phone.now[VOICE_VOLUME_SPEAKER] = 5 // not in use: the mute stays, and is made sure of
        s.pass(100)
        assertEquals(listOf("VOICE_VOLUME_SPEAKER=1", "MIC_MUTE again", "VOICE_MUTE again"), phone.log)
        // A finger that stays on the key.
        repeat(30) {
            phone.set(VOICE_VOLUME_EARPIECE, 2)
            s.pass(100)
            assertTrue("after ${it * 100} ms", s.state.ear && phone.now[VOICE_MUTE] == 1)
        }
        assertTrue("one step of the key, not more", phone.heard <= 2)
        s.release("run")
        s.pass(100)
        assertEquals(7, phone.now[VOICE_VOLUME_EARPIECE])
    }

    @Test fun whoHoldsTheKeyForLongGetsThePhone() {
        val before = devices()
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        repeat(70) {
            phone.set(VOICE_VOLUME_EARPIECE, 4)
            s.pass(100)
        }
        assertEquals(PhoneSilence(takenBack = true), s.state)
        assertEquals("what he chose", 4, phone.now[VOICE_VOLUME_EARPIECE])
        assertEquals(before[VOICE_VOLUME_SPEAKER], phone.now[VOICE_VOLUME_SPEAKER])
        assertEquals(0, phone.now[VOICE_MUTE])
        assertTrue(guards.single().kept.isEmpty())
    }

    @Test fun aMuteOfTheUsersStaysInTheEnd() {
        for (lowest in listOf(1, 0)) {
            phone.now[VOICE_MUTE] = 0
            val volumes = devices(lowest)
            phone.now[VOICE_MUTE] = 1
            guards.clear()
            val s = silencer()
            s.hold("run")
            s.pass(1_000)
            assertTrue(s.state.ear && phone.now[VOICE_MUTE] == 1)
            assertFalse(VOICE_MUTE in guards.single().kept)
            s.release("run")
            s.pass(100)
            assertEquals(1, phone.now[VOICE_MUTE])
            assertEquals(volumes[VOICE_VOLUME_EARPIECE], phone.now[VOICE_VOLUME_EARPIECE])
        }
    }

    @Test fun aVolumeThatTheUserChangedToSomethingElseIsHis() {
        devices()
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.now[VOICE_VOLUME_SPEAKER] = 4
        s.release("run")
        s.pass(100)
        assertEquals(4, phone.now[VOICE_VOLUME_SPEAKER])
        assertEquals(7, phone.now[VOICE_VOLUME_EARPIECE])
        assertTrue(guards.single().kept.isEmpty())
    }

    @Test fun aPhoneThatDoesNotLetUsIsOnlyMuted() {
        val before = devices()
        phone.refuses += Setting.DEVICE_VOLUMES
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        assertEquals("the mutes last", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log.takeLast(2))
        assertEquals("one try of each", 3, phone.log.count { it.startsWith("VOICE_VOLUME_") && it.endsWith("=1") })
        assertEquals(setOf(MIC_MUTE, VOICE_MUTE), guards.single().kept.keys)
        s.release("run")
        s.pass(100)
        assertEquals(before, phone.now.toMap())
        phone.log.clear()
        s.hold("next")
        s.pass(100)
        assertEquals("and none in the next call", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log)
    }

    /** The test phone refuses the earpiece's, and takes the others'. */
    @Test fun oneThatIsRefusedDoesNotKeepTheOthersFromIt() {
        val before = devices()
        phone.refuses += VOICE_VOLUME_EARPIECE
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertEquals(1, phone.now[VOICE_VOLUME_SPEAKER])
        assertEquals(1, phone.now[VOICE_VOLUME_HEADSET])
        assertEquals(7, phone.now[VOICE_VOLUME_EARPIECE])
        assertEquals(1, phone.now[VOICE_MUTE])
        assertFalse(VOICE_VOLUME_EARPIECE in guards.single().kept)
        s.release("run")
        s.pass(100)
        assertEquals(before, phone.now.toMap())
    }

    @Test fun asLowAsItGoesIsLowEnough() {
        val before = devices()
        phone.least = 2
        val s = silencer()
        repeat(2) {
            phone.log.clear()
            s.hold("run")
            s.pass(100)
            assertTrue(s.state.ear && phone.now[VOICE_MUTE] == 1)
            assertEquals(2, phone.now[VOICE_VOLUME_EARPIECE])
            assertEquals(2, guards.single().values[VOICE_VOLUME_EARPIECE])
            assertEquals("asked for what it takes the second time", it == 0, "VOICE_VOLUME_EARPIECE=1" in phone.log)
            s.release("run")
            s.pass(100)
            assertEquals(before, phone.now.toMap())
        }
    }

    /** Opening capture and injection may undo what was silenced before. */
    @Test fun whatWasOpenedAfterwardsIsSilencedAgainOnce() {
        val s = silencer()
        val run = Any()
        s.hold(run)
        s.pass(100)
        s.opened(Any())
        s.pass(1_000)
        assertEquals("somebody else's news", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log)
        s.opened(run)
        s.pass(2_000)
        assertEquals(listOf("MIC_MUTE=1", "VOICE_MUTE=1") + List(3) { listOf("MIC_MUTE again", "VOICE_MUTE again") }.flatten(), phone.log)
        // Before it began there is nothing to do again.
        s.release(run)
        s.pass(100)
        phone.log.clear()
        s.hold(run)
        s.opened(run)
        s.pass(1_000)
        assertEquals(listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log)
    }

    @Test fun theGuardIsToldOnceBeforeTheMutes() {
        devices()
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertEquals(1, guards.single().batches)
        assertTrue("slow things while nobody speaks yet", phone.warmed == 0)
        phone.call = false
        s.release("run")
        s.pass(20_000)
        s.prepare()
        s.pass(100)
        assertEquals(1, phone.warmed)
    }

    @Test fun aMuteThatTheVolumesEndedForGoodTakesThemWithIt() {
        val before = devices()
        val s = silencer()
        phone.onWrite = { if (it == VOICE_VOLUME_EARPIECE) phone.refuses += VOICE_MUTE }
        s.hold("run")
        s.pass(100)
        phone.onWrite = {}
        phone.refuses.clear()
        s.release("run")
        s.pass(5_000)
        assertEquals(before, phone.now.toMap())
    }

    @Test fun withoutTheMuteNoVolumeStaysLow() {
        val before = devices()
        phone.refuses += VOICE_MUTE
        val s = silencer(ear = listOf(VOICE_MUTE))
        s.hold("run")
        s.pass(100)
        assertEquals(PhoneSilence(mic = true), s.state)
        assertTrue(phone.lowest.keys.all { phone.now[it] == before[it] })
        assertEquals(setOf(MIC_MUTE), guards.single().kept.keys)
        val other = silencer(ear = listOf(VOICE_VOLUME))
        phone.log.clear()
        other.hold("run")
        other.pass(100)
        assertFalse("only with the mute and the headset", phone.log.any { it.startsWith("VOICE_VOLUME_") })
    }

    /** Where the call leaves the headset for a moment, everything is at its lowest; afterwards the headset is always taken away. */
    @Test fun theHeadset() {
        val before = devices()
        val s = silencer(ear = listOf(FAKE_HEADSET, VOICE_MUTE))
        s.hold("run")
        s.pass(100)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        assertEquals(1, phone.now[FAKE_HEADSET])
        assertEquals("not needed", 0, phone.now[VOICE_MUTE])
        assertTrue(phone.lowest.all { (setting, value) -> phone.now[setting] == value })
        assertTrue("before the headset", phone.log.indexOf("FAKE_HEADSET=1") > phone.log.indexOfLast { it.startsWith("VOICE_VOLUME_") })
        // Speaker is pressed on the phone.
        phone.now[FAKE_HEADSET] = 0
        s.pass(100)
        assertEquals(1, phone.now[FAKE_HEADSET])
        // It is pressed, and the call ends before the next look.
        phone.now[FAKE_HEADSET] = 0
        phone.log.clear()
        s.release("run")
        phone.call = false
        s.pass(100)
        assertTrue("$phone.log", "FAKE_HEADSET=0" in phone.log)
        assertTrue(phone.lowest.keys.all { phone.now[it] == before[it] })
    }

    /** A headset of the user, or another Android: the mute as before. */
    @Test fun withoutTheHeadsetTheMute() {
        phone.refuses += FAKE_HEADSET
        val s = silencer(ear = listOf(FAKE_HEADSET, VOICE_MUTE))
        s.hold("run")
        s.pass(100)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        assertEquals(1, phone.now[VOICE_MUTE])
        assertTrue(phone.lowest.all { (setting, value) -> phone.now[setting] == value })
    }

    /** If a phone tells another number while the call is mute, that is nobody's change, and nothing to fight about. */
    @Test fun volumesThatCannotBeReadUnderTheMute() {
        val before = devices()
        phone.readsWhenMute = 0
        val s = silencer()
        s.hold("run")
        s.pass(100)
        assertTrue(s.state.ear)
        assertEquals("put back whatever they read", phone.lowest.keys, guards.single().unread)
        phone.log.clear()
        s.pass(30_000)
        assertTrue(phone.log.all { it.endsWith(" again") })
        s.release("run")
        s.pass(100)
        assertEquals(before, phone.now.toMap())
        assertTrue(guards.single().kept.isEmpty())
    }

    @Test fun withoutItsGuardTheVolumesGoBackToo() {
        val before = devices()
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        guards.single().dead = true
        guardFails = true
        s.pass(5_000)
        assertEquals(before, phone.now.toMap())
    }

    @Test fun theTextOfAMeasuringEvening() {
        assertEquals(SilenceMethods(listOf(MIC_MUTE, FAKE_HEADSET), listOf(VOICE_MUTE)), SilenceMethods.parse("MIC_MUTE,FAKE_HEADSET/VOICE_MUTE"))
        assertEquals(SilenceMethods(listOf(MIC_MUTE), emptyList()), SilenceMethods.parse("MIC_MUTE/"))
        assertEquals(SilenceMethods.NONE, SilenceMethods.parse("/"))
        for (bad in listOf("MIC_MUTE", "x/", "a/b/c", "MIC_MUTE//")) assertEquals(bad, null, SilenceMethods.parse(bad))
    }

    /** Until the listening test on the test phone: change this together with [SilenceMethods.TESTED]. */
    @Test fun onlyConfirmedModels() {
        assertEquals(SilenceMethods(listOf(Setting.MIC_MUTE), listOf(Setting.FAKE_HEADSET, Setting.VOICE_MUTE)), SilenceMethods.of("SM-A546E"))
        assertFalse(SilenceMethods.of("anything else").known)
    }

    // --- As the test phone does it

    /** One that speaks into a capture behind the volume, a frame of it in every 20 ms. */
    private fun Silencer.listen(ms: Long): Boolean {
        var more = true
        repeat((ms / 20).toInt()) { i ->
            now += 20
            level(phone.level())
            if (i % 5 == 4) more = step()
        }
        return more
    }

    /** Between two frames the thread is woken at once. */
    private fun Silencer.frame() {
        now += 20
        level(phone.level())
        step()
    }

    @Test fun allVolumesBeforeTheMutesAndNoneAfter() {
        devices()
        val s = silencer()
        s.hold("run")
        s.pass(100)
        val first = phone.log.indexOfFirst { "MUTE" in it }
        assertTrue(phone.log.take(first).all { it.startsWith("VOICE_VOLUME_") } && phone.log.drop(first).none { it.startsWith("VOICE_VOLUME_") })
        assertEquals(listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log.drop(first))
        s.call(active = true)
        s.pass(20_000)
        assertTrue("also not in the long run", phone.log.drop(first).none { it.startsWith("VOICE_VOLUME_") })
        assertEquals("a volume ended the mute only where it was the lowest", listOf(1), phone.blips)
    }

    /** 16:47:14: the hardware gets the volume again, and neither the route nor anything that can be read changes. */
    @Test fun aResendThatNobodyAnnouncesIsNoticedAtOnceByTheCapturedSound() {
        devices()
        phone.refuses += VOICE_VOLUME_EARPIECE // nothing is at the lowest: the old state
        val s = silencer()
        s.hold("run")
        s.listen(3_000)
        assertEquals(0, phone.hardware)
        phone.heard = 0
        phone.log.clear()
        phone.resend()
        assertEquals(7, phone.hardware)
        repeat(2) { s.frame() }
        assertEquals("within two frames", 0, phone.hardware)
        assertTrue("VOICE_MUTE again" in phone.log)
        s.listen(5_000)
        assertEquals(0, phone.hardware)
        val after = phone.log.count { it == "VOICE_MUTE again" }
        assertEquals("at once, 0.3 and 1 s later", 3, after)
    }

    @Test fun aQuietResendIsUndoneWithinTwoSecondsByItself() {
        devices()
        val s = silencer()
        s.hold("run")
        s.listen(3_000)
        repeat(5) {
            phone.resend()
            assertEquals("the lowest, not 0.5", 1, phone.hardware)
            s.listen(2_100)
            assertEquals(0, phone.hardware)
        }
        assertEquals(1, phone.heard)
    }

    @Test fun aPhoneWhoseCaptureIsNotBehindItsVolumeIsNotDisturbedForEver() {
        devices()
        val lines = ArrayList<String>()
        val s = Silencer({ SilenceMethods(listOf(MIC_MUTE), listOf(VOICE_MUTE)) }, phone, { FakeGuard().also { guards += it } }, { now }, {}, { lines += it }, ownThread = false)
        s.hold("run")
        repeat(3_000) {
            now += 20
            s.level(-6) // always loud
            if (it % 5 == 4) s.step()
        }
        assertTrue("${lines.count { "resend" in it }}", lines.count { "resend" in it } in 1..5)
        s.release("run")
        s.pass(100)
        assertTrue(Regex("silence over_ms=\\d+ renews=\\d+ resends=\\d+").matches(lines.last()))
        assertTrue(lines.first(), Regex("silence cmd_ms=\\d+ low_ms=\\d+ mic_ms=\\d+ ear_ms=\\d+ held=.* floors=.*").matches(lines.first()))
        s.level(0) // nobody listens any more
        assertFalse(s.pass(11_000))
    }

    @Test fun renewedWithEveryChangeOfTheCallAndOfTheAudioMode() {
        val s = silencer() // nothing is low, so only changes count
        s.hold("run")
        s.pass(5_000)
        for (change in listOf({ s.call(active = false) }, { s.call(active = true) }, { phone.audioMode++; Unit })) {
            phone.log.clear()
            change()
            s.pass(100)
            assertEquals("at once", 1, phone.log.count { it == "VOICE_MUTE again" })
            s.pass(300)
            assertEquals("after 0.3 s", 2, phone.log.count { it == "VOICE_MUTE again" })
            s.pass(5_000)
            assertEquals("after 1 s, and no more", 3, phone.log.count { it == "VOICE_MUTE again" })
        }
    }

    @Test fun aVolumeThatCannotBeReadUnderTheMuteIsSeenToInTheMomentWithoutIt() {
        devices()
        phone.readsWhenMute = 0
        val s = silencer()
        s.hold("run")
        s.pass(1_000)
        phone.now[VOICE_VOLUME_SPEAKER] = 6 // somebody else's doing, not seen
        phone.log.clear()
        s.pass(2_100)
        assertEquals(listOf("MIC_MUTE again", "VOICE_MUTE again", "VOICE_VOLUME_SPEAKER=1"), phone.log)
        assertEquals(1, phone.now[VOICE_VOLUME_SPEAKER])
        s.release("run")
        s.pass(100)
        assertEquals(13, phone.now[VOICE_VOLUME_SPEAKER])
    }

    // --- From the iPhone's wish on

    @Test fun silentBeforeTheCallIsDialledAndUntilItEnds() {
        val before = devices()
        phone.call = false
        phone.audioMode = 0
        val s = silencer()
        s.take(30)
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
        assertEquals(1, phone.now[VOICE_MUTE])
        assertEquals(1, phone.now[VOICE_VOLUME_EARPIECE])
        phone.call = true
        phone.audioMode = 2
        s.call(active = false)
        s.pass(3_000)
        s.hold("run")
        s.call(active = true)
        s.pass(60_000)
        assertTrue(s.state.mic && s.state.ear)
        phone.call = false
        phone.audioMode = 0
        s.pass(100)
        assertEquals(before, phone.now.toMap())
        s.release("run")
        assertFalse(s.pass(Silencer.PREPARED_MS))
        assertEquals(1, guards.size)
    }

    @Test fun telecomsUnmuteAtTheBeginningIsUndone() {
        phone.call = false
        val s = silencer()
        s.take(0)
        s.pass(500)
        phone.call = true
        phone.now[MIC_MUTE] = 0 // a new call is not muted
        phone.now[VOICE_MUTE] = 0
        s.pass(100)
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        assertEquals(1, phone.now[MIC_MUTE])
    }

    @Test fun withoutSoundItEndsByItself() {
        fun silentFor(prepare: (Silencer) -> Unit): Long {
            before.forEach { (k, v) -> phone.now[k] = v }
            phone.call = true
            val s = silencer()
            s.take(0)
            s.pass(100)
            val begun = now
            prepare(s)
            while (phone.now[MIC_MUTE] == 1) {
                s.pass(100)
                assertTrue(now - begun < 60_000)
            }
            return now - begun
        }
        assertTrue("20 s of dialling", silentFor {} in 19_800..20_100)
        assertTrue("8 s after it was answered", silentFor { it.pass(5_000); it.call(active = true) } in 12_900..13_200)
        assertTrue("news of an active call do not make it longer", silentFor { s -> repeat(6) { s.call(active = true); s.pass(1_000) } } in 7_900..8_200)
        assertTrue("10 s after its sound ended", silentFor { it.hold("run"); it.call(active = true); it.pass(40_000); it.release("run") } in 49_800..50_200)
        assertTrue("not the iPhone's any more", silentFor { it.pass(3_000); it.drop() } in 3_000..3_100)
        phone.call = false
        val s = silencer()
        s.take(0)
        s.pass(100)
        assertEquals("a call that does not come", 1, phone.now[MIC_MUTE])
        s.pass(Silencer.BEGIN_MS)
        assertEquals(0, phone.now[MIC_MUTE])
    }

    @Test fun neitherForAnEmergencyCallNorForSomebodyElsesCall() {
        phone.may = false
        phone.call = false
        val s = silencer()
        s.take(0)
        s.pass(2_000)
        assertTrue(phone.log.isEmpty())
        // It becomes one: the phone says that it is in no call that could be carried.
        phone.may = true
        s.take(0)
        s.pass(100)
        assertEquals(1, phone.now[MIC_MUTE])
        phone.call = true
        s.pass(100)
        phone.call = false
        phone.may = false
        s.pass(100)
        assertEquals(0, phone.now[MIC_MUTE])
        assertEquals(0, phone.now[VOICE_MUTE])
        // And nothing of it is left for the next call, which is answered on this phone.
        phone.may = true
        phone.call = true
        s.pass(5_000)
        assertEquals(0, phone.now[MIC_MUTE])
    }

    @Test fun anotherConnectionOfItsSoundIsNoGap() {
        val s = silencer()
        s.take(0)
        s.pass(100)
        s.hold("run")
        s.pass(5_000)
        s.release("run")
        s.pass(9_000)
        s.hold("run 2")
        s.pass(30_000)
        assertEquals("never let go", listOf("MIC_MUTE=1", "VOICE_MUTE=1"), phone.log.filter { "=" in it })
    }

    @Test fun fromOneCallToTheOtherAndBackNothingIsLetGo() {
        devices()
        val s = silencer(ear = listOf(FAKE_HEADSET, VOICE_MUTE))
        s.take(0)
        s.pass(100)
        s.hold("a")
        s.call(true)
        s.pass(20_000)
        phone.log.clear()
        // A second call that the iPhone answers, and two swaps. Each time the sound is away for a moment.
        s.take(0)
        for (run in listOf("b", "a again", "b again")) {
            s.call(false)
            s.release("b".takeIf { run == "a again" } ?: "a again".takeIf { run == "b again" } ?: "a")
            s.pass(1_500)
            s.call(true)
            s.hold(run)
            s.pass(5_000)
        }
        assertEquals("the headset stays, and nothing is opened", emptyList<String>(), phone.log.filter { it.endsWith("=0") && ("HEADSET" in it || "MUTE" in it) })
        assertEquals(PhoneSilence(mic = true, ear = true), s.state)
        assertEquals(1, guards.size)
    }

    // --- How a volume is set

    @Test fun theDeviceInUseIsSetWithTheOrdinaryCallWhereTheOtherIsRefused() {
        val log = ArrayList<String>()
        var index = 7
        fun write(inUse: Boolean, device: ((Int) -> Unit)?) = VolumeWrite.write(1, inUse, device, { index }, { log += "stream $it"; index = it }, {})
        assertTrue(write(true) { log += "device $it" }) // the test phone: taken, and nothing happens
        assertEquals(listOf("device 1", "stream 1"), log)
        index = 7
        log.clear()
        assertTrue(write(true) { throw IllegalStateException("refused") })
        assertEquals(listOf("stream 1"), log)
        log.clear()
        index = 7
        assertTrue(write(true) { index = it })
        assertTrue("taken: nothing more", log.isEmpty())
        index = 7
        assertTrue(write(false) { log += "device $it" })
        assertEquals("another device is never set as if it were in use", listOf("device 1"), log)
        assertFalse(write(false, null))
        assertEquals(VOICE_VOLUME_EARPIECE, VolumeWrite.ofMask(1))
        assertEquals(VOICE_VOLUME_SPEAKER, VolumeWrite.ofMask(2))
        assertEquals(null, VolumeWrite.ofMask(0x80))
        assertEquals(null, VolumeWrite.ofMask(0))
        assertEquals(null, VolumeWrite.ofMask(3))
    }
}
