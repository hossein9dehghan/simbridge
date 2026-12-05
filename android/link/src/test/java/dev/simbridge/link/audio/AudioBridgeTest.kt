package dev.simbridge.link.audio

import dev.simbridge.link.eventually
import dev.simbridge.protocol.link.AudioSession
import dev.simbridge.protocol.link.CloseReason
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CallState.State
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

class FakeAudioSession(override val kind: TransportKind = TransportKind.TCP, override val peerStaticKey: ByteArray = ByteArray(65)) : AudioSession {
    val sent = CopyOnWriteArrayList<ByteArray>()
    @Volatile override var isOpen = true
    override fun send(frame: ByteArray) = isOpen.also { if (it) sent += frame }
    override fun close() {
        isOpen = false
    }
}

class AudioBridgeTest {
    private val executor = ScheduledThreadPoolExecutor(1)
    private var now = 0L
    private var ready = true
    private val streams = CopyOnWriteArrayList<Stream>()
    private val events = CopyOnWriteArrayList<AudioBridge.Event>()
    private val silences = CopyOnWriteArrayList<PhoneSilence>()
    private val carried = CopyOnWriteArrayList<String?>()

    private class Stream(val callbacks: CallAudioPort.Callbacks) : AutoCloseable {
        @Volatile var closed = false
        override fun close() {
            closed = true
        }
    }

    private val port = CallAudioPort { c -> Stream(c).also { streams += it } }
    private val bridge = AudioBridge(executor, LinkClock { now }, port = { if (ready) port else null }, observer = { events += it }, tellSilence = { silences += it }, tellCarried = { carried += it })
    private val pcm = ByteArray(640) { 5 }

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun sync() = executor.submit {}.get(5, TimeUnit.SECONDS)
    private fun call(state: State, id: String = "c") {
        bridge.onCall(CallState.newBuilder().setCallId(id).setState(state).build())
        sync()
    }

    private fun open(kind: TransportKind = TransportKind.TCP) = FakeAudioSession(kind).also { s ->
        executor.submit { bridge.onAudioOpened(s) }.get()
    }

    private fun FakeAudioSession.says(message: ByteArray) = apply {
        executor.submit { bridge.onAudioFrame(this, message) }.get()
        sync()
    }

    private fun started(id: String = "c"): FakeAudioSession {
        call(State.ACTIVE, id)
        return open().says(AudioMessage.start(0, id))
    }

    @Test
    fun `START is answered with the same START and connects both directions`() {
        val s = started()
        assertArrayEquals(AudioMessage.start(0, "c"), s.sent.single())
        val run = streams.single().callbacks
        run.onDownlink(7, pcm)
        run.onDownlink(8, pcm)
        run.onDownlink(11, pcm)
        eventually { s.sent.size == 4 }
        val media = s.sent.drop(1).map { AudioMessage.parse(it) as AudioMessage.Media }
        assertEquals(listOf(0L, 1L, 4L), media.map { it.index })
        assertArrayEquals(pcm, media[0].frame)
        for (i in 2L..4L) s.says(AudioMessage.media(i, ByteArray(640) { i.toByte() }))
        assertEquals(listOf(2, 3, 4), List(3) { run.nextUplink()!![0].toInt() })
        assertEquals("concealed", 2, run.nextUplink()!![0].toInt())
        run.nextUplink()
        assertNull(run.nextUplink())
        assertEquals(listOf(AudioBridge.Event.STARTED), events)
    }

    @Test
    fun `while muted nothing of the iPhone is heard, whatever it sends`() {
        val s = started()
        val run = streams.single().callbacks
        bridge.setMuted("c", true)
        bridge.setMuted("another", true)
        for (i in 0L..9L) s.says(AudioMessage.media(i, ByteArray(640) { 7 }))
        repeat(2) { assertNull(run.nextUplink()) }
        bridge.setMuted("c", false)
        sync()
        assertEquals("and the sound is in step", 7, run.nextUplink()!![0].toInt())
        bridge.setMuted("c", true)
        sync()
        assertNull(run.nextUplink())
        call(State.ENDED)
        call(State.ACTIVE) // the id lives only once, but a mute must not outlive it
        val again = open().says(AudioMessage.start(0, "c"))
        for (i in 0L..9L) again.says(AudioMessage.media(i, ByteArray(640) { 8 }))
        assertEquals(8, streams.last().callbacks.nextUplink()!![0].toInt())
    }

    @Test
    fun `what the port says of this phone's silence counts until it ends`() {
        val silent = PhoneSilence(mic = true, ear = true)
        val s = started()
        val first = streams.single().callbacks
        first.onSilence(silent)
        sync()
        assertEquals(listOf(silent), silences)
        val other = open(TransportKind.TCP).says(AudioMessage.start(0, "c"))
        first.onSilence(silent)
        sync()
        assertEquals("a port that was let go says nothing", listOf(silent, PhoneSilence.NONE), silences)
        streams.last().callbacks.onSilence(silent)
        streams.last().callbacks.onClosed()
        sync()
        assertEquals(PhoneSilence.NONE, silences.last())
        assertTrue(other.isOpen && s !== other)
    }

    @Test
    fun `numbers of a connection, and nothing else`() {
        val lines = CopyOnWriteArrayList<String>()
        val bridge = AudioBridge(executor, LinkClock { now }, port = { port }, meters = { SoundMeter("link", everyMs = 0) { lines += it } })
        bridge.onCall(CallState.newBuilder().setCallId("c").setState(State.ACTIVE).setAddress("+15550100").build())
        val s = FakeAudioSession()
        executor.submit { bridge.onAudioOpened(s) }.get()
        executor.submit { bridge.onAudioFrame(s, AudioMessage.start(0, "c")) }.get()
        sync()
        streams.single().callbacks.onDownlink(0, pcm)
        eventually { lines.isNotEmpty() }
        val line = lines.first()
        assertTrue(line, Regex("link( [a-z_]+=(TCP|\\d+))+").matches(line))
        for (name in listOf("sent=1", "late=0", "via=TCP", "held_ms=0", "target_ms=60", "concealed=0")) assertTrue(line, " $name" in line)
    }

    @Test
    fun `refused at START`() {
        call(State.ACTIVE)
        call(State.HOLDING, "held")
        for ((kind, message) in listOf(
            TransportKind.TCP to AudioMessage.start(0, "other"),
            TransportKind.TCP to AudioMessage.start(0, "held"),
            TransportKind.TCP to AudioMessage.start(1, "c"),
            TransportKind.L2CAP to AudioMessage.start(0, "c"),
            TransportKind.TCP to AudioMessage.media(0, pcm),
            TransportKind.TCP to AudioMessage.stop(),
            TransportKind.TCP to ByteArray(0),
        )) {
            val s = open(kind).says(message)
            assertFalse(s.isOpen)
            assertTrue(s.sent.isEmpty())
        }
        ready = false
        assertFalse(open().says(AudioMessage.start(0, "c")).isOpen)
        assertTrue(streams.isEmpty())
    }

    @Test
    fun `broken rules close an open connection`() {
        for (bad in listOf(
            AudioMessage.start(0, "c"), byteArrayOf(9), AudioMessage.media(5, pcm), AudioMessage.media(4, pcm),
            AudioMessage.media(6, ByteArray(639)), AudioMessage.media(6, ByteArray(641)),
        )) {
            val s = started().says(AudioMessage.media(5, pcm))
            assertTrue(s.isOpen)
            assertFalse(s.says(bad).isOpen)
            assertTrue(streams.last().closed)
            assertEquals("no STOP after a violation", 1, s.sent.size)
        }
    }

    @Test
    fun `the index may start anywhere and be the largest`() {
        val s = started().says(AudioMessage.media(0xfffffffeL, pcm)).says(AudioMessage.media(0xffffffffL, pcm))
        assertTrue(s.isOpen)
        assertFalse(s.says(AudioMessage.media(0, pcm)).isOpen)
    }

    @Test
    fun `a START before Android reports the answer waits for it`() {
        call(State.RINGING)
        val s = open().says(AudioMessage.start(0, "c"))
        assertTrue(s.isOpen && s.sent.isEmpty())
        call(State.ACTIVE)
        assertEquals(1, s.sent.size)
        assertEquals(1, streams.size)

        call(State.RINGING, "d")
        val never = open().says(AudioMessage.start(0, "d"))
        call(State.ENDED, "d")
        assertFalse(never.isOpen)
        assertTrue(never.sent.isEmpty())

        call(State.RINGING, "e")
        assertFalse("MEDIA before our START", open().says(AudioMessage.start(0, "e")).says(AudioMessage.media(0, pcm)).isOpen)
    }

    @Test
    fun `dialling is heard too`() {
        call(State.DIALING)
        assertEquals(1, open().says(AudioMessage.start(0, "c")).sent.size)
        assertEquals(1, streams.size)
    }

    @Test
    fun `the end of the call sends STOP and closes`() {
        val s = started()
        call(State.ENDED)
        eventually { !s.isOpen }
        assertArrayEquals(AudioMessage.stop(), s.sent.last())
        assertTrue(streams.single().closed)
        assertNull(streams.single().callbacks.nextUplink())
        streams.single().callbacks.onDownlink(1, pcm)
        assertEquals(2, s.sent.size)
        assertEquals(listOf(AudioBridge.Event.STARTED, AudioBridge.Event.STOPPED), events)
    }

    @Test
    fun `a call that goes on on this phone has no sound for the iPhone, until it comes back`() {
        val s = started()
        bridge.onCall(CallState.newBuilder().setCallId("c").setState(State.ACTIVE).setOnPhone(true).build())
        eventually { !s.isOpen }
        assertArrayEquals(AudioMessage.stop(), s.sent.last())
        assertTrue(streams.single().closed)
        assertEquals(PhoneSilence.NONE, silences.last())
        assertEquals(listOf("c", null), carried)
        streams.single().callbacks.onClosed()
        val again = open().says(AudioMessage.start(0, "c"))
        assertFalse(again.isOpen)
        assertTrue(again.sent.isEmpty())
        assertTrue("another call is not meant", started("d").isOpen)
        call(State.ACTIVE)
        assertTrue(open().says(AudioMessage.start(0, "c")).isOpen)
    }

    @Test
    fun `a START that waits for the answer is closed when the call is given to this phone`() {
        call(State.RINGING)
        val s = open().says(AudioMessage.start(0, "c"))
        bridge.onCall(CallState.newBuilder().setCallId("c").setState(State.ACTIVE).setOnPhone(true).build())
        sync()
        assertFalse(s.isOpen)
        assertTrue(streams.isEmpty())
    }

    @Test
    fun `STOP and a lost connection end it`() {
        assertFalse(started().says(AudioMessage.stop()).isOpen)
        assertTrue(streams[0].closed)
        val s = started()
        s.isOpen = false
        executor.submit { bridge.onAudioClosed(s, CloseReason.PEER_CLOSED) }.get()
        assertTrue(streams[1].closed)
    }

    @Test
    fun `on hold the sound is another call's`() {
        val s = started()
        call(State.HOLDING)
        assertTrue(streams.single().closed && s.isOpen)
        streams.single().callbacks.onClosed()
        Thread.sleep(AudioBridge.RETRY_MS + 200)
        sync()
        assertEquals(1, streams.size)
        call(State.ACTIVE)
        assertEquals(2, streams.size)
    }

    @Test
    fun `with two calls the sound follows the one that talks, and nothing goes to the other`() {
        val first = started("a")
        for (i in 0L..5L) first.says(AudioMessage.media(i, ByteArray(640) { 1 }))
        call(State.RINGING, "b")
        assertFalse("a call that waits changes nothing", streams[0].closed)
        call(State.HOLDING, "a")
        call(State.ACTIVE, "b")
        assertTrue("nobody speaks into the other call", streams.single().closed)
        val second = open().says(AudioMessage.start(0, "b"))
        eventually { !first.isOpen }
        assertArrayEquals(AudioMessage.stop(), first.sent.last())
        assertNull("what the iPhone sent to the first call", streams[1].callbacks.nextUplink())
        streams[1].callbacks.onDownlink(0, pcm)
        eventually { second.sent.size == 2 }
        assertFalse("a START on the one on hold", open().says(AudioMessage.start(0, "a")).isOpen)
        call(State.HOLDING, "b")
        call(State.ACTIVE, "a")
        val again = open().says(AudioMessage.start(0, "a"))
        eventually { !second.isOpen }
        assertTrue(again.isOpen && streams[1].closed && !streams[2].closed)
        assertEquals(listOf("a", null, "b", null, "a"), carried)
    }

    @Test
    fun `a port that ends is opened again, and media time goes on`() {
        val s = started()
        streams[0].callbacks.onDownlink(0, pcm)
        eventually { s.sent.size == 2 }
        now = 1_000
        streams[0].callbacks.onClosed()
        eventually { streams.size == 2 }
        streams[0].callbacks.onDownlink(1, pcm) // too late
        streams[1].callbacks.onDownlink(0, pcm)
        eventually { s.sent.size == 3 }
        assertEquals(50L, (AudioMessage.parse(s.sent[2]) as AudioMessage.Media).index)
        ready = false
        streams[1].callbacks.onClosed()
        Thread.sleep(AudioBridge.RETRY_MS * 2)
        ready = true
        eventually { streams.size == 3 }
    }

    @Test
    fun `the newest connection has the sound`() {
        val old = started()
        val new = open().says(AudioMessage.start(0, "c"))
        eventually { !old.isOpen }
        assertArrayEquals(AudioMessage.stop(), old.sent.last())
        assertTrue(new.isOpen && streams[0].closed && !streams[1].closed)
    }

    // ------------------------------------------------------------ two ways

    private fun joined(with: FakeAudioSession = started()): Pair<FakeAudioSession, FakeAudioSession> =
        with to open(TransportKind.L2CAP).says(AudioMessage.join(1, "c"))

    private fun FakeAudioSession.media() = sent.mapNotNull { AudioMessage.parse(it) as? AudioMessage.Media }.map { it.index }

    @Test
    fun `JOIN is answered, changes nothing, and FLOW begins with the last 160 ms`() {
        val (tcp, ble) = joined()
        assertArrayEquals(AudioMessage.join(1, "c"), ble.sent.single())
        assertTrue(tcp.isOpen && ble.isOpen)
        assertEquals("the port is the same", 1, streams.size)
        val run = streams.single().callbacks
        for (i in 0L..9L) {
            run.onDownlink(i, pcm)
            eventually { tcp.media().size == i.toInt() + 1 }
        }
        assertTrue(ble.media().isEmpty())
        ble.says(AudioMessage.flow(true))
        eventually { ble.media() == (2L..9L).toList() }
        run.onDownlink(10, pcm)
        eventually { ble.media().last() == 10L && tcp.media().last() == 10L }
        // The same again is nothing new.
        ble.says(AudioMessage.flow(true))
        tcp.says(AudioMessage.flow(false))
        run.onDownlink(11, pcm)
        eventually { ble.media().last() == 11L }
        assertEquals(10L, tcp.media().last())
        tcp.says(AudioMessage.flow(true))
        eventually { tcp.media().last() == 11L }
        assertEquals("no frame twice on one way", tcp.media().distinct(), tcp.media())
        assertEquals(listOf(AudioBridge.Event.STARTED), events)
        assertEquals(listOf("c"), carried)
    }

    @Test
    fun `what comes on two ways is heard once`() {
        val (tcp, ble) = joined()
        ble.says(AudioMessage.flow(true))
        val opus = OpusCodec.encoder().encode(ByteArray(640))!!
        for (i in 0L..4L) tcp.says(AudioMessage.media(i, ByteArray(640) { 7 }))
        for (i in 2L..6L) ble.says(AudioMessage.media(i, opus))
        val run = streams.single().callbacks
        // Seven are held, three are wanted: it begins with the newest of them.
        assertEquals("from TCP", 7, run.nextUplink()!![639].toInt())
        repeat(2) { assertEquals("the other way goes on", 640, run.nextUplink()!!.size) }
        assertEquals(0L, bridge.stats()!!.concealed)
        assertEquals(3L, bridge.stats()!!.twice)
        assertTrue(tcp.isOpen && ble.isOpen)
    }

    @Test
    fun `the way that carries ends, and the other one carries at once`() {
        val (tcp, ble) = joined()
        val run = streams.single().callbacks
        for (i in 0L..2L) run.onDownlink(i, pcm)
        eventually { tcp.media().size == 3 }
        tcp.isOpen = false
        executor.submit { bridge.onAudioClosed(tcp, CloseReason.PEER_CLOSED) }.get()
        eventually { ble.media() == listOf(0L, 1L, 2L) }
        assertFalse(streams.single().closed)
        run.onDownlink(3, pcm)
        eventually { ble.media().last() == 3L }
        assertEquals("no end, no second port", 1, streams.size)
        assertEquals(listOf(AudioBridge.Event.STARTED), events)
        ble.says(AudioMessage.stop())
        assertTrue(streams.single().closed)
        assertEquals(listOf(AudioBridge.Event.STARTED, AudioBridge.Event.STOPPED), events)
        assertEquals(listOf("c", null), carried)
    }

    @Test
    fun `STOP on one way leaves the other, and the end of the call ends both`() {
        val (tcp, ble) = joined()
        tcp.says(AudioMessage.stop())
        assertFalse(tcp.isOpen)
        assertTrue(ble.isOpen)
        val again = open().says(AudioMessage.join(0, "c"))
        assertTrue(again.isOpen)
        call(State.ENDED)
        eventually { !ble.isOpen && !again.isOpen }
        assertArrayEquals(AudioMessage.stop(), ble.sent.last())
        assertArrayEquals(AudioMessage.stop(), again.sent.last())
    }

    @Test
    fun `a JOIN that does not fit is closed, and the first way is not touched`() {
        assertFalse("nothing to join", open(TransportKind.L2CAP).says(AudioMessage.join(1, "c")).isOpen)
        val first = started()
        for (bad in listOf(AudioMessage.join(0, "c"), AudioMessage.join(1, "d"), AudioMessage.join(9, "c"), AudioMessage.flow(true))) {
            assertFalse(open(TransportKind.L2CAP).says(bad).isOpen)
        }
        val stranger = FakeAudioSession(TransportKind.L2CAP, ByteArray(65) { 1 })
        executor.submit { bridge.onAudioOpened(stranger) }.get()
        assertFalse("another iPhone's", stranger.says(AudioMessage.join(1, "c")).isOpen)
        assertTrue(first.isOpen && !streams.single().closed)
        val ble = open(TransportKind.L2CAP).says(AudioMessage.join(1, "c"))
        for (bad in listOf(AudioMessage.join(1, "c"), byteArrayOf(5), byteArrayOf(5, 2), byteArrayOf(5, 0, 0), AudioMessage.report(0, 0, 0))) {
            val one = open(TransportKind.L2CAP).says(AudioMessage.join(1, "c"))
            assertTrue(one.isOpen)
            assertFalse(one.says(bad).isOpen)
        }
        assertTrue(first.isOpen && ble.isOpen)
        bridge.onCall(CallState.newBuilder().setCallId("c").setState(State.ACTIVE).setOnPhone(true).build())
        eventually { !first.isOpen && !ble.isOpen }
        assertFalse(open(TransportKind.L2CAP).says(AudioMessage.join(1, "c")).isOpen)
    }

    @Test
    fun `whoever sent FLOW hears how its sound comes`() {
        val s = started().says(AudioMessage.media(4, pcm))
        Thread.sleep(AudioBridge.REPORT_MS + 100)
        assertEquals("an iPhone that does not know it gets none", 1, s.sent.size)
        s.says(AudioMessage.flow(true)).says(AudioMessage.media(5, pcm))
        eventually { s.sent.size == 2 }
        assertArrayEquals(byteArrayOf(6, 0, 0, 0, 5, 0, 0, 0, 2, 0, 0, 0, 0), s.sent.last())
        val (_, ble) = joined(s)
        ble.says(AudioMessage.flow(true))
        eventually { ble.sent.size >= 2 }
        assertArrayEquals(byteArrayOf(6, -1, -1, -1, -1, 0, 0, 0, 0, 0, 0, 0, 0), ble.sent[1])
    }

    @Test
    fun `on hold the second way waits too`() {
        val (tcp, ble) = joined()
        call(State.HOLDING)
        assertTrue(tcp.isOpen && ble.isOpen && streams.single().closed)
        val more = open().says(AudioMessage.join(0, "c"))
        assertTrue(more.isOpen)
        call(State.ACTIVE)
        assertEquals(2, streams.size)
    }

    @Test
    fun `a new START takes it all`() {
        val (tcp, ble) = joined()
        val new = open().says(AudioMessage.start(0, "c"))
        eventually { !tcp.isOpen && !ble.isOpen }
        assertTrue(new.isOpen)
        assertTrue(streams[0].closed && !streams[1].closed)
    }

    @Test
    fun `wrong sizes from the port are dropped`() {
        val s = started()
        streams.single().callbacks.onDownlink(0, ByteArray(10))
        streams.single().callbacks.onDownlink(1, pcm)
        eventually { s.sent.size == 2 }
        assertEquals(640, (AudioMessage.parse(s.sent[1]) as AudioMessage.Media).frame.size)
    }
}
