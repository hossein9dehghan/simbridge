package dev.simbridge.server

import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.audio.PhoneSilence
import dev.simbridge.link.audio.SoundMeter
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** A call whose sound the test makes: frames put into [captured] are heard, [injected] got what was said. */
internal class FakeDevices : CallAudioDevices {
    @Volatile var call = true
    @Volatile var canInject = true
    @Volatile var trackMs = 0
    val captured = LinkedBlockingQueue<ByteArray>()
    val injected = CopyOnWriteArrayList<ByteArray>()
    val room = LinkedBlockingQueue<Unit>()
    val opened = CopyOnWriteArrayList<AudioSource>()
    val open = AtomicInteger()

    override fun inCall() = call

    override fun openCapture(source: AudioSource): CallAudioDevices.Capture {
        opened += source
        open.incrementAndGet()
        return object : CallAudioDevices.Capture {
            @Volatile private var closed = false
            override fun read(frame: ByteArray): Boolean {
                while (!closed) (captured.poll(5, TimeUnit.MILLISECONDS) ?: continue).let {
                    if (it.isEmpty()) return false
                    it.copyInto(frame)
                    return true
                }
                return false
            }

            override fun close() {
                if (!closed) open.decrementAndGet()
                closed = true
            }
        }
    }

    override fun openInjection(): CallAudioDevices.Injection? {
        if (!canInject) return null
        open.incrementAndGet()
        return object : CallAudioDevices.Injection {
            override val method = 1
            override val bufferMs = trackMs
            @Volatile private var closed = false
            override fun write(frame: ByteArray): Boolean {
                while (!closed) if (room.poll(5, TimeUnit.MILLISECONDS) != null) return injected.add(frame.copyOf())
                return false
            }

            override fun close() {
                if (!closed) open.decrementAndGet()
                closed = true
            }
        }
    }
}

class AudioEngineTest {
    private val devices = FakeDevices()
    @Volatile private var now = 1_000L
    private val engine = AudioEngine(devices) { now }

    @After fun tearDown() = engine.stop()

    private fun frame(n: Int) = ByteArray(640) { n.toByte() }
    private fun eventually(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!condition()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(2)
        }
    }

    private fun io(vararg frames: Int) = engine.io(frames.map { frame(it) })

    @Test fun movesBothDirections() {
        assertEquals(1, engine.start(AudioSource.VOICE_CALL))
        assertEquals(listOf(AudioSource.VOICE_CALL), devices.opened)
        for (i in 1..3) devices.captured.put(frame(i))
        val got = ArrayList<Pair<Long, Int>>()
        eventually("captured") {
            val a = io()
            a.frames.forEachIndexed { i, f -> got += (a.index + i) to f[0].toInt() }
            got.size == 3
        }
        assertEquals(listOf(0L to 1, 1L to 2, 2L to 3), got)
        io(7, 8)
        repeat(4) { devices.room.put(Unit) }
        eventually("injected") { devices.injected.size >= 4 }
        val values = devices.injected.map { it[0].toInt() }
        assertEquals("in order, silence around it", listOf(7, 8), values.filter { it != 0 })
    }

    @Test fun oldAudioIsDroppedInBothDirections() {
        engine.start(AudioSource.DEFAULT)
        for (i in 1..12) devices.captured.put(frame(i))
        eventually("read") { devices.captured.isEmpty() }
        Thread.sleep(50)
        val a = io(1, 2, 3, 4, 5)
        assertEquals(7L, a.index)
        assertEquals((8..12).toList(), a.frames.map { it[0].toInt() })
        assertTrue(a.queued <= 5)
        assertEquals(5, io(6, 7, 8, 9, 10).queued)
        repeat(8) { devices.room.put(Unit) }
        eventually("injected") { devices.injected.size >= 8 }
        // One frame may have been on its way already.
        assertEquals((6..10).toList(), devices.injected.map { it[0].toInt() }.filter { it > 5 })
        assertFalse(devices.injected.any { it[0].toInt() in 2..5 })
    }

    @Test fun onlyInACall() {
        devices.call = false
        assertThrows(IOException::class.java) { engine.start(AudioSource.DEFAULT) }
        assertTrue(devices.opened.isEmpty())
        assertTrue(io().ended)
        devices.call = true
        engine.start(AudioSource.DEFAULT)
        assertFalse(io().ended)
        devices.call = false
        eventually("devices closed") { devices.open.get() == 0 }
        val a = io(1)
        assertTrue(a.ended && a.frames.isEmpty())
    }

    @Test fun endsWhenNobodyAsks() {
        engine.start(AudioSource.DEFAULT)
        now += AudioEngine.SILENT_MS - 1
        Thread.sleep(300)
        assertEquals(2, devices.open.get())
        io()
        now += AudioEngine.SILENT_MS - 1
        Thread.sleep(300)
        assertEquals("the request counted", 2, devices.open.get())
        now += 1
        eventually("devices closed") { devices.open.get() == 0 }
    }

    @Test fun endsWhenTheDeviceDoesAndStartsAgain() {
        engine.start(AudioSource.DEFAULT)
        devices.captured.put(ByteArray(0))
        eventually("ended") { io().ended }
        assertEquals(0, devices.open.get())
        engine.start(AudioSource.DEFAULT)
        assertFalse(io().ended)
        engine.start(AudioSource.DEFAULT)
        assertEquals("the one before is closed", 2, devices.open.get())
        engine.stop()
        assertEquals(0, devices.open.get())
        assertTrue(io().ended)
    }

    @Test fun listensWithoutInjection() {
        devices.canInject = false
        assertEquals(0, engine.start(AudioSource.DEFAULT))
        devices.captured.put(frame(4))
        eventually("captured") { io().frames.isNotEmpty() }
    }

    @Test fun waitsOnlyShortly() {
        engine.start(AudioSource.DEFAULT)
        val began = System.nanoTime()
        assertTrue(io().frames.isEmpty())
        assertTrue((System.nanoTime() - began) / 1_000_000 in 15..500)
    }

    /** A silent frame in the middle of speech would be 20 ms of delay from then on. */
    @Test fun aFrameThatIsALittleLateIsWaitedForOnce() {
        assertTrue("one of them: the machine may be busy", (1..20).any { theNextFrameAfterSpeech(trackMs = 80) == 2 })
        assertEquals("a track that holds nothing cannot wait", 0, theNextFrameAfterSpeech(trackMs = 0))
    }

    /** Frame 1 is written; 5 ms later there is frame 2. */
    private fun theNextFrameAfterSpeech(trackMs: Int): Int {
        val devices = FakeDevices().also { it.trackMs = trackMs }
        val engine = AudioEngine(devices) { now }
        engine.start(AudioSource.DEFAULT)
        engine.io(listOf(frame(1)))
        while (devices.injected.none { it[0].toInt() == 1 }) {
            devices.room.put(Unit)
            eventually("written") { devices.room.isEmpty() }
            Thread.sleep(1)
        }
        val before = devices.injected.size
        Thread.sleep(5)
        engine.io(listOf(frame(2)))
        devices.room.put(Unit)
        eventually("the next one") { devices.injected.size > before }
        engine.stop()
        return devices.injected[before][0].toInt()
    }

    @Test fun withNothingToSayThereIsNoWait() {
        devices.trackMs = 80
        engine.start(AudioSource.DEFAULT)
        val began = System.nanoTime()
        repeat(50) { devices.room.put(Unit) }
        eventually("silence") { devices.injected.size >= 50 }
        assertTrue("a wait of 20 ms each would be 1 s", (System.nanoTime() - began) / 1_000_000 < 900)
    }

    @Test fun numbersOfARun() {
        val lines = CopyOnWriteArrayList<String>()
        val engine = AudioEngine(devices, meters = { SoundMeter("server", everyMs = 300) { lines += it } }) { now }
        engine.start(AudioSource.DEFAULT)
        repeat(12) { devices.captured.put(frame(it)) }
        devices.room.put(Unit)
        eventually("a line") { lines.isNotEmpty() }
        engine.stop()
        val line = lines.first()
        assertTrue(line, Regex("server( [a-z_]+=[\\d/a-z-]+)+").matches(line))
        for (name in listOf("cap=12", "cap_dropped=7", "inj_dropped=0", "method=1", "rec_buf_ms=0", "track_buf_ms=0")) assertTrue(line, " $name" in line)
    }

    // --- Silence of this phone ---

    private class FakeSilence : CallSilence {
        @Volatile override var state = PhoneSilence.NONE
        val owners = CopyOnWriteArrayList<Any>()
        var prepared = 0
        var confirmed = 0
        override fun prepare() {
            prepared++
        }
        override fun hold(owner: Any) {
            owners += owner
        }

        override fun opened(owner: Any) {
            assertTrue(owner in owners)
            confirmed++
        }

        override fun release(owner: Any) {
            owners -= owner
        }
    }

    private val silence = FakeSilence()

    @Test fun silenceIsHeldOnlyWhileBothDirectionsRun() {
        val engine = AudioEngine(devices, silence) { now }
        engine.start(AudioSource.DEFAULT)
        assertTrue("not asked for", silence.owners.isEmpty())
        engine.start(AudioSource.DEFAULT, silent = true)
        assertEquals(1, silence.owners.size)
        engine.start(AudioSource.DEFAULT, silent = true)
        assertEquals("the run before let go", 1, silence.owners.size)
        engine.stop()
        assertTrue(silence.owners.isEmpty())
        devices.canInject = false
        assertEquals(0, engine.start(AudioSource.DEFAULT, silent = true))
        assertTrue("nobody could be heard", silence.owners.isEmpty())
    }

    @Test fun whereInjectionHasWorkedTheSilenceDoesNotWaitForIt() {
        for (expected in listOf(true, false)) {
            val silence = FakeSilence()
            val before = ArrayList<Int>()
            val devices = FakeDevices()
            val slow = object : CallAudioDevices by devices {
                override fun openCapture(source: AudioSource) = devices.openCapture(source).also { before += silence.owners.size }
            }
            val engine = AudioEngine(slow, silence) { now }
            engine.start(AudioSource.DEFAULT, silent = true, expected = expected)
            assertEquals(if (expected) 1 else 0, before.single())
            assertEquals(if (expected) 1 else 0, silence.confirmed)
            assertEquals(1, silence.owners.size)
            engine.start(AudioSource.DEFAULT, silent = true)
            assertEquals("seen to work", 1, before.last())
            engine.start(AudioSource.DEFAULT, silent = false, expected = true)
            assertEquals("not asked for", 0, before.last())
            assertTrue(silence.owners.isEmpty())
            devices.canInject = false
            engine.start(AudioSource.DEFAULT, silent = true, expected = true)
            assertEquals(1, before.last())
            assertTrue("it did not work this time", silence.owners.isEmpty())
            devices.call = false
            assertThrows(IOException::class.java) { engine.start(AudioSource.DEFAULT, silent = true, expected = true) }
            assertTrue(silence.owners.isEmpty())
        }
    }

    @Test fun captureThatDoesNotOpenEndsTheSilence() {
        val broken = object : CallAudioDevices by devices {
            override fun openCapture(source: AudioSource): CallAudioDevices.Capture = throw IllegalStateException("no capture")
        }
        val engine = AudioEngine(broken, silence) { now }
        assertThrows(IllegalStateException::class.java) { engine.start(AudioSource.DEFAULT, silent = true, expected = true) }
        assertTrue(silence.owners.isEmpty())
    }

    @Test fun aCallThatThePhonesAudioHasALittleLaterIsWaitedFor() {
        devices.call = false
        thread(isDaemon = true) {
            Thread.sleep(100)
            devices.call = true
        }
        assertEquals(1, engine.start(AudioSource.DEFAULT))
    }

    @Test fun silenceEndsWithTheCallTheAppAndTheDevice() {
        val ends = listOf<(FakeDevices) -> Unit>({ it.call = false }, { now += AudioEngine.SILENT_MS }, { it.captured.put(ByteArray(0)) })
        for (end in ends) {
            val devices = FakeDevices()
            val engine = AudioEngine(devices, silence) { now }
            engine.start(AudioSource.DEFAULT, silent = true)
            assertEquals(1, silence.owners.size)
            end(devices)
            eventually("released") { silence.owners.isEmpty() && devices.open.get() == 0 }
        }
    }

    @Test fun silenceIsTold() {
        val engine = AudioEngine(devices, silence) { now }
        engine.start(AudioSource.DEFAULT, silent = true)
        silence.state = PhoneSilence(mic = true, takenBack = false)
        assertEquals(silence.state, engine.io(emptyList()).silence)
        engine.stop()
    }

    @Test fun flagsOfEveryState() {
        for (n in 0..15) {
            val state = PhoneSilence(n and 2 != 0, n and 4 != 0, n and 8 != 0)
            val a = AudioWire.Answer(1, 0, n and 1 != 0, emptyList(), state)
            assertEquals(n, a.encode()[5].toInt())
            val b = AudioWire.Answer.decode(a.encode())!!
            assertEquals(state to (n and 1 != 0), b.silence to b.ended)
            assertEquals("an older app knows 0 and 1 only", n and 1, a.encode(1)[5].toInt())
        }
    }

    /** The app and the server may be of different versions for a moment. */
    @Test fun anOlderServerIsAskedAsBefore() {
        val asked = CopyOnWriteArrayList<Frame>()
        val (a, b) = MemoryLink.pair()
        thread(isDaemon = true) { // what the server of protocol 1 does
            val io = FrameIo(b)
            val hello = io.read(5_000)!!
            val nonce = ByteArray(32)
            io.write(Frame(MsgType.HELLO_OK, 0, byteArrayOf(1) + nonce + Handshake.serverProof(token, hello.payload, 1, nonce)))
            io.read(5_000)
            io.write(Frame(MsgType.READY, 0))
            asked += io.read(5_000)!!
            io.write(Frame(MsgType.AUDIO_STARTED, asked[0].id, byteArrayOf(1)))
        }
        val c = ClientSession.open(FrameIo(a), token)
        assertEquals(1, c.audioStart(AudioSource.DEFAULT, silent = true, expected = true))
        assertArrayEquals(byteArrayOf(AudioSource.DEFAULT.code.toByte()), asked.single().payload)
    }

    @Test fun anOlderAppHearsNothingOfSilence() {
        val engine = AudioEngine(devices, silence) { now }
        val old = object : ServerActions by actions {
            override val audio = engine
        }
        val s = ServerSession(token, old)
        val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 1, ByteArray(32)))
        val ok = s.onFrame(h)
        s.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 1, ok.payload.copyOfRange(1, 33))))
        assertEquals(MsgType.AUDIO_STARTED, s.onFrame(Frame(MsgType.AUDIO_START, 1, byteArrayOf(1))).type)
        assertTrue(silence.owners.isEmpty())
        silence.state = PhoneSilence(mic = true, ear = true, takenBack = true)
        assertEquals(0, s.onFrame(Frame(MsgType.AUDIO_IO, 2)).payload[5].toInt())
        engine.stop()
    }

    @Test fun thePumpAsksForSilenceAndTellsOfIt() {
        for (silent in listOf(true, false)) {
            val told = CopyOnWriteArrayList<PhoneSilence>()
            val asked = CopyOnWriteArrayList<Boolean>()
            val mic = PhoneSilence(mic = true)
            val answers = listOf(PhoneSilence.NONE, mic, mic, PhoneSilence(takenBack = true)).iterator()
            val server = object : AudioRequests {
                override fun audioStart(source: AudioSource, silent: Boolean, expected: Boolean) = 1.also { asked += silent }
                override fun audioIo(frames: List<ByteArray>) =
                    if (answers.hasNext()) AudioWire.Answer(0, 2, false, emptyList(), answers.next()) else AudioWire.Answer(0, 0, true, emptyList())
                override fun audioStop() = Unit
            }
            val callbacks = object : CallAudioPort.Callbacks {
                override fun onDownlink(index: Long, frame: ByteArray) = Unit
                override fun nextUplink(): ByteArray? = null
                override fun onSilence(state: PhoneSilence) {
                    told += state
                }
                override fun onClosed() = Unit
            }
            val methods = ArrayList<Int>()
            AudioPump(server, AudioSource.DEFAULT, callbacks, silent, onMethod = { methods += it }).run()
            assertEquals("the way in is told once", listOf(1), methods)
            assertEquals(listOf(silent), asked)
            assertEquals(listOf(mic, PhoneSilence(takenBack = true), PhoneSilence.NONE), told)
        }
    }

    /** From the iPhone's wish on, and through the session. */
    @Test fun aCallThatIsTakenIsToldToTheSilence() {
        val log = CopyOnWriteArrayList<String>()
        val silence = object : CallSilence {
            override val state = PhoneSilence.NONE
            override fun take(agoMs: Long) { log += "take $agoMs" }
            override fun call(active: Boolean) { log += "call $active" }
            override fun drop() { log += "drop" }
            override fun hold(owner: Any) { log += "hold" }
            override fun release(owner: Any) { log += "release" }
        }
        val devices = FakeDevices().apply { canInject = false }
        val engine = AudioEngine(devices, silence) { now }
        val server = object : ServerActions by actions {
            override val audio = engine
        }
        val (a, b) = MemoryLink.pair(500)
        val serving = thread(isDaemon = true) { ServerSession(token, server).run(FrameIo(b)) }
        val c = ClientSession.open(FrameIo(a), token)
        c.audioTake(300)
        c.audioTake(1_000_000)
        c.audioTake(-5)
        c.audioCall(false)
        c.audioCall(true)
        c.audioCall(null)
        assertEquals(listOf("take 300", "take 65535", "take 0", "call false", "call true", "drop"), log)
        assertTrue("nothing is opened for it", devices.opened.isEmpty())
        log.clear()
        c.audioStart(AudioSource.DEFAULT, silent = true, expected = true)
        assertEquals("nobody could be heard, so nobody is silenced", listOf("hold", "release", "drop"), log)
        c.close()
        serving.join(5_000)
        assertEquals("and the end of the session is the end of it", true, "drop" in log.drop(3))
    }

    @Test fun anOlderServerIsNotToldOfTakenCalls() {
        val (a, b) = MemoryLink.pair(500)
        val asked = CopyOnWriteArrayList<Frame>()
        thread(isDaemon = true) {
            val io = FrameIo(b)
            val hello = io.read(5_000)!!
            val nonce = ByteArray(32)
            io.write(Frame(MsgType.HELLO_OK, 0, byteArrayOf(5) + nonce + Handshake.serverProof(token, hello.payload, 5, nonce)))
            io.read(5_000)
            io.write(Frame(MsgType.READY, 0))
            while (true) asked += io.read(5_000) ?: break
        }
        val c = ClientSession.open(FrameIo(a), token)
        c.audioTake(1)
        c.audioCall(null)
        assertTrue(asked.isEmpty())
        c.close()
        for (type in listOf(MsgType.AUDIO_TAKE, MsgType.AUDIO_CALL)) {
            val old = ServerSession(token, actions)
            val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 5, ByteArray(32)))
            val ok = old.onFrame(h)
            old.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 5, ok.payload.copyOfRange(1, 33))))
            assertEquals(MsgType.ERROR, old.onFrame(Frame(type, 1, ByteArray(type.payload.first))).type)
        }
    }

    @Test fun quietSoundKeepsWhatIsFinerThan16Bit() {
        val samples = FloatArray(320) { (0.0004 * kotlin.math.sin(it * 0.3)).toFloat() } // about -68 dBFS
        val frame = ByteArray(AudioWire.FRAME_BYTES)
        assertEquals(7, Doubling.pack(samples, frame))
        val back = DoubleArray(320) { ((frame[2 * it].toInt() and 0xff) or (frame[2 * it + 1].toInt() shl 8)) / 128.0 / 32_768 }
        assertTrue(samples.indices.all { kotlin.math.abs(samples[it] - back[it]) <= 0.51 / 32_768 / 128 })
        for ((peak, times) in listOf(1f to 0, 0.5f to 0, 0.26f to 0, 0.25f to 1, 0.01f to 5, 3f to 0, 0f to 7)) {
            samples.fill(peak)
            assertEquals("$peak", times, Doubling.pack(samples, frame))
        }
        samples.fill(3f)
        Doubling.pack(samples, frame)
        assertEquals("too loud is as loud as it goes", 32_767, sample(frame))
        samples.fill(Float.NaN)
        Doubling.pack(samples, frame)
        assertEquals(0, sample(frame))
        // On the way: doubled to a new app, as it was to an older one.
        val a = AudioWire.Answer(3, 0, false, listOf(loud(6_400), loud(-100)), doubled = listOf(5, 0))
        val b = AudioWire.Answer.decode(a.encode())!!
        assertEquals(listOf(5, 0), b.doubled)
        assertEquals(6_400, sample(b.frames[0]))
        val c = AudioWire.Answer.decode(a.encode(5), 5)!!
        assertEquals(listOf(0, 0), c.doubled)
        assertEquals(listOf(200, -100), c.frames.map(::sample))
        val bad = a.encode().also { it[it.size - 1] = 8 }
        assertNull(AudioWire.Answer.decode(bad))
        assertNull(AudioWire.Answer.decode(a.encode().copyOf(AudioWire.HEADER_BYTES + 641 + 100)))
    }

    /** The peak of what is captured, as the silence and the numbers hear it: before it was doubled. */
    @Test fun theLevelOfEachFrameIsTold() {
        val levels = CopyOnWriteArrayList<Int>()
        val silence = object : CallSilence {
            override val state = PhoneSilence.NONE
            override fun hold(owner: Any) = Unit
            override fun release(owner: Any) = Unit
            override fun level(db: Int) { levels += db }
        }
        val doubling = object : CallAudioDevices by devices {
            override fun openCapture(source: AudioSource): CallAudioDevices.Capture {
                val plain = devices.openCapture(source)
                return object : CallAudioDevices.Capture by plain {
                    override val doubled = 5
                }
            }
        }
        val engine = AudioEngine(doubling, silence) { now }
        engine.start(AudioSource.DEFAULT, silent = true)
        devices.captured.put(loud(32_767 / 2))
        eventually("heard") { levels.isNotEmpty() }
        assertEquals(-36, levels.single())
        engine.stop()
    }

    @Test fun thePumpLevelsTheVoiceAndRemembersIt() {
        for (silent in listOf(true, false)) {
            val remembered = ArrayList<Double>()
            val out = ArrayList<Int>()
            var round = 0
            val server = object : AudioRequests {
                override fun audioStart(source: AudioSource, silent: Boolean, expected: Boolean) = 1
                override fun audioIo(frames: List<ByteArray>): AudioWire.Answer {
                    round++
                    // Words of -50 dBFS and pauses.
                    val frame = loud(if (round % 25 < 15) (if (round % 2 == 0) 104 else 96) else 3)
                    return AudioWire.Answer(round.toLong(), 2, round >= 1_000, listOf(frame), PhoneSilence(mic = silent, ear = silent))
                }
                override fun audioStop() = Unit
            }
            val callbacks = object : CallAudioPort.Callbacks {
                override fun onDownlink(index: Long, frame: ByteArray) { out += sample(frame) }
                override fun nextUplink(): ByteArray? = null
                override fun onClosed() = Unit
            }
            AudioPump(server, AudioSource.DEFAULT, callbacks, silent, expected = true, startDb = 30.0, onLevel = { remembered += it }).run()
            assertTrue("${out.takeLast(100).max()}", out.takeLast(100).max() > 9_000)
            assertEquals("$out", if (silent) 30.0 else 0.0, 20 * kotlin.math.log10(out.first() / 96.0), 1.0)
            assertEquals("only of a silent phone", if (silent) 1 else 0, remembered.size)
            if (silent) assertEquals(42.0, remembered.single(), 2.5)
        }
    }

    @Test fun aCallIsPreparedWithoutOpeningAnything() {
        val engine = AudioEngine(devices, silence) { now }
        devices.call = false
        val server = object : ServerActions by actions {
            override val audio = engine
        }
        val (a, b) = MemoryLink.pair(500)
        thread(isDaemon = true) { ServerSession(token, server).run(FrameIo(b)) }
        ClientSession.open(FrameIo(a), token).audioPrepare()
        assertEquals(1, silence.prepared)
        assertTrue(devices.opened.isEmpty() && silence.owners.isEmpty())
    }

    @Test fun anOlderServerIsNotAskedToPrepare() {
        val (a, b) = MemoryLink.pair(500)
        val asked = CopyOnWriteArrayList<Frame>()
        thread(isDaemon = true) {
            val io = FrameIo(b)
            val hello = io.read(5_000)!!
            val nonce = ByteArray(32)
            io.write(Frame(MsgType.HELLO_OK, 0, byteArrayOf(3) + nonce + Handshake.serverProof(token, hello.payload, 3, nonce)))
            io.read(5_000)
            io.write(Frame(MsgType.READY, 0))
            io.read(5_000)?.let { asked += it }
        }
        val c = ClientSession.open(FrameIo(a), token)
        c.audioPrepare()
        assertTrue(asked.isEmpty())
        c.close()
        val old = ServerSession(token, actions)
        val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 3, ByteArray(32)))
        val ok = old.onFrame(h)
        old.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 3, ok.payload.copyOfRange(1, 33))))
        assertEquals(MsgType.ERROR, old.onFrame(Frame(MsgType.AUDIO_PREPARE, 1)).type)
    }

    private fun loud(sample: Int) = ByteArray(AudioWire.FRAME_BYTES) { i -> (sample shr (8 * (i % 2))).toByte() }
    private fun sample(frame: ByteArray) = (frame[0].toInt() and 0xff) or (frame[1].toInt() shl 8)

    /** The app's part of one round after another, against a server that always has room for [room]. */
    private fun pumped(knobs: () -> PumpKnobs, rounds: Int, meter: SoundMeter? = null, clock: () -> Long = { 0 }, room: Int = 0): Pair<List<List<ByteArray>>, List<ByteArray>> {
        val up = ArrayList<List<ByteArray>>()
        val down = ArrayList<ByteArray>()
        var round = 0
        val server = object : AudioRequests {
            override fun audioStart(source: AudioSource, silent: Boolean, expected: Boolean) = 1
            override fun audioIo(frames: List<ByteArray>): AudioWire.Answer {
                up += frames
                return AudioWire.Answer(round.toLong(), room, ++round >= rounds, listOf(loud(-4_000)))
            }
            override fun audioStop() = Unit
        }
        val callbacks = object : CallAudioPort.Callbacks {
            override fun onDownlink(index: Long, frame: ByteArray) {
                down += frame
            }
            override fun nextUplink(): ByteArray = loud(1_000)
            override fun onClosed() = Unit
        }
        AudioPump(server, AudioSource.DEFAULT, callbacks, meter = meter, knobsNow = knobs, nowMs = clock).run()
        return up to down
    }

    @Test fun withoutKnobsSoundPassesAsItIs() {
        val (up, down) = pumped({ PumpKnobs() }, 3)
        assertTrue(up.flatten().all { it.contentEquals(loud(1_000)) } && down.all { it.contentEquals(loud(-4_000)) })
        assertEquals("two wait in the server", 2, up.first().size)
        assertEquals(PumpKnobs(), PumpKnobs.now { null })
        assertEquals(PumpKnobs.TARGET, PumpKnobs().target)
    }

    @Test fun eachDirectionHasItsGain() {
        val (up, down) = pumped({ PumpKnobs(uplinkDb = 6, downlinkDb = -6) }, 3)
        assertEquals(1_995, sample(up.first().first()))
        assertEquals(-2_005, sample(down.first()))
        assertEquals("the gain is not applied twice", 1_995, sample(up.last().last()))
    }

    @Test fun knobsAreTakenOnceASecond() {
        var time = 0L
        var asked = 0
        val (up, _) = pumped({ PumpKnobs(uplinkDb = if (asked++ == 0) 0 else 12) }, 10, clock = { time += 300; time })
        assertEquals(3, asked)
        assertEquals(1_000, sample(up.first().first()))
        assertEquals(3_981, sample(up.last().first()))
    }

    @Test fun oneFrameWaitsIfWanted() {
        assertEquals(listOf(1), pumped({ PumpKnobs(target = 1) }, 3).first.map { it.size }.distinct())
        assertEquals("one is there already", listOf(0), pumped({ PumpKnobs(target = 1) }, 3, room = 1).first.drop(1).map { it.size }.distinct())
        assertEquals(listOf(1), pumped({ PumpKnobs(target = 2) }, 3, room = 1).first.drop(1).map { it.size }.distinct())
    }

    @Test fun knobsOfTheDebugProperties() {
        fun knobs(vararg of: Pair<String, Int>) = PumpKnobs.now { of.toMap()[it] }
        assertEquals(PumpKnobs(9, -3, 1), knobs("uplink_db" to 9, "downlink_db" to -3, "pump_target" to 1))
        assertEquals("nothing that hurts", PumpKnobs(18, -12, 2), knobs("uplink_db" to 99, "downlink_db" to -99, "pump_target" to 7))
        assertEquals(PumpKnobs(), knobs("pump_target" to 0))
    }

    @Test fun theLoudestOfEachDirectionIsMeasured() {
        val lines = ArrayList<String>()
        pumped({ PumpKnobs(uplinkDb = 6) }, 3, SoundMeter("app", everyMs = 0) { lines += it })
        for (part in listOf("up_db=-30", "up_out_db=-24", "down_db=-18", "down_out_db=-18", "knobs=6/0/2")) assertTrue("$part in ${lines.last()}", " $part" in lines.last())
    }

    // --- The messages ---

    @Test fun answers() {
        val a = AudioWire.Answer.decode(AudioWire.Answer(0xfffffff0L, 3, true, listOf(frame(1), frame(2))).encode())!!
        assertEquals(listOf(0xfffffff0L, 3, true, 2), listOf(a.index, a.queued, a.ended, a.frames.size))
        assertArrayEquals(frame(2), a.frames[1])
        for (bad in listOf(ByteArray(5), ByteArray(7), ByteArray(6 + 639), ByteArray(6 + 6 * 640), ByteArray(6).also { it[5] = 16 })) assertNull(AudioWire.Answer.decode(bad))
        assertThrows(IllegalArgumentException::class.java) { AudioWire.join(List(6) { frame(0) }) }
        assertThrows(IllegalArgumentException::class.java) { AudioWire.join(listOf(ByteArray(639))) }
        assertNull(AudioWire.split(ByteArray(641), 0))
        assertEquals(0, AudioWire.split(ByteArray(0), 0)!!.size)
    }

    // --- Through the session ---

    private val token = Handshake.randomBytes(32)
    private val actions = FakeActions()

    private fun client(): ClientSession {
        val (a, b) = MemoryLink.pair(500)
        thread(isDaemon = true) { ServerSession(token, actions).run(FrameIo(b)) }
        return ClientSession.open(FrameIo(a), token)
    }

    private class Sound(private val says: Iterator<ByteArray> = emptyList<ByteArray>().iterator()) : CallAudioPort.Callbacks {
        val heard = CopyOnWriteArrayList<Pair<Long, Int>>()
        val ended = AtomicInteger()
        override fun onDownlink(index: Long, frame: ByteArray) {
            heard += index to frame[0].toInt()
        }

        @Synchronized
        override fun nextUplink() = if (says.hasNext()) says.next() else null
        override fun onClosed() {
            ended.incrementAndGet()
        }
    }

    private fun pump(c: ClientSession, sound: Sound, broken: () -> Unit = {}) =
        AudioPump(c, AudioSource.DEFAULT, sound, knobsNow = { PumpKnobs(level = false) }, onBroken = broken).also { thread(isDaemon = true, block = it::run) }

    @Test fun pumpMovesAudioThroughTheSession() {
        val sound = Sound((1..50).map { frame(it) }.iterator())
        val p = pump(client(), sound)
        eventually("started") { actions.devices.open.get() == 2 }
        for (i in 1..40) {
            actions.devices.captured.put(frame(i))
            actions.devices.room.put(Unit)
            Thread.sleep(10)
        }
        eventually("heard ${sound.heard.size}") { sound.heard.size == 40 }
        assertEquals((1..40).map { (it - 1).toLong() to it }, sound.heard)
        eventually("injected") { actions.devices.injected.size == 40 }
        val said = actions.devices.injected.map { it[0].toInt() }.filter { it != 0 }
        assertEquals("nothing lost, nothing twice", (1..said.size).toList(), said)
        assertTrue("${said.size}", said.size > 25)
        p.close()
        eventually("closed") { sound.ended.get() == 1 }
        assertEquals(0, actions.devices.open.get())
        assertEquals("the pings still work on the same session", listOf<String>(), actions.calls)
    }

    @Test fun pumpEndsWithTheCallAndIsRefusedOutsideOne() {
        val c = client()
        var broken = 0
        val first = Sound()
        pump(c, first) { broken++ }
        eventually("started") { actions.devices.open.get() == 2 }
        actions.devices.call = false
        eventually("ended") { first.ended.get() == 1 }
        val second = Sound()
        pump(c, second) { broken++ }
        eventually("refused") { second.ended.get() == 1 }
        assertEquals(0, broken)
        c.ping()
    }

    @Test fun theEndOfTheSessionEndsAudio() {
        val c = client()
        val sound = Sound()
        var broken = false
        pump(c, sound) { broken = true }
        eventually("started") { actions.devices.open.get() == 2 }
        val began = System.nanoTime()
        c.close()
        eventually("devices closed") { actions.devices.open.get() == 0 }
        assertTrue("by the session, not by the 2 s of silence", System.nanoTime() - began < 1_000_000_000)
        eventually("ended") { sound.ended.get() == 1 && broken }
    }

    @Test fun aPumpClosedBeforeItStartsTouchesNothing() {
        val sound = Sound()
        val p = AudioPump(client(), AudioSource.DEFAULT, sound)
        p.close()
        p.run()
        assertEquals(1, sound.ended.get())
        assertTrue(actions.devices.opened.isEmpty())
    }

    @Test fun brokenRequestsEndTheSession() {
        fun refused(f: Frame): ErrorCode {
            val s = ServerSession(token, actions)
            val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 1, ByteArray(32)))
            val ok = s.onFrame(h)
            s.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 1, ok.payload.copyOfRange(1, 33))))
            return RemoteError.of(s.onFrame(f)).code.also { assertEquals(ServerSession.State.CLOSED, s.state) }
        }
        assertEquals(ErrorCode.BAD_FRAME, refused(Frame(MsgType.AUDIO_IO, 1, ByteArray(641))))
        assertEquals(ErrorCode.BAD_FRAME, refused(Frame(MsgType.AUDIO_START, 1, byteArrayOf(0))))
        assertEquals(ErrorCode.BAD_FRAME, refused(Frame(MsgType.AUDIO_START, 1, byteArrayOf(5))))
        assertEquals("not in protocol 1", ErrorCode.BAD_FRAME, refused(Frame(MsgType.AUDIO_START, 1, byteArrayOf(1, 1))))
        assertThrows(IllegalArgumentException::class.java) { Frame(MsgType.AUDIO_IO, 1, ByteArray(6 * 640)) }
    }

    @Test fun audioHasItsOwnRateLimit() {
        val clock = FakeClock()
        val s = ServerSession(token, actions, nowMs = clock.read)
        val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 1, ByteArray(32)))
        val ok = s.onFrame(h)
        s.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(token, h.payload, 1, ok.payload.copyOfRange(1, 33))))
        repeat(Wire.MAX_AUDIO_PER_SECOND) { assertEquals(MsgType.AUDIO_IO_OK, s.onFrame(Frame(MsgType.AUDIO_IO, it)).type) }
        repeat(Wire.MAX_REQUESTS_PER_SECOND) { assertEquals(MsgType.PONG, s.onFrame(Frame(MsgType.PING, it)).type) }
        assertEquals(ErrorCode.TOO_MANY_REQUESTS, RemoteError.of(s.onFrame(Frame(MsgType.AUDIO_IO, 1))).code)
    }
}
