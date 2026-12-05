package dev.simbridge.remote.ble

import dev.simbridge.remote.link.Loop
import java.io.InputStream
import java.io.OutputStream

/** Bluetooth of this phone, as far as the link can use it. */
enum class BlePower {
    UNKNOWN,
    UNAVAILABLE,

    /** A permission is missing; before Android 12 that is the location permission, without which Android finds no devices. */
    NO_PERMISSION,

    /** Before Android 12 also location must be on. */
    NO_LOCATION,
    OFF,
    ON,
}

/** Why a connection ended, as far as Android says. */
enum class DisconnectReason { LOCAL, TIMEOUT, REMOTE, BLUETOOTH_OFF, OTHER }

/** A stream over Bluetooth, for sound. Reading and writing block. */
interface ByteStream {
    val input: InputStream
    val output: OutputStream

    /** One write of at most so many bytes is one packet. */
    val maxWrite: Int
    fun close()
}

/**
 * Android's own calls, and nothing else: no state, no decisions. A connection is named by a number that [open] gives and that is never used again, because
 * answers of an old one may come after the next one to the same address was begun. Everything here may throw RuntimeException (a permission was taken away).
 */
interface CentralPort {
    /** From any thread; [QueuedCentral] brings them to the loop. */
    interface Events {
        fun onPower(power: BlePower)
        fun onFound(address: String)

        /** The scan did not start, or ended by itself. */
        fun onScanFailed()
        fun onConnected(handle: Long)
        fun onDisconnected(handle: Long, reason: DisconnectReason)
        fun onMtu(handle: Long, mtu: Int, ok: Boolean)

        /** [ok]: the service and its three characteristics with their properties were found. */
        fun onDiscovered(handle: Long, ok: Boolean)
        fun onRead(handle: Long, value: ByteArray?, ok: Boolean)
        fun onWritten(handle: Long, ok: Boolean)
        fun onSubscribed(handle: Long, ok: Boolean)
        fun onNotified(handle: Long, value: ByteArray)
        fun onSignal(handle: Long, dBm: Int, ok: Boolean)

        /** The other side has another set of services now: everything known of them is void. */
        fun onServicesChanged(handle: Long)
    }

    fun power(): BlePower
    fun begin(events: Events)

    /** Finds devices that advertise our service, also while this phone sleeps. [fast]: somebody waits for it. False: not now. */
    fun startScan(fast: Boolean): Boolean
    fun stopScan()

    /** [direct]: now, for some seconds. Otherwise whenever it comes into reach. Null: not possible. */
    fun open(address: String, direct: Boolean): Long?

    /** Asks for the end of the link; onDisconnected follows, or not. */
    fun disconnect(handle: Long)

    /** Frees it; nothing of it comes any more. */
    fun close(handle: Long)

    // Each of these begins one operation, which ends in its event. False: it did not begin.
    fun requestMtu(handle: Long, mtu: Int): Boolean
    fun discover(handle: Long): Boolean
    fun readInfo(handle: Long): Boolean
    fun subscribe(handle: Long): Boolean
    fun write(handle: Long, value: ByteArray): Boolean
    fun readSignal(handle: Long): Boolean

    /** No answer comes. */
    fun hurry(handle: Long, on: Boolean)

    /** What Android remembers of the services there may be old. */
    fun forgetServices(handle: Long)

    /** Blocks; null: it did not work. */
    fun openL2cap(address: String, psm: Int): ByteStream?
}

/** What [QueuedCentral] reports, in order, on the loop. [id] is an address. */
sealed interface BleEvent {
    class Power(val power: BlePower) : BleEvent
    class Found(val id: String) : BleEvent
    class Connected(val id: String) : BleEvent

    /** It did not come to a connection. */
    class ConnectFailed(val id: String) : BleEvent

    /** Also for every connection when Bluetooth goes off. */
    class Disconnected(val id: String, val reason: DisconnectReason) : BleEvent
    class Notified(val id: String, val value: ByteArray) : BleEvent
}

/**
 * One connection for an address, one operation at a time for a connection (Android drops a second one without a word), a limit for each of them, and an end for
 * connections that Android does not end. On the loop.
 */
class QueuedCentral(private val loop: Loop, private val port: CentralPort, private val offThread: (() -> Unit) -> Unit) {
    private class Operation(val begin: () -> Boolean, val done: (Any?) -> Unit)

    private inner class Link(val address: String, val handle: Long) {
        var up = false
        var ending = false
        val queue = ArrayDeque<Operation>()
        var current: Operation? = null
        var timer: Loop.Timer? = null
    }

    private val links = HashMap<String, Link>()
    private var events: (BleEvent) -> Unit = {}
    private var scanWanted: Boolean? = null // fast or slow
    private var scanRuns = false
    private var scanTimer: Loop.Timer? = null
    private val scanStarts = ArrayDeque<Long>()
    private var fastNow = false

    var power = BlePower.UNKNOWN
        private set

    fun begin(events: (BleEvent) -> Unit) {
        this.events = events
        port.begin(object : CentralPort.Events {
            override fun onPower(power: BlePower) = loop.post { powerChanged(power) }
            override fun onFound(address: String) = loop.post { if (scanWanted != null && power == BlePower.ON) events(BleEvent.Found(address)) }
            override fun onScanFailed() = loop.post { scanFailed() }
            override fun onConnected(handle: Long) = loop.post { connected(handle) }
            override fun onDisconnected(handle: Long, reason: DisconnectReason) = loop.post { link(handle)?.let { ended(it, reason) } }
            override fun onMtu(handle: Long, mtu: Int, ok: Boolean) = answer(handle, mtu.takeIf { ok })
            override fun onDiscovered(handle: Long, ok: Boolean) = answer(handle, Unit.takeIf { ok })
            override fun onRead(handle: Long, value: ByteArray?, ok: Boolean) = answer(handle, value.takeIf { ok })
            override fun onWritten(handle: Long, ok: Boolean) = answer(handle, Unit.takeIf { ok })
            override fun onSubscribed(handle: Long, ok: Boolean) = answer(handle, Unit.takeIf { ok })
            override fun onSignal(handle: Long, dBm: Int, ok: Boolean) = answer(handle, dBm.takeIf { ok })
            override fun onNotified(handle: Long, value: ByteArray) = loop.post {
                link(handle)?.let { if (it.up && !it.ending) events(BleEvent.Notified(it.address, value)) }
            }

            override fun onServicesChanged(handle: Long) = loop.post { link(handle)?.let { if (it.up) drop(it) } }
        })
        powerChanged(port.power())
    }

    /** Looks again: a permission may have come or gone. */
    fun refreshPower() = powerChanged(port.power())

    private fun link(handle: Long) = links.values.firstOrNull { it.handle == handle }

    private fun answer(handle: Long, value: Any?) = loop.post { link(handle)?.let { finish(it, value) } }

    private fun powerChanged(new: BlePower) {
        if (new == power) return
        power = new
        if (new != BlePower.ON) {
            scanRuns = false
            scanTimer?.cancel()
            links.values.toList().forEach { ended(it, DisconnectReason.BLUETOOTH_OFF) }
        }
        events(BleEvent.Power(new))
    }

    // ------------------------------------------------------------ scanning

    /** Calling it again changes only how eager it is. */
    fun scan(fast: Boolean) {
        val was = scanWanted
        scanWanted = fast
        if (was == null || !scanRuns || fast != fastNow) startScan()
    }

    fun stopScan() {
        scanWanted = null
        scanTimer?.cancel()
        if (!scanRuns) return
        scanRuns = false
        quietly { port.stopScan() }
    }

    /** Android answers the fifth start in 30 s with a scan that finds nothing, and says nothing. */
    private fun startScan() {
        val fast = scanWanted ?: return
        if (power != BlePower.ON) return
        val now = loop.nowMs()
        while (scanStarts.isNotEmpty() && now - scanStarts.first() >= SCAN_WINDOW_MS) scanStarts.removeFirst()
        if (scanStarts.size >= SCAN_STARTS) return laterScan(scanStarts.first() + SCAN_WINDOW_MS - now)
        scanTimer?.cancel()
        if (scanRuns) quietly { port.stopScan() }
        scanStarts += now
        fastNow = fast
        scanRuns = quietly { port.startScan(fast) } == true
        if (!scanRuns) laterScan(SCAN_RETRY_MS)
    }

    private fun scanFailed() {
        if (!scanRuns) return
        scanRuns = false
        if (scanWanted != null) laterScan(SCAN_RETRY_MS)
    }

    private fun laterScan(ms: Long) {
        scanTimer?.cancel()
        scanTimer = loop.later(ms) { if (scanWanted != null) startScan() }
    }

    // ------------------------------------------------------------ connections

    /** Ends in Connected or ConnectFailed; one that is not direct may wait for ever. */
    fun connect(id: String, direct: Boolean) {
        if (id in links) return
        val handle = if (power == BlePower.ON) quietly { port.open(id, direct) } else null
        if (handle == null) {
            loop.post { events(BleEvent.ConnectFailed(id)) }
            return
        }
        links[id] = Link(id, handle)
    }

    fun isBusy(id: String): Boolean = id in links

    /** Drops a connection, or stops connecting. Disconnected follows for one that was up. */
    fun cancel(id: String) {
        val link = links[id] ?: return
        drop(link)
    }

    private fun connected(handle: Long) {
        val link = link(handle) ?: return
        if (link.up) return
        link.up = true
        if (link.ending) return
        events(BleEvent.Connected(link.address))
    }

    private fun drop(link: Link) {
        if (link.ending) return
        link.ending = true
        fail(link)
        quietly { port.disconnect(link.handle) }
        if (!link.up) {
            // Android says nothing about an attempt that was given up.
            links.remove(link.address)
            quietly { port.close(link.handle) }
            return
        }
        loop.later(DISCONNECT_MS) { if (links[link.address] === link) ended(link, DisconnectReason.LOCAL) }
    }

    private fun ended(link: Link, reason: DisconnectReason) {
        if (links[link.address] !== link) return
        links.remove(link.address)
        val local = link.ending
        fail(link)
        quietly { port.close(link.handle) } // also what Android reports as ended keeps one of few places until this
        events(if (link.up) BleEvent.Disconnected(link.address, if (local) DisconnectReason.LOCAL else reason) else BleEvent.ConnectFailed(link.address))
    }

    // ------------------------------------------------------------ operations, with null for "did not work"

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> run(id: String, begin: (Long) -> Boolean, done: (T?) -> Unit) {
        val link = links[id]?.takeIf { it.up && !it.ending } ?: return loop.post { done(null) }
        link.queue += Operation({ begin(link.handle) }) { done(it as T?) }
        next(link)
    }

    private fun next(link: Link) {
        if (link.current != null || link.ending) return
        val operation = link.queue.removeFirstOrNull() ?: return
        link.current = operation
        link.timer = loop.later(OPERATION_MS) {
            // Android lost it, and takes no other one until then: only a new connection helps.
            if (link.current === operation) drop(link)
        }
        if (quietly { operation.begin() } != true) loop.post { if (link.current === operation) finish(link, null) }
    }

    private fun finish(link: Link, value: Any?) {
        val operation = link.current ?: return
        link.current = null
        link.timer?.cancel()
        operation.done(value)
        next(link)
    }

    private fun fail(link: Link) {
        link.timer?.cancel()
        val left = listOfNotNull(link.current) + link.queue
        link.current = null
        link.queue.clear()
        left.forEach { it.done(null) }
    }

    fun requestMtu(id: String, mtu: Int, done: (Int?) -> Unit) = run(id, { port.requestMtu(it, mtu) }, done)
    fun discover(id: String, done: (Unit?) -> Unit) = run(id, { port.discover(it) }, done)
    fun readInfo(id: String, done: (ByteArray?) -> Unit) = run(id, { port.readInfo(it) }, done)
    fun subscribe(id: String, done: (Unit?) -> Unit) = run(id, { port.subscribe(it) }, done)
    fun write(id: String, value: ByteArray, done: (Unit?) -> Unit) = run(id, { port.write(it, value) }, done)
    fun signal(id: String, done: (Int?) -> Unit) = run(id, { port.readSignal(it) }, done)

    fun hurry(id: String, on: Boolean) {
        links[id]?.takeIf { it.up }?.let { quietly { port.hurry(it.handle, on) } }
    }

    fun forgetServices(id: String) {
        links[id]?.takeIf { it.up }?.let { quietly { port.forgetServices(it.handle) } }
    }

    fun openL2cap(id: String, psm: Int, done: (ByteStream?) -> Unit) {
        if (links[id]?.up != true) return loop.post { done(null) }
        offThread {
            val stream = quietly { port.openL2cap(id, psm) }
            loop.post { if (links[id]?.up == true) done(stream) else stream?.close().also { done(null) } }
        }
    }

    private inline fun <T> quietly(action: () -> T): T? = try {
        action()
    } catch (_: RuntimeException) {
        null // no permission any more, or Bluetooth is going off
    }

    companion object {
        /** Reading, writing and the steps before. A busy radio answers within a second or two. */
        const val OPERATION_MS = 10_000L

        /** How long Android gets to report the end of a connection that was cancelled. */
        const val DISCONNECT_MS = 3_000L
        const val SCAN_WINDOW_MS = 30_000L
        const val SCAN_STARTS = 4
        const val SCAN_RETRY_MS = 5_000L
    }
}
