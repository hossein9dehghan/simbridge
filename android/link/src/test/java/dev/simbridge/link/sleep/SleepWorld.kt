package dev.simbridge.link.sleep

import android.bluetooth.BluetoothGatt
import dev.simbridge.link.EventSplit
import dev.simbridge.link.FakeSender
import dev.simbridge.link.FakeStore
import dev.simbridge.link.LinkHub
import dev.simbridge.link.LinkState
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.PhoneSync
import dev.simbridge.link.audio.AudioBridge
import dev.simbridge.link.ble.BlePeripheral
import dev.simbridge.link.ble.BleRadio
import dev.simbridge.link.ble.BleServerEvents
import dev.simbridge.link.ble.BleUuids
import dev.simbridge.link.ble.RecentCentrals
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.calllog.CallLogSync
import dev.simbridge.link.contacts.ContactSync
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.harness.FakeCallLog
import dev.simbridge.link.harness.FakeContacts
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.link.history.HistoryListener
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.power.AwakeExecutor
import dev.simbridge.link.power.BroadcastWork
import dev.simbridge.link.power.CpuLock
import dev.simbridge.link.power.WakeHolds
import dev.simbridge.link.sms
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTimer
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.SimList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import java.util.UUID

/** A Bluetooth stack with everything that can go wrong. It and the iPhones do not sleep. */
internal class FakeStack(private val cpu: SimCpu) : BleRadio<String> {
    inner class Conn(val address: String) {
        var up = true
        var iphone: SimIphone? = null
        var onDown: () -> Unit = {}

        /** Nothing that the central asks is answered. */
        var silent = false

        /** The central is connected anew, as [it] thinks. */
        var onRaced: (Conn) -> Unit = {}
    }

    lateinit var peripheral: BlePeripheral<String>
    val conns = HashMap<String, Conn>()
    var power = BleRadio.Power.ON
    override fun power() = power

    /** The real one on the test phone: false. */
    var cancelWorks = false

    /** Nothing that is notified arrives or is confirmed, and nobody says that the link is gone. */
    val vanished = HashSet<String>()

    /** Not heard by the phone: the link ends without any callback. */
    var silentEnds = false

    /** Closing the server ends no link, as the death of our process does not. */
    var closeKeepsLinks = false
    var serverFails = 0
    var serverThrows = false
    var serverFailsLate = 0
    var respondThrows = false
    var opened = 0
    var closed = 0
    val cancelled = ArrayList<String>()
    val answers = ArrayList<Int>()
    val notified = ArrayList<ByteArray>()
    private var events: BleServerEvents<String>? = null
    val server get() = events

    override fun openServer(events: BleServerEvents<String>): Boolean {
        if (serverThrows) throw IllegalStateException("BT Adapter is not turned ON")
        opened++
        this.events = events
        for (address in conns.keys.toList()) cpu.outside(1) { cpu.wakeUp { events.onConnected(address) } } // as GATT_StartIf does
        if (serverFails > 0) return false.also { serverFails-- }
        val ok = serverFailsLate == 0
        if (!ok) serverFailsLate--
        cpu.outside(20) { cpu.wakeUp { events.onReady(ok) } }
        return true
    }

    override fun closeServer() {
        closed++
        events = null
        val let = held.filter { it.up }
        held.clear()
        if (closeKeepsLinks) cpu.outside(50) { let.forEach(::down) }
        if (closeKeepsLinks) return
        val all = conns.values.toList() // Android lets go of every central of this server
        if (settled) cpu.outside(50) { all.forEach(::down) } else all.forEach(::down)
        settled = false
    }

    /** Our process is gone, and nobody tells the centrals: their links stay up, as on the test phone. */
    fun processDies() {
        if (deathDropsHeld) held.forEach { c -> cpu.outside(50) { down(c) } }
        held.clear()
        events = null
        advEvents = null
        advSets = 0
        onAir = false
        if (handlesMove) staleHandles += conns.values
    }

    /** The next server's attributes have other handles: a central that knows the old ones hears nothing. */
    var handlesMove = false
    private val staleHandles = HashSet<Conn>()

    override fun connected() = conns.keys.toList()
    override fun address(central: String) = central

    /** What was notified to whom. */
    val notifiedTo = ArrayList<Pair<String, ByteArray>>()
    val dropped = ArrayList<String>()

    /** Holding a link is of use: cancelling ends it, and nothing else does. */
    var holdWorks = false
    private val held = HashSet<Conn>()
    val holding get() = held.filter { it.up }.map { it.address }
    var holdCalls = 0

    /** The server is told of a connection again when we take hold. */
    var holdEchoes = false

    /** Our death lets go of what we held, which ends it. */
    var deathDropsHeld = false

    /** Attempts of this phone to reach a central: whoever is not connected when we take hold. */
    val attempts = HashSet<String>()

    /** Cancelled while they were not connected. */
    val letGo = ArrayList<String>()

    override fun hold(central: String) {
        holdCalls++
        val conn = conns[central]
        if (conn == null) {
            attempts += central
            return
        }
        if (holdWorks) held += conn
        if (holdEchoes) cpu.outside(5) { cpu.wakeUp { events?.onConnected(central) } }
    }

    /** The last L2CAP channel on it closed: the sound of a call has ended. */
    fun soundEnds(conn: Conn) = cpu.outside(4_000) { if (conn !in held) down(conn) }

    /** A dropped link ends this much later: the test phone waits until it was idle for 4 s. */
    var dropTakes = 1_000L

    /** The next dropped link is followed by a new one 4 ms before its own end is reported, and that one's GATT is silent. */
    var dropRaces = 0

    /** Our own taking hold and letting go is told to the server like a connection and its end. */
    var dropEchoes = false

    /** The server is not told of the new link either. */
    var raceUntold = false

    /** Android's news of radio links do not come; the server's do. */
    var linkNews = true

    override fun drop(central: String) {
        dropped += central
        if (dropEchoes) cpu.outside(5) {
            cpu.wakeUp {
                events?.onConnected(central)
                events?.onDisconnected(central)
            }
        }
        val conn = conns[central] ?: return
        cpu.outside(dropTakes) {
            if (dropRaces > 0) {
                dropRaces--
                race(conn)
            } else {
                down(conn)
            }
        }
    }

    private fun race(old: Conn) {
        val fresh = Conn(old.address)
        fresh.silent = true
        conns[old.address] = fresh
        cpu.wakeUp {
            if (linkNews) peripheral.onLinkUp(old.address)
            if (!raceUntold) events?.onConnected(old.address)
        }
        cpu.outside(4) {
            old.up = false
            cpu.wakeUp {
                events?.onDisconnected(old.address)
                peripheral.onLinkDown(old.address)
            }
            old.onRaced(fresh)
        }
    }

    override fun psm() = 0

    // --- Advertising

    enum class AdvMode { OK, FAILS_AT_ONCE, THROWS, FAILS, SILENT }

    var advMode = AdvMode.OK
    var onAir = false
    var advStarts = 0
    private var advEvents: ((BleRadio.Advertising) -> Unit)? = null

    override fun advertise(onEvent: (BleRadio.Advertising) -> Unit): Boolean {
        advStarts++
        when (advMode) {
            AdvMode.FAILS_AT_ONCE -> return false
            AdvMode.THROWS -> throw IllegalStateException("BT Adapter is not turned ON")
            else -> Unit
        }
        advEvents = onEvent
        advSets++
        val mode = advMode
        cpu.outside(10) {
            if (advEvents !== onEvent) return@outside
            if (mode == AdvMode.OK) onAir = true
            if (mode != AdvMode.SILENT) cpu.wakeUp { onEvent(if (mode == AdvMode.OK) BleRadio.Advertising.STARTED else BleRadio.Advertising.FAILED) }
        }
        return true
    }

    override fun stopAdvertising() {
        val old = advEvents ?: return
        advEvents = null
        advSets--
        onAir = false
        cpu.outside(5) { cpu.wakeUp { old?.invoke(BleRadio.Advertising.STOPPED) } } // late news of the old one
    }

    /** Advertising sets that Android has for us. */
    var advSets = 0

    fun advertisingRevives() {
        onAir = true
        cpu.wakeUp { advEvents?.invoke(BleRadio.Advertising.STARTED) }
    }

    fun advertisingDies(tell: Boolean) {
        onAir = false
        if (tell) cpu.wakeUp { advEvents?.invoke(BleRadio.Advertising.STOPPED) }
    }

    // --- Links

    override fun notify(central: String, fragment: ByteArray): Boolean {
        val conn = conns[central] ?: return false
        notified += fragment
        notifiedTo += central to fragment
        val events = events ?: return false
        if (central in vanished) return true
        cpu.outside(30) {
            if (!conn.up) return@outside
            if (conn !in staleHandles) conn.iphone?.onNotification(fragment)
            cpu.wakeUp { events.onNotificationSent(central, true) }
        }
        return true
    }

    override fun respond(central: String, requestId: Int, status: Int, offset: Int, value: ByteArray?) {
        if (respondThrows) throw SecurityException("BLUETOOTH_CONNECT")
        answers += status
        val conn = conns[central] ?: return
        cpu.outside(30) { if (conn.up && requestId == WRITE) conn.iphone?.onWritten(status == BluetoothGatt.GATT_SUCCESS) }
    }

    override fun disconnect(central: String) {
        attempts -= central
        val conn = conns[central]
        if (conn == null) {
            letGo += central
            return
        }
        cancelled += central
        if (cancelWorks || held.remove(conn)) cpu.outside(50) { down(conn) }
    }

    private var settled = false
    override fun settle() {
        settled = true
    }

    fun connect(address: String): Conn {
        val conn = Conn(address)
        conns[address] = conn
        onAir = false // and nobody is told
        cpu.wakeUp {
            if (linkNews) peripheral.onLinkUp(address)
            events?.onConnected(address)
        }
        return conn
    }

    /** The link of [conn] ends, from whichever side. */
    fun down(conn: Conn) {
        if (!conn.up) return
        conn.up = false
        if (conns[conn.address] === conn) conns.remove(conn.address)
        val events = events
        if (!silentEnds && conn.address !in vanished) {
            cpu.outside(0) {
                cpu.wakeUp {
                    events?.onDisconnected(conn.address)
                    if (linkNews) peripheral.onLinkDown(conn.address)
                }
            }
        }
        conn.onDown()
    }

    fun write(address: String, value: ByteArray, characteristic: UUID = BleUuids.RX) =
        cpu.wakeUp { if (conns[address]?.silent != true) events?.onWrite(address, WRITE, characteristic, false, true, 0, value) }

    fun adapterOff() {
        power = BleRadio.Power.OFF
        onAir = false
        cpu.wakeUp { peripheral.onAdapter(false) }
    }

    fun adapterOn() {
        power = BleRadio.Power.ON
        cpu.wakeUp { peripheral.onAdapter(true) }
    }

    companion object {
        const val WRITE = 77
    }
}

/** An iPhone in a pocket: suspended, with a pending connection and a scan open as `transport.md` wants. Address as of R's eyes. */
internal class PocketIphone(private val w: SleepWorld, private val name: String) {
    val key: SoftwareKeyAgreement = SoftwareKeyAgreement.generate()
    var conn: FakeStack.Conn? = null
    private var tries = 0

    /** Out of reach, or switched off. */
    var away = false

    /** As of 2026-11-23: told of nothing, it does nothing. */
    var deaf = false
    var acks = true
    var sameAddress = false
    val all = ArrayList<SimIphone>()
    val session get() = all.lastOrNull()?.takeIf { it.open && conn?.up == true }
    val sms get() = all.flatMap { it.sms }

    init {
        w.paired.add(key.publicKey)
        w.marks.map[peerTag(key.publicKey)] = 0
        look()
    }

    private fun look(): Unit = w.cpu.outside(200) { if (!away && conn?.up != true && w.stack.onAir) connect() else if (conn?.up != true) look() }

    private fun connect() {
        val address = if (sameAddress) name else "$name-${++tries}"
        val c = w.stack.connect(address)
        conn = c
        val phone = SimIphone(key, w.rKey.publicKey) { value -> w.cpu.outside(30) { if (c.up) w.stack.write(address, value) } }
        c.iphone = phone
        phone.acks = acks
        phone.onGiveUp = { if (!deaf) w.cpu.outside(0) { w.stack.down(c) } }
        c.onDown = { if (conn === c) look() }
        c.onRaced = { fresh ->
            conn = fresh
            fresh.onDown = { if (conn === fresh) look() }
            // Its first request is never answered, and CoreBluetooth gives up after 30 s.
            w.cpu.outside(30_000) { w.stack.down(fresh) }
        }
        all += phone
        w.cpu.outside(60) {
            w.cpu.wakeUp { w.stack.server?.onMtu(address, 185) }
            w.cpu.wakeUp { w.stack.server?.onDescriptorWrite(address, 1, BleUuids.CCCD, false, true, 0, byteArrayOf(1, 0)) }
            phone.hello()
        }
    }

    /** The link is gone, with or without the phone hearing of it. */
    fun lose(heard: Boolean) {
        val c = checkNotNull(conn)
        if (!heard) w.stack.vanished += c.address
        c.onDown = {}
        w.stack.down(c)
        if (!heard) w.stack.conns[c.address] = c // Android still lists it
        look()
    }
}

/** Everything of the phone's side but the Android classes, put together as LinkRuntime does it. */
internal class SleepWorld private constructor(before: SleepWorld?) {
    constructor() : this(null)

    private val process = SimCpu.Process()
    val cpu: SimCpu = before?.cpu ?: SimCpu()
    val clock = LinkClock { cpu.elapsed }
    val rKey: SoftwareKeyAgreement = before?.rKey ?: SoftwareKeyAgreement.generate()
    private val dir: File = before?.dir ?: tempDir()
    val paired = PairedKeyFile(File(dir, "paired"))
    val store: FakeStore = before?.store ?: FakeStore()
    val marks: MapWatermarks = before?.marks ?: MapWatermarks()
    val sender = FakeSender()
    val lock = object : CpuLock {
        override fun acquire(timeoutMs: Long) {
            assertTrue("never longer than 30 s", timeoutMs <= 30_000)
            cpu.acquire(timeoutMs)
        }

        override fun release() = cpu.release()
    }
    var overLimit = 0
    val holds: WakeHolds = WakeHolds(lock, { cpu.elapsed }, onOverLimit = {
        overLimit++
        history.add(LinkEvent.WAKE_LOCK_OVER_LIMIT)
    })
    val historyFile = File(dir, "history")
    val history: ConnectionHistory = ConnectionHistory(historyFile, AwakeExecutor(cpu.executor(process), holds, 0), { cpu.elapsed })
    val hubExecutor: AwakeExecutor = AwakeExecutor(cpu.executor(process), holds, 20_000)
    private val syncThread = cpu.executor(process)
    private val syncExecutor = AwakeExecutor(syncThread, holds, 6_000)
    private val contactsExecutor = AwakeExecutor(syncThread, holds, 0)
    val phone: FakePhone = FakePhone(after = { ms, action -> cpu.outside(ms) { cpu.wakeUp { onHub(action) } } }, out = {}, wallClockMs = { cpu.elapsed })
    private val calls = CallCenter(phone, clock, { cpu.elapsed }, later = { ms, action -> hubExecutor.schedule({ action() }, ms, java.util.concurrent.TimeUnit.MILLISECONDS) })
        .also { phone.center = it }
    val callLog = FakeCallLog()
    private fun resent() = history.add(LinkEvent.RESEND)
    private val sync = PhoneSync(
        syncExecutor,
        CallLogSync(callLog, MapWatermarks(), clock, { ms, action -> PhoneSync.later(syncExecutor, ms, action) }, onResend = ::resent),
        ContactSync(
            FakeContacts(), AtomicTextFile(File(dir, "contacts")), MapWatermarks(), clock,
            { ms, action -> PhoneSync.later(contactsExecutor, ms, action) }, { 1 }, { true },
        ),
    )
    val hub = LinkHub(
        hubExecutor, store, IncomingSms(store, marks, onResend = ::resent), OutgoingSms(sender, File(dir, "outgoing"), onResend = ::resent),
        object : SimSource { override fun current(): SimList = SimList.getDefaultInstance() },
        object : DeviceStatusSource { override fun current(): DeviceStatus = DeviceStatus.getDefaultInstance() },
        calls,
        sync = sync,
    )
    private val audioExecutor = cpu.executor(process)
    val server = LinkServer(
        rKey, paired, PairingSecrets(clock), clock,
        EventSplit(HistoryListener(hub, history), hubExecutor, AudioBridge(audioExecutor, clock, port = { null })),
        eventExecutor = audioExecutor, awakeClock = { cpu.uptime }, keepAwake = holds,
    )
    val timer = LinkTimer(server, cpu.executor(process))
    val stack: FakeStack = before?.stack ?: FakeStack(cpu)
    val states = ArrayList<LinkState.Bluetooth>()
    private val recent = RecentCentrals(File(dir, "recent"))
    val ble: BlePeripheral<String> =
        BlePeripheral(stack, server, cpu.executor(process), holds, { cpu.elapsed }, history, { states += it }, recent).also { stack.peripheral = it }
    private val work = BroadcastWork(holds, cpu.executor(process))
    var broadcastsDone = 0

    init {
        cpu.wakeUp { ble.start() }
    }

    /** Our process is killed, and Android starts another one [afterMs] later. This world is dead then. */
    fun restarted(afterMs: Long = 500): SleepWorld {
        process.dead = true
        if (cpu.locked) cpu.release()
        stack.processDies()
        cpu.pass(afterMs)
        return SleepWorld(this)
    }

    fun forgetCentrals() = File(dir, "recent").run { if (exists()) assertTrue(delete()) }

    fun onHub(action: () -> Unit): Unit = hubExecutor.execute { action() }

    fun connected(name: String = "a"): PocketIphone = PocketIphone(this, name).also {
        cpu.pass(3_000)
        assertTrue("connected", it.session != null)
    }

    /** As SimBridgeLink and LinkRuntime.wake. */
    fun broadcast(action: (() -> Unit) -> Unit = hub::onSmsBroadcast) = cpu.wakeUp {
        work.begin({ broadcastsDone++ }) { end ->
            wake()
            action(end)
        }
    }

    fun wake() {
        timer.wake()
        ble.check()
    }

    fun smsArrives(id: Long, rowAfterMs: Long = 0) {
        if (rowAfterMs == 0L) store.rows += sms(id) else cpu.outside(rowAfterMs) { store.rows += sms(id) }
        broadcast()
    }

    /** The user, or Android, wakes the phone for something else. */
    fun wakeUps(hours: Int) = repeat(hours * 6) {
        cpu.pass(600_000)
        cpu.screenOn(3_000)
    }

    fun events() = history.entries().map { it.event }

    fun count(e: LinkEvent) = events().count { it == e }

    /** Nothing keeps the phone awake, nothing waits for it to wake up, and an iPhone could find it. */
    fun assertQuiet(onAir: Boolean = true) {
        cpu.pass(31_000)
        assertEquals("holds", 0, holds.open)
        assertFalse("the lock", cpu.locked)
        assertTrue("what follows from each other, together: ${cpu.longestLockMs}", cpu.longestLockMs <= 45_000)
        assertEquals("over the limit", 0, overLimit)
        assertEquals("advertising", onAir, stack.onAir)
    }
}
