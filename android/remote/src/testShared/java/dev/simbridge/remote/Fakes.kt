package dev.simbridge.remote

import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.crypto.StaticKeyAgreement
import dev.simbridge.protocol.link.GattLink
import dev.simbridge.protocol.link.LinkConnection
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTransport
import dev.simbridge.protocol.link.MdnsRegistration
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.ble.ByteStream
import dev.simbridge.remote.ble.CentralPort
import dev.simbridge.remote.ble.DisconnectReason
import dev.simbridge.remote.link.ConnectFailure
import dev.simbridge.remote.link.LinkFraming
import dev.simbridge.remote.link.Loop
import dev.simbridge.remote.link.NetworkPath
import dev.simbridge.remote.link.RemoteTransport
import dev.simbridge.remote.pairing.OwnKeys
import dev.simbridge.remote.wifi.TcpOpener
import dev.simbridge.remote.wifi.WifiBrowser
import dev.simbridge.remote.wifi.WifiService
import java.net.InetAddress

/** Time that moves only in [advance]. */
class FakeLoop(private var now: Long = 1_000_000) : Loop {
    private class Due(val at: Long, val order: Long, val action: () -> Unit)

    private val due = ArrayList<Due>()
    private var order = 0L

    override fun nowMs() = now
    override fun post(action: () -> Unit) {
        later(0, action)
    }

    override fun later(delayMs: Long, action: () -> Unit): Loop.Timer {
        val mine = Due(now + maxOf(0, delayMs), order++, action)
        due += mine
        return Loop.Timer { due.remove(mine) }
    }

    /** What is due now, and what that leads to. */
    fun run() = advance(0)

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minWithOrNull(compareBy({ it.at }, { it.order })) ?: break
            due.remove(next)
            now = maxOf(now, next.at)
            next.action()
        }
        now = end
    }
}

/**
 * Bluetooth in memory: [CentralPort] on one side and the real [GattLink] of a [LinkServer] on the other, for every phone in reach. What goes wrong on real
 * phones can be switched on.
 */
class MemoryPort(private val loop: Loop) : CentralPort {
    class Phone(var server: LinkServer) {
        var inReach = true
        var advertises = true

        /** Connections come, and nothing answers. */
        var silent = false
        var psm = 0
        var mtu = 517
    }

    private class Link(val address: String, val phone: Phone) {
        var up = false
        var gatt: GattLink? = null
        var subscribed = false
    }

    private lateinit var events: CentralPort.Events
    private val links = HashMap<Long, Link>()
    private var handles = 0L
    val phones = LinkedHashMap<String, Phone>()
    var scans = 0
    var scanning: Boolean? = null
    val log = ArrayList<String>()

    /** Android never reports the end of a connection. */
    var losesDisconnects = false

    /** The next operation of this name is lost. */
    var loses: String? = null

    /** Two operations at once were begun on one connection. */
    var overlapped = false
    private val busy = HashSet<Long>()
    var power = BlePower.ON
        set(value) {
            field = value
            if (value != BlePower.ON) {
                links.values.toList().forEach { it.gatt?.onDisconnected() }
                links.clear()
                scanning = null
            }
            events.onPower(value)
        }

    override fun power() = power
    override fun begin(events: CentralPort.Events) {
        this.events = events
    }

    override fun startScan(fast: Boolean): Boolean {
        scans++
        scanning = fast
        beacon()
        return true
    }

    override fun stopScan() {
        scanning = null
    }

    /** What advertises is seen. */
    fun beacon() {
        if (scanning != null) phones.filterValues { it.inReach && it.advertises }.keys.forEach(events::onFound)
    }

    override fun open(address: String, direct: Boolean): Long {
        val handle = ++handles
        log += if (direct) "direct $address" else "pending $address"
        val phone = phones[address] ?: return handle
        links[handle] = Link(address, phone)
        if (phone.inReach) up(handle)
        return handle
    }

    private fun up(handle: Long) {
        loop.later(20) {
            val link = links[handle] ?: return@later
            link.up = true
            events.onConnected(handle)
        }
    }

    /** It goes out of reach, or comes back. */
    fun reach(address: String, on: Boolean) {
        val phone = phones.getValue(address)
        phone.inReach = on
        val mine = links.filterValues { it.phone === phone && it.address == address }
        if (on) {
            mine.filterValues { !it.up }.keys.forEach(::up)
            beacon()
        } else {
            mine.filterValues { it.up }.forEach { (handle, link) -> end(handle, link, DisconnectReason.TIMEOUT) }
        }
    }

    /** The phone's address is another one now, as every 15 minutes. */
    fun move(from: String, to: String) {
        phones[to] = phones.remove(from)!!
    }

    private fun end(handle: Long, link: Link, reason: DisconnectReason) {
        links.remove(handle)
        link.gatt?.onDisconnected()
        if (!losesDisconnects || reason != DisconnectReason.LOCAL) loop.later(5) { events.onDisconnected(handle, reason) }
    }

    override fun disconnect(handle: Long) {
        links[handle]?.let { if (it.up) end(handle, it, DisconnectReason.LOCAL) }
    }

    override fun close(handle: Long) {
        links.remove(handle)?.gatt?.onDisconnected()
    }

    private fun operation(name: String, handle: Long, action: (Link) -> Unit): Boolean {
        val link = links[handle] ?: return false
        if (!busy.add(handle)) overlapped = true
        log += name
        if (loses == name) {
            loses = null
            return true
        }
        if (link.phone.silent) return true
        loop.later(1) {
            busy -= handle
            if (links[handle] === link) action(link)
        }
        return true
    }

    override fun requestMtu(handle: Long, mtu: Int) = operation("mtu", handle) {
        events.onMtu(handle, it.phone.mtu, true)
    }

    override fun discover(handle: Long) = operation("discover", handle) { events.onDiscovered(handle, true) }

    override fun readInfo(handle: Long) = operation("info", handle) { link ->
        val psm = link.phone.psm
        gatt(handle, link)
        events.onRead(handle, byteArrayOf(1, (psm shr 8).toByte(), psm.toByte()), true)
    }

    private fun gatt(handle: Long, link: Link): GattLink? = link.gatt ?: GattLink.open(
        link.phone.server,
        notify = { value ->
            if (links[handle] !== link) false
            else {
                loop.later(1) {
                    if (links[handle] === link) {
                        events.onNotified(handle, value)
                        link.gatt?.onNotificationSent(true)
                    }
                }
                true
            }
        },
    ) { loop.later(1) { if (links[handle] === link) end(handle, link, DisconnectReason.REMOTE) } }?.also {
        it.onMtu(link.phone.mtu)
        link.gatt = it
    }

    override fun subscribe(handle: Long) = operation("subscribe", handle) { link ->
        gatt(handle, link)?.onNotificationsEnabled(true)
        events.onSubscribed(handle, true)
    }

    override fun write(handle: Long, value: ByteArray) = operation("write", handle) { link ->
        val ok = gatt(handle, link)?.onWrite(value) ?: false
        events.onWritten(handle, ok)
    }

    override fun readSignal(handle: Long) = operation("signal", handle) { events.onSignal(handle, -60, true) }
    override fun hurry(handle: Long, on: Boolean) = Unit
    override fun forgetServices(handle: Long) {
        log += "forget"
    }

    var l2cap: (Int) -> ByteStream? = { null }
    override fun openL2cap(address: String, psm: Int): ByteStream? = l2cap(psm)

    fun changeServices(address: String) = links.filterValues { it.address == address && it.up }.keys.forEach(events::onServicesChanged)
}

/** Wi-Fi in memory: advertisements by hand, connections to the TCP side of real [LinkServer]s. */
class MemoryWifi(private val loop: Loop) : WifiBrowser, TcpOpener {
    private lateinit var events: WifiBrowser.Events
    private val services = LinkedHashMap<String, Pair<WifiService, LinkServer>>()
    private val open = ArrayList<Pipe>()
    var runs = false
    var opened = 0

    /** What every attempt ends in, until it is null again. */
    var failure: ConnectFailure? = null
    val ways = ArrayList<Boolean>()

    override fun begin(events: WifiBrowser.Events) {
        this.events = events
        path(NetworkPath(onWifi = true, names = listOf("home")))
    }

    fun path(path: NetworkPath) = events.onPath(path)

    override fun start() {
        runs = true
        tell()
    }

    override fun stop() {
        runs = false
    }

    private fun tell() {
        if (runs) events.onServices(services.values.map { it.first })
    }

    /** Returns the name of the advertisement. */
    fun advertise(deviceId: ByteArray, server: LinkServer): String {
        val fresh = MdnsRegistration.create(deviceId)
        services[fresh.instanceName] = WifiService(fresh.instanceName, InetAddress.getLoopbackAddress(), 1, fresh.txt) to server
        tell()
        return fresh.instanceName
    }

    fun withdraw(name: String) {
        services.remove(name)
        tell()
    }

    /** Every connection breaks. */
    fun cut() = open.toList().forEach { it.broken() }

    /** Every connection carries nothing any more, and nobody says so. */
    var dead = false

    override fun open(service: WifiService, other: Boolean, done: (RemoteTransport?, ConnectFailure?) -> Unit): () -> Unit {
        opened++
        ways += other
        val timer = loop.later(10) {
            val server = services[service.name]?.second
            val why = failure ?: if (server == null) ConnectFailure.REFUSED else null
            if (why != null) return@later done(null, why)
            val pipe = Pipe(service, loop.nowMs())
            val connection = server!!.connect(TransportKind.TCP, pipe.remoteEnd)
            if (connection == null) done(null, ConnectFailure.OTHER) else done(pipe.also { it.attach(connection) }, null)
        }
        return { timer.cancel() }
    }

    private inner class Pipe(private val service: WifiService, override val connectedAtMs: Long) : RemoteTransport {
        override val kind get() = TransportKind.TCP
        override val framing get() = LinkFraming.Tcp
        override val candidate get() = service.name
        private lateinit var connection: LinkConnection
        private var events: RemoteTransport.Events? = null
        private val early = ArrayList<ByteArray>()
        private var over = false
        private var first = true

        val remoteEnd = object : LinkTransport {
            override fun send(message: ByteArray): Boolean {
                if (over) return false
                val n = message.size
                val frame = byteArrayOf((n shr 24).toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) + message
                loop.later(1) { if (!over && !dead) events?.onChunk(frame) ?: early.add(frame) }
                return true
            }

            override fun close() = loop.post { broken() }
        }

        fun attach(connection: LinkConnection) {
            this.connection = connection
            open += this
        }

        fun broken() {
            if (over) return
            over = true
            open -= this
            connection.onTransportClosed()
            events?.onClosed()
        }

        override fun start(events: RemoteTransport.Events) {
            this.events = events
            early.forEach(events::onChunk)
        }

        override fun write(chunk: ByteArray, done: (Boolean) -> Unit) {
            loop.later(1) {
                if (!over && !dead) {
                    var body = chunk
                    if (first) {
                        first = false
                        connection.setChannel(if (chunk[0].toInt() == 0x43) Channel.CONTROL else Channel.AUDIO)
                        body = chunk.copyOfRange(1, chunk.size)
                    }
                    connection.onMessage(body.copyOfRange(4, body.size))
                }
                done(!over)
            }
        }

        override fun close() {
            if (over) return
            over = true
            open -= this
            connection.onTransportClosed()
        }

        override fun openAudio(done: (RemoteTransport?) -> Unit) {
            this@MemoryWifi.open(service, false) { transport, _ -> done(transport) }
        }
    }
}

/** Keys in memory. */
class MemoryKeys : OwnKeys {
    val keys = HashMap<String, SoftwareKeyAgreement>()
    var unreadable = false
    override fun create(keyId: String): StaticKeyAgreement = SoftwareKeyAgreement.generate().also { keys[keyId] = it }
    override fun load(keyId: String): StaticKeyAgreement? = if (unreadable) error("locked") else keys[keyId]
    override fun delete(keyId: String) {
        keys.remove(keyId)
    }
}
