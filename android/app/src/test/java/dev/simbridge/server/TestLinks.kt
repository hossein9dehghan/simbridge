package dev.simbridge.server

import java.net.SocketTimeoutException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Two ends of an in-memory connection. */
internal class MemoryLink(private val chunk: Int) : ByteLink {
    lateinit var peer: MemoryLink
    private val incoming = LinkedBlockingQueue<ByteArray>()
    private var rest = ByteArray(0)
    private var ended = false

    override fun read(buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int {
        if (ended) return -1
        if (rest.isEmpty()) {
            rest = incoming.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw SocketTimeoutException("test")
            if (rest.isEmpty()) {
                ended = true
                return -1
            }
        }
        val n = minOf(len, rest.size, chunk)
        rest.copyInto(buf, off, 0, n)
        rest = rest.copyOfRange(n, rest.size)
        return n
    }

    override fun write(bytes: ByteArray, timeoutMs: Long) {
        if (bytes.isNotEmpty()) peer.incoming.put(bytes.copyOf())
    }

    override fun close() {
        peer.incoming.put(ByteArray(0))
        incoming.put(ByteArray(0))
    }

    companion object {
        fun pair(chunk: Int = Int.MAX_VALUE): Pair<MemoryLink, MemoryLink> {
            val a = MemoryLink(chunk)
            val b = MemoryLink(chunk)
            a.peer = b
            b.peer = a
            return a to b
        }
    }
}

/** Reads from fixed bytes; the clock moves [stepMs] per read. */
internal class ScriptLink(private val data: ByteArray, private val clock: FakeClock, private val stepMs: Long, private val chunk: Int) : ByteLink {
    private var pos = 0
    var largestRead = 0

    override fun read(buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int {
        largestRead = maxOf(largestRead, len)
        if (pos == data.size) return -1
        clock.now += stepMs
        val n = minOf(len, chunk, data.size - pos)
        data.copyInto(buf, off, pos, pos + n)
        pos += n
        return n
    }

    override fun write(bytes: ByteArray, timeoutMs: Long) = Unit
    override fun close() = Unit
}

internal class FakeClock(var now: Long = 1_000_000) {
    val read: () -> Long = { now }
}

internal class FakeActions : ServerActions {
    val calls = mutableListOf<String>()
    var grantFails = false

    override fun status(): Map<String, String> {
        calls += "status"
        return mapOf("uid" to "2000")
    }

    override fun version(): Map<String, String> {
        calls += "version"
        return mapOf("protocol_max" to "1")
    }

    override fun grantSecureSettings() {
        calls += "grant"
        if (grantFails) throw IllegalStateException("pm grant: exit 255")
    }

    override fun grantCallControl() {
        calls += "call control"
        if (grantFails) throw IllegalStateException("appops set: exit 255")
    }

    var messagesAllowed = false
    override fun allowMessages(on: Boolean): Boolean {
        calls += "messages $on"
        if (grantFails) throw IllegalStateException("appops set: exit 255")
        messagesAllowed = on
        return messagesAllowed
    }

    val devices = FakeDevices()
    override val audio = AudioEngine(devices)
    var screenFails = false
    override fun screenOff() {
        calls += "screen off"
        if (screenFails) throw IllegalStateException("in use")
    }

    val hotspot = FakeHotspot()
    override val share = ShareEngine(hotspot, { _, action -> hotspot.queued += action }, { 0 })

    val pan = FakeHotspot()
    override val bluetoothShare = ShareEngine(pan, { _, action -> pan.queued += action }, { 0 })

    val renewWorld = FakeRenewWorld()
    override val renew = RenewEngine(renewWorld, { _, action -> renewWorld.queued += action }, { renewWorld.now }, { renewWorld.wall })

    val phone = FakeControlPhone()
    override val controls = phone.engine()

    val wishes = ArrayList<String>()
    override val silence = object : SilenceControl {
        override fun report() = SilenceReport(ways = mapOf(SilenceReport.TestStep.MUTE to SilenceReport.Known.WORKS))
        override fun wish(wish: SilenceWish, step: SilenceReport.TestStep?, silent: Boolean) {
            wishes += "$wish $step $silent"
        }
    }

    override fun soundNumbers() = "call1 server seconds=5\n"

    override fun stop() {
        calls += "stop"
    }
}

/** Wireless debugging of an invented phone. */
internal class FakeRenewWorld : RenewEngine.World {
    var now = 1_000_000L
    var wireless = true
    var screen = false
    var known: Set<String>? = setOf(KEY)
    var refuses = false
    val log = ArrayList<String>()
    val queued = ArrayList<() -> Unit>()
    var ticket: Pair<String, String>? = null
    override fun wireless() = wireless
    override fun screenOn() = screen

    /** What Android prints as text; empty as on Samsung's Android 17. */
    var ages: Map<String, Long> = emptyMap()
    var wall = 1_795_400_000_000L
    override fun known() = known?.associateWith { ages[it] }

    override fun open(name: String, password: String) {
        log += "open"
        if (refuses) throw SecurityException("no")
        ticket = name to password
    }

    override fun close() {
        log += "close"
    }

    companion object {
        val KEY = "QAAAA" + "b".repeat(690) + "="
    }
}
