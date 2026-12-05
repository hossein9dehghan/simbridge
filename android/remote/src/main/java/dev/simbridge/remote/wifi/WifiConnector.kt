package dev.simbridge.remote.wifi

import dev.simbridge.link.wifi.TcpLink
import dev.simbridge.protocol.link.MdnsTag
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.link.ConnectFailure
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.NetworkPath
import dev.simbridge.remote.link.RemoteTransport
import dev.simbridge.remote.link.StreamTransport
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** One resolved advertisement. [name] is new for every registration. */
data class WifiService(val name: String, val address: InetAddress, val port: Int, val txt: Map<String, String>)

/** Finds `_simbridge._tcp`, and tells about the networks of this phone. */
interface WifiBrowser {
    interface Events {
        /** From any thread: the whole list of now. */
        fun onServices(services: List<WifiService>)
        fun onPath(path: NetworkPath)
    }

    /** Once. Paths come from now on. */
    fun begin(events: Events)
    fun start()
    fun stop()
}

/** Opens a connection to an advertised phone. */
fun interface TcpOpener {
    /** [done] is called once, on the loop. Returns what gives it up: then [done] is not called any more. */
    fun open(service: WifiService, other: Boolean, done: (RemoteTransport?, ConnectFailure?) -> Unit): () -> Unit
}

/** Makes sockets. [other]: not the way that is tried first, because that got no answer; a VPN may have taken it. Null: there is none. */
fun interface SocketMaker {
    fun make(other: Boolean): Socket?
}

/** Keeps the advertisements of our phone and connects to one of them. On the loop. */
class WifiConnector(private val loop: Loop, private val browser: WifiBrowser, private val opener: TcpOpener) {
    /** Whether our phone is found; new: an advertisement appeared that was not there before. */
    var onMatches: (available: Boolean, isNew: Boolean) -> Unit = { _, _ -> }

    /** A connection was made (null), or not. */
    var onConnect: (ConnectFailure?) -> Unit = {}
    var onPath: (NetworkPath) -> Unit = {}

    private var deviceId: ByteArray? = null
    private var searching = false
    private var services = emptyList<WifiService>()
    private var matches = emptyList<WifiService>()

    /** By the order of the last failure. */
    private val failures = HashMap<String, Long>()
    private var failureCount = 0L

    /** Where the usual way got no answer: the next attempt goes the other one. And the other way round. */
    private val other = HashSet<String>()

    fun begin() = browser.begin(object : WifiBrowser.Events {
        override fun onServices(services: List<WifiService>) = loop.post {
            this@WifiConnector.services = if (searching) services.take(MAX_SERVICES) else emptyList()
            updateMatches()
        }

        override fun onPath(path: NetworkPath) = loop.post { this@WifiConnector.onPath(path) }
    })

    fun start(deviceId: ByteArray) {
        if (this.deviceId?.contentEquals(deviceId) != true) {
            this.deviceId = deviceId.copyOf()
            failures.clear()
            updateMatches()
        }
        searching = true
        browser.start()
    }

    fun stop() {
        searching = false
        browser.stop()
        services = emptyList()
        updateMatches()
    }

    private fun updateMatches() {
        val before = matches.map { it.name }.toSet()
        val id = deviceId
        matches = if (id == null) emptyList() else services.filter { MdnsTag.matches(id, it.txt) }
        val now = matches.map { it.name }.toSet()
        failures.keys.retainAll(now)
        other.retainAll(now)
        val isNew = (now - before).isNotEmpty()
        if (isNew || before.isEmpty() != now.isEmpty()) onMatches(now.isNotEmpty(), isNew)
    }

    /** It did not authenticate: others first. */
    fun penalize(name: String) {
        failures[name] = ++failureCount
    }

    fun forgive(name: String) {
        failures.remove(name)
    }

    /** [done] is called once, with null if it did not work. Returns what gives the attempt up: then [done] is not called any more. */
    fun connect(done: (RemoteTransport?) -> Unit): () -> Unit {
        // The one that failed longest ago, or never, first.
        val service = matches.minWithOrNull(compareBy({ failures[it.name] ?: 0L }, { it.name }))
        if (service == null) {
            val timer = loop.later(0) { done(null) }
            return timer::cancel
        }
        val way = service.name in other
        return opener.open(service, way) { transport, failure ->
            onConnect(failure)
            if (failure != null) {
                if (failure != ConnectFailure.REFUSED && !other.remove(service.name)) other += service.name
                penalize(service.name)
            }
            done(transport)
        }
    }

    private companion object {
        /** Advertisements are not authenticated; this bounds what others on the network can make us keep. */
        const val MAX_SERVICES = 64
    }
}

/** Connects on a thread of its own. */
class SocketOpener(
    private val loop: Loop,
    private val sockets: SocketMaker,
    /** After connecting: the options that Java does not have. */
    private val tune: (Socket) -> Unit = {},
    /** Sent and not acknowledged, in bytes. */
    private val unacknowledged: (Socket) -> Int = { 0 },
) : TcpOpener {
    override fun open(service: WifiService, other: Boolean, done: (RemoteTransport?, ConnectFailure?) -> Unit): () -> Unit = open(service, other, false, done)

    private fun open(service: WifiService, way: Boolean, isSound: Boolean, done: (RemoteTransport?, ConnectFailure?) -> Unit): () -> Unit {
        val began = loop.nowMs()
        val over = AtomicBoolean()
        var socket: Socket? = null
        Thread({
            var failure: ConnectFailure? = null
            try {
                val made = sockets.make(way) ?: throw NoRouteToHostException()
                socket = made
                made.tcpNoDelay = true
                made.keepAlive = true
                // What the kernel holds cannot be dropped any more.
                if (isSound) made.sendBufferSize = TcpLink.AUDIO_SEND_BUFFER
                made.connect(InetSocketAddress(service.address, service.port), CONNECT_MS)
                tune(made)
            } catch (e: IOException) {
                failure = failure(e)
            } catch (_: RuntimeException) {
                failure = ConnectFailure.OTHER
            }
            loop.post {
                val made = socket
                if (failure != null || made == null || over.get()) {
                    closeQuietly(made)
                    if (over.compareAndSet(false, true)) done(null, failure ?: ConnectFailure.OTHER)
                } else {
                    over.set(true)
                    done(transport(service, way, made, began), null)
                }
            }
        }, "simbridge-remote-connect").apply { isDaemon = true }.start()
        return {
            over.set(true)
            closeQuietly(socket)
        }
    }

    private fun transport(service: WifiService, way: Boolean, socket: Socket, began: Long): RemoteTransport = StreamTransport(
        loop, TransportKind.TCP, service.name, began, socket.getInputStream(), socket.getOutputStream(), closeStream = socket::close,
        unacknowledged = { unacknowledged(socket) },
    ) { done -> open(service, way, true) { transport, _ -> done(transport) } }

    private fun closeQuietly(socket: Socket?) {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val CONNECT_MS = 10_000

        fun failure(e: IOException): ConnectFailure = when (e) {
            is SocketTimeoutException, is NoRouteToHostException -> ConnectFailure.NO_ANSWER
            // Both "refused" and, on some phones, "unreachable" come as this one.
            is ConnectException -> if (e.message.orEmpty().contains("refused", ignoreCase = true)) ConnectFailure.REFUSED else ConnectFailure.NO_ANSWER
            else -> ConnectFailure.OTHER
        }
    }
}

/**
 * Advertisements that were found have to be resolved before their text is known, and before Android 14 one after the other. Pure: [resolve] begins one, its
 * end is told with [resolved] or [failed].
 */
class ResolveQueue<T>(private val resolve: (name: String, what: T) -> Unit, private val changed: (List<WifiService>) -> Unit) {
    private val waiting = LinkedHashMap<String, T>()
    private val known = LinkedHashMap<String, WifiService>()
    private val tries = HashMap<String, Int>()
    private var current: String? = null

    fun found(name: String, what: T) {
        if (name == current || waiting.size + known.size >= MAX) return
        waiting[name] = what
        next()
    }

    fun lost(name: String) {
        waiting.remove(name)
        tries.remove(name)
        if (known.remove(name) != null) changed(known.values.toList())
    }

    fun resolved(name: String, service: WifiService) {
        if (current != name) return
        current = null
        tries.remove(name)
        known[name] = service
        changed(known.values.toList())
        next()
    }

    fun failed(name: String) {
        if (current != name) return
        val what = currentWhat
        current = null
        val n = (tries[name] ?: 0) + 1
        tries[name] = n
        // Behind the others: it may be an old one that nobody answers for.
        if (n < TRIES && what != null) waiting[name] = what
        next()
    }

    fun clear() {
        waiting.clear()
        known.clear()
        tries.clear()
        current = null
        currentWhat = null
    }

    private var currentWhat: T? = null

    private fun next() {
        if (current != null) return
        val (name, what) = waiting.entries.firstOrNull() ?: return
        waiting.remove(name)
        current = name
        currentWhat = what
        resolve(name, what)
    }

    private companion object {
        const val MAX = 64
        const val TRIES = 3
    }
}
