package dev.simbridge.link.harness

import dev.simbridge.link.AudioRemote
import dev.simbridge.link.Remote
import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.audio.OpusDecoder
import dev.simbridge.link.audio.OpusEncoder
import dev.simbridge.link.audio.Voice
import dev.simbridge.link.eventually
import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.Fragmenter
import dev.simbridge.protocol.link.PairUrl
import dev.simbridge.protocol.link.Preface
import dev.simbridge.protocol.link.Reassembler
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.Envelope
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The iPhone's side of a control session over [RadioBridge]'s GATT. */
internal class BleRemote(port: Int, private val mtu: Int, key: SoftwareKeyAgreement, responderKey: ByteArray) : AutoCloseable {
    private val socket = Socket("127.0.0.1", port)
    private val output = DataOutputStream(socket.getOutputStream().buffered())
    private val accepted = LinkedBlockingQueue<Boolean>()
    private val messages = LinkedBlockingQueue<ByteArray>()
    private val fragmenter = Fragmenter()
    private val session: Session

    @Volatile
    var isOpen = true
        private set

    init {
        socket.tcpNoDelay = true
        thread(isDaemon = true) {
            val input = DataInputStream(socket.getInputStream().buffered())
            val reassembler = Reassembler { 65_536 }
            try {
                while (true) {
                    val op = input.readByte().toInt().toChar()
                    val value = ByteArray(input.readInt()).also(input::readFully)
                    if (op == 'w') accepted.put(value[0].toInt() == 1) else reassembler.add(value)?.let(messages::put)
                }
            } catch (_: IOException) {
                isOpen = false
            }
        }
        op('M', byteArrayOf((mtu shr 8).toByte(), mtu.toByte()))
        op('N', byteArrayOf(1))
        val i = Initiator(key, responderKey, HandshakeMode.RESUME, null)
        write(i.clientHello())
        i.readServerHello(read())
        val fin = i.readServerFinished(read())
        session = fin.session
        write(fin.clientFinished)
    }

    private fun op(op: Char, value: ByteArray) {
        output.writeByte(op.code)
        output.writeInt(value.size)
        output.write(value)
        output.flush()
    }

    private fun write(message: ByteArray) = fragmenter.split(message, minOf(mtu - 3, 512)).forEach {
        op('W', it)
        assertTrue(accepted.poll(20, TimeUnit.SECONDS)!!)
    }

    private fun read() = checkNotNull(messages.poll(20, TimeUnit.SECONDS)) { "nothing came" }

    fun receive(): Envelope = Envelope.parseFrom(session.opener(Channel.CONTROL).open(read()))

    fun receiveUntil(match: (Envelope) -> Boolean): Envelope {
        while (true) receive().let { if (match(it)) return it }
    }

    fun send(build: Envelope.Builder.() -> Unit) =
        write(session.sealer(Channel.CONTROL).seal(Envelope.newBuilder().setRequestId(1).apply(build).build().toByteArray()))

    override fun close() = socket.close()
}

/** Calls over Bluetooth, with loopback sockets in the place of the radio: Opus over L2CAP, and what happens when a transport is lost. */
class BleCallTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val harness = LinkHarness(autoPair = true) { lines += it }
    private val key = SoftwareKeyAgreement.generate()
    private val open = ArrayList<AutoCloseable>()
    private lateinit var url: PairUrl

    @After
    fun tearDown() {
        open.asReversed().forEach { it.close() }
        harness.close()
    }

    private fun <T : AutoCloseable> T.kept() = also { open += it }
    private fun field(name: String) = lines.last { it.startsWith("RADIO ") }.split(' ').first { it.startsWith("$name=") }.substringAfter('=').toInt()

    private fun wifi(mode: HandshakeMode = HandshakeMode.RESUME) = Remote(harness.port, key, url.responderStatic).connect(mode, url.pairingSecret.takeIf { mode == HandshakeMode.PAIR }).kept()
    private fun ble() = BleRemote(field("gatt"), 185, key, url.responderStatic).kept()
    private fun sound(kind: String) = AudioRemote(if (kind == "l2cap") field("l2cap") else harness.port, key, url.responderStatic).kept()

    private fun paired(): Remote {
        eventually { lines.any { it.startsWith("PAIR_URL ") } }
        url = checkNotNull(PairUrl.parse(lines.first { it.startsWith("PAIR_URL ") }.removePrefix("PAIR_URL ")))
        return wifi(HandshakeMode.PAIR).also { r -> r.receiveUntil { it.hasDeviceStatus() } }
    }

    private lateinit var callId: String

    private fun calls(): String {
        val before = lines.count { it.startsWith("CALLS") }
        harness.command("calls")
        eventually { lines.count { it.startsWith("CALLS") } > before }
        return lines.last { it.startsWith("CALLS") }.removePrefix("CALLS").trim()
    }

    private fun AudioRemote.start(codec: Int, id: String) = apply {
        send(AudioMessage.start(codec, id))
        assertArrayEquals(AudioMessage.start(codec, id), receive())
    }

    private fun AudioRemote.media(): AudioMessage.Media? = receive()?.let { AudioMessage.parse(it) as? AudioMessage.Media }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000

    private fun soundLine(): Map<String, Int> {
        val before = lines.count { it.startsWith("SOUND ") }
        harness.command("sound")
        eventually { lines.count { it.startsWith("SOUND ") } > before }
        return lines.last { it.startsWith("SOUND ") }.removePrefix("SOUND ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
    }

    private fun begin(): Pair<Remote, BleRemote> {
        val wifi = paired()
        val ble = ble()
        eventually { "EVENT opened GATT" in lines }
        harness.command("ring")
        callId = wifi.receiveUntil { it.hasCallState() }.callState.callId
        return wifi to ble
    }

    private fun answered() {
        harness.command("audio on")
        harness.command("sound tone")
        harness.command("answer")
        eventually { calls().startsWith("ACTIVE") }
    }

    @Test
    fun `Opus over L2CAP in both directions`() {
        begin()
        answered()
        val a = sound("l2cap").start(1, callId)
        val speaker = thread {
            val e = OpusEncoder()
            val began = System.nanoTime()
            for (i in 0L until 150) {
                a.send(AudioMessage.media(i, e.encode(FakeSound.tone(i))!!))
                Thread.sleep(maxOf(0L, (i + 1) * 20 - ms(began)))
            }
        }
        val d = OpusDecoder()
        val media = List(120) { a.media()!! }
        assertTrue(media.zipWithNext().all { (x, y) -> y.index > x.index })
        assertTrue(media.all { it.frame.size in 1..200 })
        val heard = media.map { d.decode(it.frame)!! }
        assertEquals("440 Hz at -12 dBFS", Voice.rms(FakeSound.tone(0)), Voice.rms(heard[60]), 1_500.0)
        val s = soundLine()
        assertTrue("$s", s.getValue("level") in -14..-10 && s.getValue("played") > 80 && s.getValue("undecodable") == 0)
        speaker.join()
        // No frame of the codec, but of an allowed length: concealed, and the connection stays.
        a.send(AudioMessage.media(200, ByteArray(40) { -1 }))
        for (i in 201L until 220) a.send(AudioMessage.media(i, byteArrayOf(0x4b, 0)))
        eventually { soundLine().getValue("undecodable") > 0 }
        assertNotNull(a.media())
        harness.command("hangup")
        var last: ByteArray? = null
        while (true) last = a.receive() ?: break
        assertArrayEquals(AudioMessage.stop(), last)
        assertFalse(lines.any { it.startsWith("ERROR") })
    }

    @Test
    fun `the codec follows the transport`() {
        begin()
        answered()
        for ((kind, codec) in listOf("l2cap" to 0, "tcp" to 1, "l2cap" to 2)) {
            val a = sound(kind)
            a.send(AudioMessage.start(codec, callId))
            assertNull("$kind $codec", a.receive())
        }
        // L2CAP carries audio only.
        Socket("127.0.0.1", field("l2cap")).use { s ->
            s.soTimeout = 20_000
            s.getOutputStream().write(byteArrayOf(Preface.CONTROL))
            assertEquals(-1, s.getInputStream().read())
        }
        // An Opus frame is 1 to 1275 bytes.
        for (bad in listOf(AudioMessage.media(0, ByteArray(1276)), byteArrayOf(2, 0, 0, 0, 0))) {
            val a = sound("l2cap").start(1, callId)
            a.send(bad)
            while (a.receive() != null) Unit
        }
        harness.command("sound codec opus")
        eventually { lines.any { it.startsWith("CODEC opus") } }
        val a = sound("tcp").start(1, callId)
        assertTrue(a.media()!!.frame.size < 200)
        harness.command("sound codec pcm")
        eventually { lines.any { it.startsWith("CODEC pcm") } }
        assertEquals(640, sound("tcp").start(0, callId).media()!!.frame.size)
        assertEquals("ACTIVE/2", calls())
    }

    /** C-04 and C-05: the call is not touched, and the sound goes on as soon as the iPhone opens it elsewhere. */
    @Test
    fun `a lost transport does not end the call, and the other one takes the sound at once`() {
        val (_, ble) = begin()
        answered()
        val before = calls()
        val a = sound("tcp").start(0, callId)
        repeat(30) { assertEquals(640, a.media()!!.frame.size) }

        // Wi-Fi is gone.
        harness.command("cut wifi")
        while (a.receive() != null) Unit
        var since = System.nanoTime()
        val b = sound("l2cap").start(1, callId)
        assertTrue(b.media()!!.frame.size < 200)
        println("HANDOVER wifi to ble: ${ms(since)} ms from the attempt to the first frame")
        assertTrue(ms(since) < 2_000)
        repeat(30) { b.media()!! }
        assertEquals("not touched", before, calls())
        assertTrue(ble.isOpen)

        // It is back, and then Bluetooth is gone.
        harness.command("mend wifi")
        eventually { lines.any { it == "REACH wifi=true ble=true" } }
        val again = wifi()
        assertEquals(CallState.State.ACTIVE, again.receiveUntil { it.hasCallSnapshot() }.callSnapshot.callsList.single().state)
        repeat(30) { b.media()!! }
        harness.command("cut ble")
        while (b.receive() != null) Unit
        since = System.nanoTime()
        val c = sound("tcp").start(0, callId)
        assertEquals(640, c.media()!!.frame.size)
        println("HANDOVER ble to wifi: ${ms(since)} ms from the attempt to the first frame")
        assertTrue(ms(since) < 2_000)
        assertEquals("not touched", before, calls())
        eventually { "EVENT closed GATT PEER_CLOSED" in lines }

        // Bluetooth comes back by itself, without touching the sound.
        harness.command("mend ble")
        eventually { lines.count { it == "REACH wifi=true ble=true" } == 2 }
        assertEquals(callId, ble().receiveUntil { it.hasCallSnapshot() }.callSnapshot.callsList.single().callId)
        repeat(30) { assertEquals(640, c.media()!!.frame.size) }
        harness.command("hangup")
        assertEquals(CallState.State.ENDED, again.receiveUntil { it.hasCallState() }.callState.state)
    }

    /** The phone has not noticed yet that Wi-Fi is gone: nothing is closed, nothing is read. */
    @Test
    fun `the sound moves while the old connection still seems to be open`() {
        begin()
        answered()
        val old = sound("tcp").start(0, callId)
        repeat(10) { old.media()!! }
        val since = System.nanoTime()
        val new = sound("l2cap").start(1, callId)
        new.media()!!
        println("HANDOVER of a silent connection: ${ms(since)} ms from the attempt to the first frame")
        assertTrue(ms(since) < 2_000)
        while (old.receive() != null) Unit
        repeat(30) { new.media()!! }
        assertEquals("EVENT audio closed TCP LOCAL_CLOSE", lines.last { it.startsWith("EVENT audio closed") })
        assertTrue(calls().startsWith("ACTIVE"))
    }

    /** Without any control session the sound stops, as transport.md says, and the call still goes on. */
    @Test
    fun `both transports lost`() {
        begin()
        answered()
        val before = calls()
        val a = sound("l2cap").start(1, callId)
        a.media()!!
        harness.command("cut wifi")
        harness.command("cut ble")
        while (a.receive() != null) Unit
        assertEquals(before, calls())
        harness.command("mend ble")
        eventually { lines.any { it == "REACH wifi=false ble=true" } }
        assertEquals(CallState.State.ACTIVE, ble().receiveUntil { it.hasCallSnapshot() }.callSnapshot.callsList.single().state)
        sound("l2cap").start(1, callId).media()!!
    }

    private class Row(val count: Int, val skipped: Long, val delay: List<Long>) {
        fun at(share: Double) = delay[((delay.size - 1) * share).toInt()]
        override fun toString() = "frames=$count skipped=$skipped extra delay ms: median=${at(0.5)} p95=${at(0.95)} max=${at(1.0)}"
    }

    /** Frames from the phone over [ms], and how much later than without any limit they came. */
    private fun measure(a: AudioRemote, ms: Long, base: Long): Row {
        val began = System.nanoTime()
        val delays = ArrayList<Long>()
        var last = -1L
        var skipped = 0L
        while (ms(began) < ms) {
            val m = a.media()!!
            delays += System.nanoTime() / 1_000_000 - m.index * CallAudioPort.FRAME_MS - base
            if (last >= 0) skipped += m.index - last - 1
            last = m.index
        }
        return Row(delays.size, skipped, delays.sorted())
    }

    /**
     * What the pacing does on a slow radio. The stand-in gives one packet of the MTU per connection event, which is less
     * than a real radio gives, and hides nothing: no retransmission, no other traffic.
     */
    @Test
    fun `on a slow radio sound is dropped, not collected`() {
        begin()
        answered()
        harness.command("sound pieces 3") // as on the test phone
        val a = sound("l2cap").start(1, callId)
        repeat(20) { a.media()!! }
        val base = (1..60).minOf { a.media()!!.let { m -> System.nanoTime() / 1_000_000 - m.index * CallAudioPort.FRAME_MS } }
        fun run(bytes: Int, interval: Int): Row {
            harness.command(if (bytes == 0) "radio off" else "radio $bytes $interval")
            measure(a, 1_500, base) // settles
            return measure(a, 2_500, base).also { println("PACING $bytes bytes every $interval ms: $it") }
        }
        run(0, 0)
        val wide = run(512, 30)
        assertTrue("$wide", wide.skipped <= 5 && wide.at(0.95) < 250)
        val half = run(182, 15)
        assertTrue("$half", half.skipped <= 5 && half.at(0.95) < 250)
        run(182, 30)
        val narrow = run(20, 15) // a quarter of what it takes
        assertTrue("$narrow", narrow.skipped > 60 && narrow.at(0.95) < 1_000)
        val after = run(512, 30)
        assertTrue("$after", after.skipped <= 5 && after.at(0.5) < 250)
        harness.command("radio stall 1000")
        val stalled = measure(a, 2_500, base)
        println("PACING a stall of 1 s: $stalled")
        assertTrue("$stalled", stalled.skipped in 25..65)
        val end = measure(a, 1_000, base)
        println("PACING after the stall: $end")
        assertTrue("$end", end.skipped <= 5 && end.at(0.5) < 250)
    }
}
