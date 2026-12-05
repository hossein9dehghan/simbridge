package dev.simbridge.remote.audio

import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.audio.PcmCodec
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.link.TransportKind.GATT
import dev.simbridge.protocol.link.TransportKind.TCP
import dev.simbridge.remote.FakeLoop
import dev.simbridge.remote.link.AudioConnection
import dev.simbridge.remote.link.AudioListener
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.PhoneFeatures
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** A SIM phone that speaks audio.md on two ways, in fake time. What goes wrong can be switched on for each way. */
private class FakeWays(private val loop: FakeLoop, var features: Int = PhoneFeatures.TWO_WAYS or PhoneFeatures.USE) : SoundWays {
    class Way {
        var isOpen = true
        var delayMs = 5L

        /** Nothing arrives any more, and nobody says so. */
        var isDead = false

        /** The transport takes nothing any more. */
        var isStalled = false
        var roundTripMs = 20L
        var refuses = false
    }

    inner class Connection(val over: TransportKind, val listener: AudioListener) : AudioConnection {
        override val kind = if (over == GATT) TransportKind.L2CAP else TCP
        override var isOpen = true
        override var waitingBytes = 0
        var flows = false
        var isStarted = false
        var got = 0L
        var lastGot = AudioMessage.MAX_INDEX
        var reports = false
        private val way get() = all.getValue(over)

        override fun send(message: ByteArray): Boolean {
            if (!isOpen) return false
            waitingBytes += message.size
            written(message)
            return true
        }

        private fun written(message: ByteArray) {
            if (way.isStalled) return loop.later(50) { if (isOpen) written(message) }.let {}
            loop.later(1) {
                waitingBytes -= message.size
                if (!way.isDead) loop.later(way.delayMs) { if (!way.isDead) phone(this, message) }
                listener.onWritten(this)
            }
        }

        fun receive(message: ByteArray) {
            if (!way.isDead) loop.later(way.delayMs) { if (isOpen && !way.isDead) listener.onMessage(this, message) }
        }

        override fun close() {
            if (!isOpen) return
            isOpen = false
            connections -= this
            loop.post { listener.onClosed(this) }
        }
    }

    val all = mapOf(TCP to Way(), GATT to Way())
    val connections = ArrayList<Connection>()

    /** What came to the phone, the first copy of each index: when. */
    val heard = LinkedHashMap<Long, Long>()
    val joins = ArrayList<TransportKind>()
    val stops = ArrayList<TransportKind>()
    val preferred = ArrayList<TransportKind?>()
    val moved = ArrayList<TransportKind>()
    val hurried = ArrayList<Boolean>()
    val asked = ArrayList<TransportKind>()
    var speaks = true
    private var index = 0L
    private val recent = ArrayDeque<Pair<Long, ByteArray>>()
    private var timer: Loop.Timer? = null

    private fun phone(connection: Connection, message: ByteArray) {
        when (val m = AudioMessage.parse(message)) {
            is AudioMessage.Start -> if (all.getValue(connection.over).refuses) connection.close() else {
                connection.flows = true
                connection.isStarted = true
                connection.receive(message)
            }
            is AudioMessage.Join -> {
                connection.isStarted = true
                joins += connection.over
                connection.receive(message)
            }
            is AudioMessage.Flow -> {
                connection.reports = true
                if (m.on && !connection.flows) recent.forEach { (i, frame) -> connection.receive(AudioMessage.media(i, frame)) }
                connection.flows = m.on
            }
            is AudioMessage.Media -> {
                connection.got++
                connection.lastGot = m.index
                heard.putIfAbsent(m.index, loop.nowMs())
            }
            AudioMessage.Stop -> {
                stops += connection.over
                connection.close()
            }
            null -> error("broken")
        }
    }

    fun begin() = tick(0)

    /** 20 ms of the call. */
    private fun tick(n: Int) {
        timer = loop.later(20) {
            if (speaks) {
                val frame = Pcm.bytes(ShortArray(Pcm.SAMPLES) { 1_000 })
                recent.addLast(index to frame)
                if (recent.size > 8) recent.removeFirst()
                // Without a way that flows, every other one does.
                if (connections.none { it.flows }) connections.filter { it.isStarted }.forEach { it.flows = true }
                connections.filter { it.flows }.forEach { it.receive(AudioMessage.media(index, frame)) }
                index++
            }
            if (n % 25 == 0) connections.filter { it.reports && it.flows }.forEach { it.receive(AudioMessage.report(it.lastGot, it.got, 0)) }
            tick(n + 1)
        }
    }

    fun end() = timer?.cancel()

    override val ways get() = all.filterValues { it.isOpen }.keys
    override val activeWay get() = listOf(TCP, GATT).firstOrNull { it in ways }
    override var mayMove = true
    override fun knows(feature: Int) = features and feature != 0
    override fun ping(kind: TransportKind, done: (Long?) -> Unit) {
        val way = all.getValue(kind)
        loop.later(if (way.isDead) 1_500 else way.roundTripMs) { done(if (way.isDead) null else way.roundTripMs) }
    }

    override fun signal(done: (Int?) -> Unit) = done(-60)
    override fun ask(kind: TransportKind, withinMs: Long, done: (Boolean) -> Unit) {
        asked += kind
        val way = all.getValue(kind)
        loop.later(if (way.isDead) withinMs else way.roundTripMs) {
            if (way.isDead) {
                way.isOpen = false
                connections.filter { it.over == kind }.forEach { it.close() }
            }
            done(!way.isDead)
        }
    }

    override fun prefer(kind: TransportKind?) {
        preferred += kind
    }

    override fun soundMoved(kind: TransportKind) {
        moved += kind
    }

    override fun hurry(on: Boolean) {
        hurried += on
    }

    override fun openAudio(kind: TransportKind, listener: AudioListener, done: (AudioConnection?) -> Unit) {
        val way = all.getValue(kind)
        if (!way.isOpen) return done(null)
        loop.later(20) {
            if (way.isDead) return@later
            if (!way.isOpen) done(null) else done(Connection(kind, listener).also { connections += it })
        }
    }
}

class TwoWaysTest {
    private val loop = FakeLoop()
    private val ways = FakeWays(loop)
    private val carrier = SoundCarrier(loop, ways) { PcmCodec }
    private var sound: CallSound? = null
    private var opened = 0
    private var endedByPhone: Boolean? = null
    private var isMuted = false
    private var said = 0
    private var silent = 0
    private var microphone: Loop.Timer? = null

    private fun open(): SoundChannel {
        ways.begin()
        carrier.open("call") {
            opened++
            sound = it
            it?.onEnded = { byPhone -> endedByPhone = byPhone }
        }
        loop.advance(300)
        speak()
        return sound as SoundChannel
    }

    /** The microphone and the speaker, every 20 ms. */
    private fun speak() {
        microphone = loop.later(20) {
            sound?.send(Pcm.bytes(ShortArray(Pcm.SAMPLES) { 500 }), isMuted)
            said++
            val heard = sound?.playout() ?: Pcm.silence
            if (Pcm.samples(heard).all { it.toInt() == 0 }) silent++
            speak()
        }
    }

    /** The longest hole in what the phone heard, in ms, from this index on. */
    private fun longestHole(): Long = ways.heard.keys.sorted().zipWithNext().maxOf { (a, b) -> (b - a - 1) * 20 }

    @After
    fun over() {
        microphone?.cancel()
        ways.end()
        sound?.stop()
        loop.advance(2_000)
        assertTrue(ways.connections.isEmpty())
    }

    @Test
    fun oneWay() {
        ways.all.getValue(GATT).isOpen = false
        val channel = open()
        loop.advance(10_000)
        assertEquals(TCP, channel.way)
        assertEquals(1, ways.connections.size)
        assertEquals(WayReason.ONLY_WAY, carrier.sound!!.reason)
        assertEquals(WayLevel.STRONG, carrier.sound!!.level)
        assertEquals(0, longestHole())
        assertTrue("only until the buffer is full: $silent", silent < 12)
        val n = channel.numbers
        assertTrue(n.sent > 490 && n.received > 480 && n.dropped == 0 && n.gaps == 0)
        sound!!.stop()
        loop.advance(400)
        assertEquals(listOf(TCP), ways.stops)
        assertEquals(false, endedByPhone)
        assertNull(carrier.sound)
    }

    @Test
    fun aSecondWayWaitsWithoutFrames() {
        val channel = open()
        loop.advance(1_000)
        assertTrue("not at once", ways.joins.isEmpty())
        loop.advance(3_000)
        assertEquals(listOf(GATT), ways.joins)
        assertEquals(setOf(TCP), channel.flowing)
        assertEquals(setOf(TCP, GATT), channel.open)
        assertEquals(0L, ways.connections.first { it.over == GATT }.got)
        assertEquals(listOf(true), ways.hurried)
        loop.advance(20_000)
        assertEquals(TCP, channel.way)
        assertFalse(carrier.sound!!.isDoubled)
    }

    @Test
    fun whenWifiDiesWithoutAWordTheSoundGoesOn() {
        val channel = open()
        loop.advance(10_000)
        val silentBefore = silent
        ways.all.getValue(TCP).isDead = true
        loop.advance(5_000)
        assertEquals(GATT, channel.way)
        assertFalse(channel.isEnded)
        assertTrue("hole of ${longestHole()} ms towards the phone", longestHole() <= 100)
        assertTrue("silence of ${(silent - silentBefore) * 20} ms here", silent - silentBefore <= 10)
        assertTrue(TCP in ways.asked)
        assertEquals(listOf(GATT), ways.moved)
        assertEquals(WayReason.OTHER_STALLED, carrier.sound!!.reason)
    }

    @Test
    fun whenWifiIsLostTheSoundGoesOn() {
        val channel = open()
        loop.advance(10_000)
        ways.all.getValue(TCP).isOpen = false
        ways.connections.first { it.over == TCP }.close()
        loop.advance(1_000)
        assertEquals(GATT, channel.way)
        assertEquals(WayReason.OTHER_LOST, carrier.sound!!.reason)
        assertNull(endedByPhone)
        assertTrue("hole of ${longestHole()} ms", longestHole() <= 60)
        assertEquals("control goes by its own rule then", listOf<TransportKind?>(null), ways.preferred)
    }

    @Test
    fun aWayThatTakesNothingIsLeftAndComesBack() {
        val channel = open()
        loop.advance(10_000)
        val tcp = ways.all.getValue(TCP)
        tcp.isStalled = true
        loop.advance(3_000)
        assertEquals(GATT, channel.way)
        assertEquals(GATT, ways.preferred.last())
        assertTrue("hole of ${longestHole()} ms", longestHole() <= 100)
        tcp.isStalled = false
        loop.advance(5_000)
        assertEquals("not at the first good moment", GATT, channel.way)
        loop.advance(30_000)
        assertEquals(TCP, channel.way)
        assertEquals(WayReason.BETTER, carrier.sound!!.reason)
        assertNull(ways.preferred.last())
        assertEquals(setOf(TCP), channel.flowing)
    }

    @Test
    fun anOlderPhoneHasOneWay() {
        ways.features = 0
        val channel = open()
        loop.advance(20_000)
        assertTrue(ways.joins.isEmpty())
        assertEquals(listOf(false), ways.connections.map { it.reports })
        ways.all.getValue(TCP).isDead = true
        loop.advance(3_000)
        assertTrue(channel.isEnded)
        assertEquals(false, endedByPhone)
        // Opened again, it is the other one.
        sound = null
        carrier.open("call") { sound = it }
        loop.advance(2_000)
        assertEquals(GATT, sound!!.way)
    }

    @Test
    fun theStopOfThePhoneEndsAll() {
        val channel = open()
        loop.advance(5_000)
        ways.connections.first { it.over == GATT }.receive(AudioMessage.stop())
        loop.advance(100)
        assertTrue(channel.isEnded)
        assertEquals(true, endedByPhone)
        assertTrue(ways.connections.isEmpty())
        assertEquals(Pcm.BYTES, channel.playout().size)
    }

    @Test
    fun mutedFramesAreNotSentAndTheTimeCounts() {
        open()
        loop.advance(2_000)
        isMuted = true
        loop.advance(100)
        val before = ways.heard.size
        val last = ways.heard.keys.max()
        loop.advance(3_000)
        assertTrue(ways.heard.size - before <= 1)
        isMuted = false
        loop.advance(100)
        assertTrue("the index went on", ways.heard.keys.first { it > last + 10 } - last in 145..165)
    }

    @Test
    fun thePhoneThatLostAWayIsFollowedAtOnce() {
        val channel = open()
        loop.advance(5_000)
        // Its side of TCP is gone; this side does not know yet, and frames come on the other one.
        ways.connections.first { it.over == TCP }.flows = false
        ways.connections.first { it.over == GATT }.flows = true
        loop.advance(200)
        assertTrue(GATT in channel.flowing)
        loop.advance(3_000)
        assertTrue("hole of ${longestHole()} ms", longestHole() <= 60)
    }

    @Test
    fun thePhoneRefuses() {
        ways.all.values.forEach { it.refuses = true }
        ways.begin()
        carrier.open("call") {
            opened++
            sound = it
        }
        loop.advance(10_000)
        assertEquals(1, opened)
        assertNull(sound)
    }

    @Test
    fun aDeadWayAtTheBeginning() {
        ways.all.getValue(TCP).isDead = true
        ways.begin()
        carrier.open("call") {
            opened++
            sound = it
        }
        loop.advance(4_000)
        assertEquals(1, opened)
        assertNotNull(sound)
        assertEquals(GATT, sound!!.way)
    }

    @Test
    fun givenUpWhileItOpens() {
        ways.begin()
        val giveUp = carrier.open("call") {
            opened++
            sound = it
        }
        loop.advance(10)
        giveUp()
        loop.advance(5_000)
        assertEquals(0, opened)
        assertTrue(ways.connections.isEmpty())
    }

    @Test
    fun aPhoneThatIsQuietIsNoFaultOfTheWay() {
        val channel = open()
        loop.advance(5_000)
        ways.speaks = false
        loop.advance(20_000)
        assertEquals(TCP, channel.way)
        assertFalse(channel.isEnded)
        assertTrue(ways.moved.isEmpty())
    }

    @Test
    fun theMessagesOfThisSideAreThoseOfTheSpec() {
        val media = AudioMessage.media(0x01020304, byteArrayOf(9))
        assertEquals(0x01020304, ByteBuffer.wrap(media, 1, 4).getInt())
    }
}

/** The rules alone; the same cases as the iPhone's. */
class WayChooserTest {
    private fun way(score: Double = 100.0, isOpen: Boolean = true, flowing: Boolean = false, ready: Boolean = flowing, silence: Long? = null, possible: Boolean = true, predicted: Double = score) =
        WayChooser.Way(WaySample(score = score, predicted = predicted, isFlowing = flowing, isReady = ready, silence = silence), isOpen, possible)

    private fun WayChooser.at(now: Long, tcp: WayChooser.Way, gatt: WayChooser.Way) = decide(mapOf(TCP to tcp, GATT to gatt), now)

    @Test
    fun aStallBringsHelpAtOnceAndAChangeOnlyWithReasonsThatLast() {
        val chooser = WayChooser(TCP, 0)
        assertEquals(setOf(TCP), chooser.at(0, way(flowing = true), way()).flowing)
        assertEquals(setOf(TCP, GATT), chooser.at(100, way(40.0, flowing = true, silence = 200), way()).flowing)
        assertEquals(TCP, chooser.at(200, way(40.0, flowing = true, silence = 300), way(flowing = true)).primary)
        val moved = chooser.at(600, way(20.0, flowing = true, silence = 700), way(flowing = true))
        assertEquals(GATT, moved.primary)
        assertEquals(WayReason.OTHER_STALLED, moved.moved)
        assertEquals(setOf(GATT), moved.flowing)
    }

    @Test
    fun helpEndsWhenItWasNotNeeded() {
        val chooser = WayChooser(TCP, 0)
        chooser.at(0, way(70.0, flowing = true), way(95.0))
        assertEquals(setOf(TCP, GATT), chooser.at(50, way(90.0, flowing = true), way(95.0, flowing = true)).flowing)
        assertEquals(setOf(TCP), chooser.at(2_100, way(90.0, flowing = true), way(95.0, flowing = true)).flowing)
        assertEquals("not again at once", setOf(TCP), chooser.at(2_200, way(70.0, flowing = true), way(95.0)).flowing)
    }

    @Test
    fun aMistakeMakesTheProofLonger() {
        val chooser = WayChooser(GATT, 0)
        fun returns(from: Long): Long? {
            var t = from
            while (t < from + 100_000) {
                if (TCP in chooser.at(t, way(), way(flowing = true)).flowing) return t - from
                t += 50
            }
            return null
        }
        assertEquals(10_000L, returns(0))
        assertEquals(TCP, chooser.at(10_500, way(flowing = true), way(flowing = true)).primary)
        // It had to be taken back.
        chooser.at(11_000, way(20.0, isOpen = false), way())
        assertEquals(GATT, chooser.primary)
        val again = returns(11_050)!!
        assertTrue("$again", again >= 20_000)
    }

    @Test
    fun bothBad() {
        val chooser = WayChooser(TCP, 0)
        for (t in 0L..1_500 step 50) chooser.at(t, way(30.0, flowing = true, silence = 200), way(30.0, flowing = true))
        assertTrue(chooser.isBothWeak)
        assertEquals(setOf(TCP, GATT), chooser.at(1_600, way(30.0, flowing = true), way(30.0, flowing = true)).flowing)
    }

    @Test
    fun theBatterySaverOpensNoSecondWay() {
        val chooser = WayChooser(TCP, 0).apply { isSaving = true }
        assertNull(chooser.at(5_000, way(flowing = true), way(isOpen = false)).opens)
        assertEquals(GATT, chooser.at(5_050, way(50.0, flowing = true), way(isOpen = false)).opens)
    }

    @Test
    fun whatAWayIsWorth() {
        val meter = WayMeter(TCP)
        meter.opened()
        meter.flows(true, 0)
        for (i in 0L until 100) meter.arrived(i, true, (i / 3 + 1) * 60)
        assertEquals("groups of 60 ms are not jitter", 100.0, meter.sample(true, 2_040).score, 1.0)
        meter.pinged(1_000)
        assertTrue(meter.sample(true, 2_040).score < 60)
        meter.pinged(null)
        meter.pinged(null)
        assertEquals(WayLevel.BAD, meter.sample(true, 2_600).level)
        assertEquals(560L, meter.sample(true, 2_600).silence)
        assertNull("the phone says nothing anywhere", meter.sample(false, 2_600).silence)
    }
}
