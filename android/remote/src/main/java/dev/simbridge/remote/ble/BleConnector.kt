package dev.simbridge.remote.ble

import dev.simbridge.protocol.link.Fragmenter
import dev.simbridge.protocol.link.MAX_FRAGMENT_LIMIT
import dev.simbridge.protocol.link.MIN_FRAGMENT_LIMIT
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.link.LinkFraming
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.PenaltyBox
import dev.simbridge.remote.link.RemoteTransport
import dev.simbridge.remote.link.StreamTransport

/**
 * Finds SimBridge phones and makes GATT connections ready in the order of transport.md: connect, MTU, discover, read INFO, enable notifications. The handshake
 * decides which phone is ours. On the loop.
 *
 * While Bluetooth is wanted and there is no connection, a scan for the service is open all the time, and a pending connection to the address under
 * which the phone was met last. Android keeps both while this phone sleeps. The address of the other phone changes about every 15 minutes, so the
 * pending connection alone finds nothing.
 */
class BleConnector(private val loop: Loop, private val central: QueuedCentral, private val noted: (Note) -> Unit = {}) {
    /** For the history. */
    sealed interface Note {
        data object Connected : Note
        class Disconnected(val reason: DisconnectReason) : Note
        class Power(val on: Boolean) : Note
    }

    private class Waiter(val done: (RemoteTransport) -> Unit)
    private inner class Preparing(val id: String, val began: Long) {
        val chunks = ArrayList<ByteArray>()
        var timer: Loop.Timer? = null
    }

    private var wanted = false
    private var foreground = false
    private var waiter: Waiter? = null

    /** Connected and prepared before anybody asked. */
    private var ready: BleTransport? = null
    private var link: BleTransport? = null
    private var preparing: Preparing? = null

    /** The direct attempt that runs, and the pending one. */
    private var direct: String? = null
    private var directTimer: Loop.Timer? = null
    private var pending: String? = null

    /** Found and not tried yet, the oldest first. */
    private val found = LinkedHashSet<String>()

    /** The address under which the phone authenticated last. */
    private var known: String? = null
    private val penalties = PenaltyBox()
    private var again: Loop.Timer? = null
    private var slowDown: Loop.Timer? = null

    /** Called with every change of Bluetooth itself. */
    var onPower: (BlePower) -> Unit = {}

    fun begin() = central.begin(::handle)

    fun refreshPower() = central.refreshPower()

    /** Whether to look for the phone whenever there is no connection. */
    fun setWanted(on: Boolean) {
        if (on == wanted) return
        wanted = on
        if (on) return search()
        if (waiter != null) return
        stopSearching()
        ready?.let { it.close() }
    }

    fun setForeground(on: Boolean) {
        if (on == foreground) return
        foreground = on
        if (looking) search()
    }

    /** The address that authenticated last time. */
    fun setHint(address: String?) {
        known = address
    }

    /** Another phone will be paired: earlier failures mean nothing. */
    fun clearPenalties() = penalties.clear()

    /** [done] gets a connection, some time; [cancel] takes the wish back. */
    fun connect(done: (RemoteTransport) -> Unit) {
        waiter = Waiter(done)
        val prepared = ready
        if (prepared != null) {
            ready = null
            // Its handshake time has been running.
            if (loop.nowMs() - prepared.connectedAtMs < HANDSHAKE_MS / 2) {
                waiter = null
                return done(prepared)
            }
            prepared.close()
        }
        search()
    }

    fun cancel() {
        waiter = null
        if (!wanted) stopSearching()
    }

    /** It authenticated. */
    fun forgive(id: String) {
        penalties.forgive(id)
        known = id
    }

    /** The phone was seen advertising by something that woke this process. */
    fun wake() {
        if (looking) search()
    }

    // ------------------------------------------------------------ searching

    private val looking get() = (wanted || waiter != null) && link == null && central.power == BlePower.ON

    private fun search() {
        if (!looking) return
        central.scan(fast = true)
        // Somebody may look at it, or the phone is near: after a while it is neither, and the battery counts.
        slowDown?.cancel()
        slowDown = if (foreground) null else loop.later(FAST_MS) { if (looking && !foreground) central.scan(fast = false) }
        tryNext()
    }

    /** One at a time: Android makes the second one wait for the first, for up to 30 s. */
    private fun tryNext() {
        if (!looking || preparing != null) return
        val now = loop.nowMs()
        if (direct == null) {
            val next = found.firstOrNull { !penalties.isPenalized(it, now) && (it == pending || !central.isBusy(it)) }
            if (next != null) {
                found.remove(next)
                if (next == pending) {
                    // It is here now: the pending one could take its time.
                    pending = null
                    central.cancel(next)
                }
                direct = next
                directTimer?.cancel()
                directTimer = loop.later(DIRECT_MS) { if (direct == next) giveUp(next) }
                central.connect(next, direct = true)
                return
            }
            if (found.isNotEmpty()) penalties.nextExpiry(now)?.let { at -> retryAt(at - now) }
            val hint = known
            if (pending == null && hint != null && !central.isBusy(hint) && !penalties.isPenalized(hint, now)) {
                pending = hint
                central.connect(hint, direct = false)
            }
        }
    }

    private fun retryAt(ms: Long) {
        again?.cancel()
        again = loop.later(ms) { tryNext() }
    }

    /** It took too long: it may be out of reach for good. */
    private fun giveUp(id: String) {
        direct = null
        central.cancel(id)
        penalties.penalize(id, loop.nowMs())
        tryNext()
    }

    private fun stopSearching() {
        central.stopScan()
        again?.cancel()
        slowDown?.cancel()
        directTimer?.cancel()
        found.clear()
        direct?.let(central::cancel)
        direct = null
        pending?.let(central::cancel)
        pending = null
        preparing?.let {
            preparing = null
            it.timer?.cancel()
            central.cancel(it.id)
        }
    }

    // ------------------------------------------------------------ events

    private fun handle(event: BleEvent) {
        when (event) {
            is BleEvent.Power -> {
                val on = event.power == BlePower.ON
                if (!on) {
                    again?.cancel()
                    slowDown?.cancel()
                    directTimer?.cancel()
                    found.clear()
                    direct = null
                    pending = null
                    preparing?.timer?.cancel()
                    preparing = null
                }
                noted(Note.Power(on))
                onPower(event.power)
                if (on) search()
            }
            is BleEvent.Found -> {
                if (!looking || event.id == direct || event.id == preparing?.id) return
                if (event.id !in found && found.size >= MAX_FOUND) found.remove(found.first())
                found += event.id
                tryNext()
            }
            is BleEvent.Connected -> {
                noted(Note.Connected)
                if (event.id == direct) {
                    direct = null
                    directTimer?.cancel()
                }
                if (event.id == pending) pending = null
                if (!looking || preparing != null) central.cancel(event.id) else prepare(event.id)
            }
            is BleEvent.ConnectFailed -> {
                when (event.id) {
                    direct -> {
                        direct = null
                        directTimer?.cancel()
                        penalties.penalize(event.id, loop.nowMs())
                    }
                    pending -> {
                        pending = null
                        penalties.penalize(event.id, loop.nowMs())
                    }
                }
                if (looking) search()
            }
            is BleEvent.Disconnected -> {
                noted(Note.Disconnected(event.reason))
                preparing?.takeIf { it.id == event.id }?.let {
                    preparing = null
                    it.timer?.cancel()
                    if (event.reason != DisconnectReason.LOCAL) penalties.penalize(event.id, loop.nowMs())
                }
                link?.takeIf { it.candidate == event.id }?.let { lost(it) }
                search()
            }
            is BleEvent.Notified -> {
                val transport = link
                if (transport != null && transport.candidate == event.id) {
                    transport.take(event.value)
                } else {
                    preparing?.takeIf { it.id == event.id }?.let {
                        if (it.chunks.size >= MAX_EARLY) fail(it) else it.chunks += event.value
                    }
                }
            }
        }
    }

    /** The order matters: R drops a link whose service nobody uses within 6 s. */
    private fun prepare(id: String) {
        val mine = Preparing(id, loop.nowMs())
        preparing = mine
        mine.timer = loop.later(HANDSHAKE_MS) { if (preparing === mine) fail(mine) }
        central.hurry(id, true)
        central.requestMtu(id, MTU) { answered ->
            if (preparing !== mine) return@requestMtu
            // Without an answer the smallest one counts.
            val limit = ((answered ?: DEFAULT_MTU) - ATT_HEADER).coerceIn(MIN_FRAGMENT_LIMIT, MAX_FRAGMENT_LIMIT)
            central.discover(id) { ok ->
                if (preparing !== mine) return@discover
                if (ok == null) {
                    central.forgetServices(id)
                    return@discover fail(mine)
                }
                central.readInfo(id) { value ->
                    if (preparing !== mine) return@readInfo
                    val psm = psm(value) ?: return@readInfo fail(mine)
                    central.subscribe(id) { subscribed ->
                        if (preparing !== mine) return@subscribe
                        if (subscribed == null) fail(mine) else prepared(mine, limit, psm)
                    }
                }
            }
        }
    }

    private fun prepared(mine: Preparing, limit: Int, psm: Int) {
        preparing = null
        mine.timer?.cancel()
        val taker = waiter
        if (link != null || (taker == null && !wanted)) return central.cancel(mine.id)
        val transport = BleTransport(mine.id, LinkFraming.Gatt(limit), mine.began, psm)
        mine.chunks.forEach(transport::take)
        link = transport
        stopSearching()
        if (taker != null) {
            waiter = null
            taker.done(transport)
        } else {
            ready = transport
        }
    }

    private fun fail(mine: Preparing) {
        preparing = null
        mine.timer?.cancel()
        penalties.penalize(mine.id, loop.nowMs())
        central.cancel(mine.id)
        if (looking) search()
    }

    /** The connection is over. Before the next one is looked for. */
    private fun lost(transport: BleTransport) {
        if (link === transport) link = null
        if (ready === transport) ready = null
        if (!transport.isAuthenticated) penalties.penalize(transport.candidate, loop.nowMs())
        transport.ended()
    }

    /** A prepared GATT connection. */
    private inner class BleTransport(override val candidate: String, override val framing: LinkFraming, override val connectedAtMs: Long, private val psm: Int) : RemoteTransport {
        override val kind get() = TransportKind.GATT
        private val early = ArrayList<ByteArray>()
        private var events: RemoteTransport.Events? = null
        private var over = false
        var isAuthenticated = false
            private set

        override fun start(events: RemoteTransport.Events) {
            this.events = events
            val before = early.toList()
            early.clear()
            for (chunk in before) if (!over) events.onChunk(chunk)
            if (over) events.onClosed()
        }

        fun take(chunk: ByteArray) {
            if (over) return
            val taker = events
            if (taker != null) taker.onChunk(chunk) else early += chunk
        }

        fun ended() {
            if (over) return
            over = true
            events?.onClosed()
        }

        override fun write(chunk: ByteArray, done: (Boolean) -> Unit) {
            // The next connection to the same address may be up already when a session that is over has something left to send.
            if (link !== this) return loop.post { done(false) }
            central.write(candidate, chunk) { done(it != null && link === this) }
        }

        override fun close() {
            if (over) return
            over = true
            if (ready === this) ready = null
            if (link !== this) return
            link = null
            if (!isAuthenticated) penalties.penalize(candidate, loop.nowMs())
            central.cancel(candidate) // Disconnected follows, and leads to the next search
            search()
        }

        override fun authenticated() {
            isAuthenticated = true
            hurry(false)
        }

        override fun hurry(on: Boolean) {
            if (link === this) central.hurry(candidate, on)
        }

        override fun signal(done: (Int?) -> Unit) = if (link === this) central.signal(candidate, done) else done(null)

        override fun openAudio(done: (RemoteTransport?) -> Unit) {
            val connectedAt = loop.nowMs()
            fun wrap(stream: ByteStream?): RemoteTransport? =
                stream?.let { StreamTransport(loop, TransportKind.L2CAP, candidate, connectedAt, it.input, it.output, it.maxWrite, it::close) }
            fun again() {
                // The phone may have opened its channel only after this connection was made, or with another number since.
                central.readInfo(candidate) { value ->
                    val now = psm(value) ?: 0
                    if (link !== this || now == 0 || now == psm) done(null) else central.openL2cap(candidate, now) { done(wrap(it)) }
                }
            }
            if (link !== this) return done(null)
            if (psm == 0) again() else central.openL2cap(candidate, psm) { stream -> if (stream != null) done(wrap(stream)) else again() }
        }
    }

    companion object {
        const val HANDSHAKE_MS = 10_000L

        /** A direct attempt; Android's own limit is 30 s, in which nothing else can be tried. */
        const val DIRECT_MS = 10_000L

        /** In the background, how long the radio looks with all its power. */
        const val FAST_MS = 60_000L
        private const val MTU = 517
        private const val DEFAULT_MTU = 23
        private const val ATT_HEADER = 3
        private const val MAX_FOUND = 32
        private const val MAX_EARLY = 16

        /** Of INFO: 0 for "no sound over Bluetooth", null for something that is not INFO of version 1. */
        fun psm(info: ByteArray?): Int? =
            if (info == null || info.size != 3 || info[0] != 1.toByte()) null else ((info[1].toInt() and 0xff) shl 8) or (info[2].toInt() and 0xff)
    }
}
