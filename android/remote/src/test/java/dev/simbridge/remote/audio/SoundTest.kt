package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.audio.PcmCodec
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.FakeCallSound
import dev.simbridge.remote.FakeLoop
import dev.simbridge.remote.FakeSoundDevice
import dev.simbridge.remote.ToneHardware
import dev.simbridge.remote.call.OtherCallWatch
import dev.simbridge.remote.call.RejectTexts
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.call.SoundOutputs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class AudioExchangeTest {
    private val frame = ByteArray(Pcm.BYTES)
    private fun started() = AudioExchange(PcmCodec, "call").also { assertEquals(AudioExchange.Event.Started, it.receive(it.start())) }

    @Test
    fun theOrderOfThings() {
        val exchange = AudioExchange(PcmCodec, "call")
        assertNull("MEDIA before START", exchange.receive(AudioMessage.media(0, frame)))
        assertNull("another call", exchange.receive(AudioMessage.start(0, "other")))
        assertNull("another codec", exchange.receive(AudioMessage.start(1, "call")))
        assertNull("JOIN where START was said", exchange.receive(AudioMessage.join(0, "call")))
        assertEquals(AudioExchange.Event.Started, exchange.receive(AudioMessage.start(0, "call")))
        assertNull("twice", exchange.receive(AudioMessage.start(0, "call")))
        assertEquals(5L, (exchange.receive(AudioMessage.media(5, frame)) as AudioExchange.Event.Media).index)
        assertNull("an index that does not increase", exchange.receive(AudioMessage.media(5, frame)))
        assertNull("a wrong length", exchange.receive(AudioMessage.media(6, ByteArray(10))))
        assertNull("FLOW is ours to say", exchange.receive(AudioMessage.flow(true)))
        assertNull(exchange.receive(byteArrayOf(99)))
        assertEquals(AudioExchange.Event.Stopped, exchange.receive(AudioMessage.stop()))
        assertNull(exchange.receive(AudioMessage.media(7, frame)))
    }

    @Test
    fun reports() {
        val exchange = started()
        val event = exchange.receive(AudioMessage.report(7, 3, 0xffffffffL)) as AudioExchange.Event.Reported
        assertEquals(AudioReport(7, 3, 0xffffffffL), event.report)
        assertNull((exchange.receive(AudioMessage.report(AudioMessage.MAX_INDEX, 0, 0)) as AudioExchange.Event.Reported).report.last)
        assertNull(exchange.receive(AudioMessage.report(1, 1, 1) + 0))
        assertNull(AudioExchange(PcmCodec, "call").receive(AudioMessage.report(1, 1, 1)))
    }

    @Test
    fun theIndexCountsTime() {
        val index = OutgoingIndex()
        assertEquals(listOf(0L, 1L, 2L), listOf(0L, 20L, 150L).map { index.advance(it) })
        // A second without a microphone.
        assertEquals(2 + 49 + 1L, index.advance(1_150))
    }

    @Test
    fun theQueueKeepsTheNewest() {
        val queue = SendQueue()
        for (i in 0L..7) queue.add(SendQueue.Frame(i, frame))
        assertEquals(3, queue.dropped)
        assertEquals(listOf(3L, 4L, 5L, 6L, 7L), generateSequence { queue.poll() }.map { it.index }.toList())
        for (i in 0L..7) queue.add(SendQueue.Frame(i, frame), isRecent = true)
        assertEquals("what a way gets first", 8, queue.size)
        queue.add(SendQueue.Frame(8, frame))
        assertEquals(8, queue.size)
    }

    @Test
    fun samples() {
        val samples = shortArrayOf(0, 1, -1, 32_767, -32_768, 256)
        assertArrayEquals(samples, Pcm.samples(Pcm.bytes(samples)))
        assertArrayEquals(byteArrayOf(0, 1), Pcm.bytes(shortArrayOf(256)))
    }
}

class PlayoutBufferTest {
    private val buffer = PlayoutBuffer()
    private fun bytes(i: Long) = ByteBuffer.allocate(8).putLong(i).array()
    private fun PlayoutBuffer.next(): Long? = pull().firstOrNull()?.let { ByteBuffer.wrap(it.frame).getLong() }

    /** Frames of 20 ms as the SIM phone sends them: three at once. */
    private fun run(frames: Int, late: (Long) -> Long = { 0 }): List<Long?> {
        val arrivals = (0L until frames).map { i -> Triple(i, (i / 3 + 1) * 60 + late(i), 0) }.sortedBy { it.second }
        val out = ArrayList<Long?>()
        var at = 0
        for (now in 0L until frames * 20L + 400 step 20) {
            while (at < arrivals.size && arrivals[at].second <= now) buffer.insert(bytes(arrivals[at].first), arrivals[at].first, 0, arrivals[at].second).also { at++ }
            out += buffer.next()
        }
        return out
    }

    @Test
    fun groupsOfThreeHaveNoHoles() {
        val out = run(500).filterNotNull()
        assertEquals((out.first()..out.last()).toList(), out)
        assertEquals(0, buffer.stats.gaps)
        assertTrue("about 100 ms: ${buffer.target}", buffer.target in 3..5)
    }

    @Test
    fun aStallIsNotKept() {
        var now = 0L
        for (i in 0L..9) buffer.insert(bytes(i), i, 0, now + i * 20)
        repeat(10) { buffer.next() }
        // 600 ms of nothing, then all at once.
        now = 800
        repeat(30) { assertNull(buffer.next()) }
        for (i in 10L..39) buffer.insert(bytes(i), i, 0, now)
        assertTrue(buffer.depth <= PlayoutBuffer.MOST)
    }

    @Test
    fun whatComesAfterItsTurn() {
        for (i in 0L..5) buffer.insert(bytes(i), i, 0, i * 20)
        assertEquals(1L, buffer.next()) // the sixth was more than was wanted
        assertFalse(buffer.insert(bytes(0), 0, 0, 200))
        assertEquals(1, buffer.stats.late)
    }

    @Test
    fun twoWaysAreOneSound() {
        // The second is 100 ms behind the first.
        var held = 0
        for (i in 0L until 300) {
            buffer.insert(bytes(i), i, 0, i * 20)
            if (i >= 5) buffer.insert(bytes(i - 5), i - 5, 1, i * 20)
            val copies = buffer.pull()
            if (copies.size == 2) held++
        }
        assertTrue("it waits until both are in time: $held", held > 200)
        assertTrue(buffer.stats.stretched in 1..6)
        assertEquals(0, buffer.stats.gaps)
        // The first one ends: no hole.
        var holes = 0
        for (i in 300L until 400) {
            buffer.insert(bytes(i - 5), i - 5, 1, i * 20)
            if (buffer.pull().isEmpty()) holes++
        }
        assertEquals(0, holes)
    }

    @Test
    fun theSpeakerAlwaysGetsAFrame() {
        val playout = Playout(PcmCodec, 0)
        assertEquals(Pcm.BYTES, playout.pull().size)
        val loud = Pcm.bytes(ShortArray(Pcm.SAMPLES) { 8_000 })
        for (i in 0L..4) playout.insert(loud, i, 0, i * 20)
        assertArrayEquals(loud, playout.pull())
        repeat(4) { playout.pull() }
        val peaks = (1..20).map { Pcm.samples(playout.pull()).maxOf { abs(it.toInt()) } }
        assertEquals("fades away", peaks.sortedDescending(), peaks)
        assertEquals(0, peaks.last())
    }

    @Test
    fun aChangeOfWayIsFaded() {
        val mixed = Pcm.samples(Playout.fade(Pcm.bytes(ShortArray(Pcm.SAMPLES) { 1_000 }), Pcm.bytes(ShortArray(Pcm.SAMPLES) { -1_000 })))
        assertTrue(mixed.toList().zipWithNext().all { (a, b) -> a - b in 0..20 })
        assertEquals(-1_000, mixed.last().toInt())
    }
}

class GainTest {
    private fun tone(peak: Int) = ShortArray(Pcm.SAMPLES) { (if (it % 2 == 0) peak else -peak).toShort() }
    private fun peak(frame: ShortArray) = frame.maxOf { abs(it.toInt()) }

    @Test
    fun faintSpeechIsRaisedAndLoudSpeechIsNotCut() {
        val voice = VoiceGain()
        assertEquals(6_000 * 2.5, peak(voice.raised(tone(6_000))).toDouble(), 10.0)
        var loud = ShortArray(0)
        repeat(3) { loud = voice.raised(tone(32_000)) }
        assertTrue("about -6 dBFS: ${peak(loud)}", peak(loud) in 15_000..17_000)
        // Its very first moment is bent, never beyond the end of the scale.
        val fresh = VoiceGain().raised(tone(32_767))
        assertTrue(peak(fresh) < 32_767)
        // Comes back slowly.
        val before = voice.gain
        voice.raised(tone(1_000))
        assertTrue(voice.gain > before && voice.gain < before * 1.02)
        repeat(400) { voice.raised(tone(100)) }
        assertEquals(2.5f, voice.gain)
    }

    @Test
    fun theEarHearsFourDecibelsMore() {
        assertEquals(1_600.0, peak(EarGain.raised(tone(1_000))).toDouble(), 2.0)
        assertTrue(peak(EarGain.raised(tone(32_767))) < 32_767)
        assertEquals("silence stays", 0, peak(EarGain.raised(tone(0))))
    }

    @Test
    fun startsThatDoNotHelpBecomeRare() {
        val gate = RestartGate()
        val times = (0L..60_000 step 500).filter { gate.mayRestart(it) }
        assertEquals(listOf(0L, 2_000, 6_000, 14_000, 30_000), times)
        // The user plugged something in.
        gate.routeChanged(60_000, isOurs = false)
        assertFalse("it needs a moment", gate.mayRestart(61_000))
        assertTrue(gate.mayRestart(63_500))
    }

    @Test
    fun whatStandsStill() {
        val watch = StallWatch(2_000)
        assertFalse(watch.look(1, 1, 0))
        assertFalse(watch.look(2, 1, 1_900))
        assertTrue("the speaker", watch.look(3, 1, 2_100))
        assertFalse(watch.look(4, 1, 2_200))
        assertTrue("again", watch.look(5, 1, 4_200))
        assertFalse(StallWatch(2_000).run { look(null, 1, 0); look(null, 2, 1_500); look(null, 3, 3_000) })
    }
}

/** The small rules around a call. */
class CallPartsTest {
    @Test
    fun whetherAnotherAppHasACall() {
        val watch = OtherCallWatch()
        assertNull(watch.look(OtherCallWatch.Mode.IN_COMMUNICATION, talks = true, rings = false))
        assertNull("only a moment", watch.look(OtherCallWatch.Mode.IN_CALL, talks = true, rings = false))
        assertEquals(true, watch.look(OtherCallWatch.Mode.IN_CALL, talks = false, rings = false))
        assertNull(watch.look(OtherCallWatch.Mode.IN_CALL, talks = false, rings = false))
        assertNull(watch.look(OtherCallWatch.Mode.NORMAL, talks = false, rings = false))
        assertEquals(false, watch.look(OtherCallWatch.Mode.NORMAL, talks = false, rings = false))
        // Ours rings; another app's talks.
        repeat(3) { assertNull(watch.look(OtherCallWatch.Mode.RINGTONE, talks = false, rings = true)) }
        assertNull(watch.look(OtherCallWatch.Mode.IN_COMMUNICATION, talks = false, rings = false))
        assertEquals(true, watch.look(OtherCallWatch.Mode.IN_COMMUNICATION, talks = false, rings = false))
    }

    @Test
    fun textsForCallers() {
        assertNull(RejectTexts.load(null))
        assertEquals(listOf("one", "two words"), RejectTexts.load(RejectTexts.save(listOf(" one ", "", "two\nwords", "   "))))
        assertEquals(RejectTexts.MOST, RejectTexts.load(RejectTexts.save(List(20) { "t$it" }))!!.size)
        assertEquals(RejectTexts.LONGEST, RejectTexts.load(RejectTexts.save(listOf("x".repeat(1_000))))!!.single().length)
        assertEquals("none at all is a wish too", emptyList<String>(), RejectTexts.load(RejectTexts.save(emptyList())))
    }

    @Test
    fun theSpeakerAndWhatIsHeardWithoutIt() {
        fun out(kind: SoundOutput.Kind) = SoundOutput(kind.name, kind)
        val ear = out(SoundOutput.Kind.EARPIECE)
        val speaker = out(SoundOutput.Kind.SPEAKER)
        val wired = out(SoundOutput.Kind.WIRED)
        assertFalse(SoundOutputs(listOf(ear, speaker), ear).hasAccessory)
        assertEquals(ear, SoundOutputs(listOf(ear, speaker), speaker).quiet)
        assertEquals(wired, SoundOutputs(listOf(speaker, wired), speaker).quiet)
        assertTrue(SoundOutputs(listOf(ear, speaker), speaker).isSpeaker)
        assertNull("a tablet", SoundOutputs(listOf(speaker), speaker).quiet)
    }

    @Test
    fun numbersOfTheLastCalls() {
        var now = 0L
        val numbers = SoundNumbers { now }
        fun note(sent: Int) = numbers.note(FakeCallSound().also { it.sent.set(sent) }.numbers)
        note(1)
        now += 5_000
        note(2)
        now += 60_000
        note(3)
        assertEquals(3, numbers.lines.size)
        assertTrue(numbers.lines.first().startsWith("call1 wifi sent=3 "))
        assertTrue(numbers.lines[1].startsWith("call2 wifi sent=1 "))
        repeat(20) {
            now += 60_000
            note(4)
        }
        assertEquals(3, numbers.lines.size)
    }
}

/** The sound of a call against a fake connection and fake hardware, in fake time. */
class CallAudioTest {
    private val loop = FakeLoop()
    private val device = FakeSoundDevice()
    private val sounds = ArrayList<FakeCallSound>()
    private var fails = false
    private var opens = 0
    private var callActive = false
    private var changes = 0
    private val audio = CallAudio(loop, { _, done ->
        opens++
        val timer = loop.later(50) { done(if (fails) null else FakeCallSound().also { sounds += it }) }
        val cancel: () -> Unit = { timer.cancel() }
        cancel
    }, device, { callActive = it })

    init {
        audio.onChange = { changes++ }
        audio.linkChanged(TransportKind.TCP)
    }

    private val wanted = CallAudio.Wanted("1", "a", isAnswered = true)
    private fun begin() {
        audio.update(wanted, true)
        loop.advance(100)
        audio.sessionActivated()
    }

    @Test
    fun bothMustBeThere() {
        audio.sessionActivated()
        assertNull(device.runs)
        audio.update(wanted, true)
        assertEquals(CallAudioState.Connecting, audio.state)
        loop.advance(100)
        assertEquals(CallAudioState.Active(true), audio.state)
        audio.sessionDeactivated()
        assertNull("the sound of this phone is another app's", device.runs)
        assertFalse(sounds.single().stopped)
        audio.sessionActivated()
        assertEquals(true, device.runs)
        audio.update(null, false)
        assertTrue(sounds.single().stopped)
        assertEquals(CallAudioState.None, audio.state)
        assertFalse(callActive)
    }

    @Test
    fun aBrokenConnectionIsOpenedAgainAndTheHardwareGoesOn() {
        begin()
        loop.advance(5_000)
        sounds[0].end(byPhone = false)
        assertEquals(CallAudioState.Connecting, audio.state)
        assertNull("silence meanwhile", device.sound)
        loop.advance(100)
        assertEquals(CallAudioState.Active(true), audio.state)
        assertEquals(1, device.starts)
        assertEquals(50L, audio.lastGapMs)
    }

    @Test
    fun oneThatBreaksAtOnceIsNotARunningCircle() {
        begin()
        for (i in 0 until 5) {
            sounds.last().end(byPhone = false)
            loop.advance(1_200)
        }
        assertTrue("$opens in 6 s", opens <= 7)
    }

    @Test
    fun whatThePhoneStoppedStaysStopped() {
        begin()
        sounds[0].end(byPhone = true)
        loop.advance(60_000)
        assertEquals(1, opens)
        assertEquals(CallAudioState.Unavailable(CallAudioState.Problem.REFUSED), audio.state)
        assertNull(device.runs)
        assertFalse(callActive)
    }

    @Test
    fun itSaysThatThereIsNoneAndTriesOn() {
        fails = true
        begin()
        loop.advance(16_000)
        assertEquals(CallAudioState.Unavailable(CallAudioState.Problem.REFUSED), audio.state)
        val before = opens
        loop.advance(25_000)
        assertTrue(opens - before in 2..3)
        fails = false
        loop.advance(11_000)
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun withoutAConnectionAndWhenItIsBack() {
        audio.linkChanged(null)
        audio.update(wanted, true)
        audio.sessionActivated()
        loop.advance(16_000)
        assertEquals(CallAudioState.Unavailable(CallAudioState.Problem.NO_CONNECTION), audio.state)
        audio.linkChanged(TransportKind.GATT)
        loop.advance(100)
        assertEquals(CallAudioState.Active(true), audio.state)
        audio.linkChanged(TransportKind.TCP)
        assertEquals(1, opens)
    }

    @Test
    fun listenOnlyWithoutTheMicrophone() {
        device.mayRecord = false
        begin()
        assertEquals(false, device.runs)
        assertEquals(CallAudioState.Active(isHeard = false), audio.state)
        device.mayRecord = true
        audio.microphoneChanged()
        assertEquals(true, device.runs)
        assertEquals(CallAudioState.Active(isHeard = true), audio.state)
        // Android takes it away in the background, and gives it back with a new start.
        device.events.onSilenced(true)
        assertEquals(CallAudioState.Active(isHeard = false), audio.state)
        audio.microphoneChanged()
        assertEquals(CallAudioState.Active(isHeard = true), audio.state)
        assertEquals(3, device.starts)
    }

    @Test
    fun hardwareThatDoesNotStart() {
        device.fails = true
        begin()
        assertEquals(CallAudioState.Unavailable(CallAudioState.Problem.DEVICE), audio.state)
        val starts = device.starts
        loop.advance(30_000)
        assertEquals("no circle", starts, device.starts)
        device.fails = false
        device.events.onRestartNeeded()
        assertEquals(CallAudioState.Active(true), audio.state)
    }

    @Test
    fun onHoldNothingIsOpened() {
        audio.update(wanted.copy(isHeld = true), true)
        audio.sessionActivated()
        loop.advance(5_000)
        assertEquals(0, opens)
        audio.update(wanted, true)
        loop.advance(100)
        assertEquals(CallAudioState.Active(true), audio.state)
        audio.update(wanted.copy(isHeld = true), true)
        assertTrue(device.isMuted)
        assertFalse(sounds.single().stopped)
    }

    @Test
    fun fromOneCallToTheOther() {
        begin()
        audio.update(CallAudio.Wanted("2", "b", true), true)
        assertTrue(sounds[0].stopped)
        assertNull(device.sound)
        loop.advance(100)
        assertEquals("the hardware goes on", 1, device.starts)
        assertEquals(sounds[1], device.sound)
    }

    @Test
    fun whatOpensTooLateIsStopped() {
        audio.update(wanted, true)
        audio.update(null, false)
        loop.advance(200)
        assertEquals(CallAudioState.None, audio.state)
        assertNull(device.runs)
    }
}

/** The pump with hardware that takes real time. */
class SoundPumpTest {
    private fun eventually(what: String, test: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!test()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(10)
        }
    }

    @Test
    fun framesInBothDirectionsAndMute() {
        val hardware = ToneHardware()
        val sound = FakeCallSound()
        val pump = SoundPump(hardware.microphone(), hardware.speaker(), sound, isMuted = false)
        pump.start()
        eventually("frames") { sound.sent.get() > 10 && sound.asked.get() > 10 }
        pump.isMuted = true
        Thread.sleep(50)
        val sent = sound.sent.get()
        eventually("muted frames count") { sound.muted.get() > 5 }
        assertEquals(sent, sound.sent.get())
        pump.use(null)
        pump.stop()
        Thread.sleep(50)
        val asked = sound.asked.get()
        Thread.sleep(100)
        assertEquals("over", asked, sound.asked.get())
    }

    @Test
    fun hardwareThatStandsIsNoticed() {
        val hardware = ToneHardware()
        val stalls = AtomicInteger()
        val pump = SoundPump(hardware.microphone(), hardware.speaker(), FakeCallSound(), isMuted = false) { stalls.incrementAndGet() }
        pump.start()
        Thread.sleep(300)
        hardware.stands = true
        eventually("a stall") { stalls.get() > 0 }
        pump.stop()
    }

    @Test
    fun theDeviceStartsAgainByItself() {
        val loop = FakeLoop()
        val hardware = ToneHardware()
        val worker = java.util.concurrent.Executor { it.run() }
        val started = ArrayList<Boolean>()
        var restarts = 0
        val device = PumpDevice(loop, worker, hardware) { true }
        device.events = object : SoundDevice.Events {
            override fun onStarted(isHeard: Boolean) {
                started += isHeard
            }

            override fun onFailed() = Unit
            override fun onRestartNeeded() {
                restarts++
            }

            override fun onSilenced(on: Boolean) = Unit
        }
        val sound = FakeCallSound()
        device.start(sound, usesMicrophone = true, isMuted = false)
        loop.run()
        assertEquals(listOf(true), started)
        eventually("frames") { sound.sent.get() > 3 }
        device.setMuted(true)
        eventually("muted") { sound.muted.get() > 3 }
        // The microphone is another app's: only the speaker.
        hardware.refusesMicrophone = true
        device.start(sound, usesMicrophone = true, isMuted = false)
        loop.run()
        assertEquals(listOf(true, false), started)
        // Stopped before the hardware was there.
        device.start(sound, usesMicrophone = false, isMuted = false)
        device.stop()
        loop.run()
        assertEquals(2, started.size)
        assertNotNull(device.numbers())
        assertEquals(0, restarts)
    }
}
