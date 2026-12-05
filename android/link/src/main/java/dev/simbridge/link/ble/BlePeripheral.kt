package dev.simbridge.link.ble

import android.bluetooth.BluetoothGatt
import dev.simbridge.link.LinkState
import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.power.AwakeExecutor
import dev.simbridge.protocol.link.GattLink
import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.link.LinkServer
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Android's Bluetooth, as far as [BlePeripheral] needs it. [C] is a central. Every method may throw SecurityException. */
internal interface BleRadio<C : Any> {
    enum class Power { UNAVAILABLE, NO_PERMISSION, OFF, ON }

    fun power(): Power

    /** Opens the GATT server with our service, and L2CAP. False if that failed at once; otherwise [BleServerEvents.onReady] follows. */
    fun openServer(events: BleServerEvents<C>): Boolean
    fun closeServer()

    /** The PSM of L2CAP, 0 = none. */
    fun psm(): Int

    /** False if it failed at once; otherwise [onEvent] follows, possibly several times and late. */
    fun advertise(onEvent: (Advertising) -> Unit): Boolean

    /** Stops what [advertise] began last. */
    fun stopAdvertising()

    /** From any thread, one fragment at a time per central. Must not throw. */
    fun notify(central: C, fragment: ByteArray): Boolean
    fun respond(central: C, requestId: Int, status: Int, offset: Int, value: ByteArray?)

    /** Not reliable without [hold]: Android may leave the link up. Also lets go of it, and of any attempt to reach [central]. */
    fun disconnect(central: C)

    /**
     * Takes hold of a link that is up, so that Android does not end it when nothing else uses it. It may be told to the server like a new connection.
     * Let go with [disconnect], or with the server or our process.
     */
    fun hold(central: C)

    /** More than [disconnect]: takes hold of the link first, so that letting go of it can end it. For a link that is of no use to anybody. */
    fun drop(central: C)

    /** Everything with an LE link to this phone, whoever it is. */
    fun connected(): Collection<C>

    /** Lives as long as the link, and longer than our process. */
    fun address(central: C): String

    /** Waits a moment, so that what was notified can leave. */
    fun settle()

    enum class Advertising { STARTED, FAILED, STOPPED }
}

/** What one GATT server reports, from any thread. */
internal interface BleServerEvents<C : Any> {
    fun onReady(success: Boolean)
    fun onConnected(central: C)
    fun onDisconnected(central: C)
    fun onMtu(central: C, mtu: Int)
    fun onRead(central: C, requestId: Int, offset: Int, characteristic: UUID)
    fun onWrite(central: C, requestId: Int, characteristic: UUID, prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?)
    fun onExecuteWrite(central: C, requestId: Int)
    fun onDescriptorRead(central: C, requestId: Int, offset: Int)
    fun onDescriptorWrite(central: C, requestId: Int, descriptor: UUID, prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?)
    fun onNotificationSent(central: C, success: Boolean)
}

/**
 * The BLE peripheral of `transport.md`, free of Android: centrals, advertising that stays on, and sessions that must not
 * be left on an open link. The protocol itself is in [GattLink].
 *
 * Everything runs on [worker] (one thread) with the CPU kept awake, so that Binder threads never wait for the Keystore.
 * Delays are awake time; whatever sleep holds up is made good by [check].
 */
internal class BlePeripheral<C : Any>(
    private val radio: BleRadio<C>,
    private val server: LinkServer,
    worker: ScheduledExecutorService,
    awake: KeepAwake,
    private val elapsedMs: () -> Long,
    private val history: ConnectionHistory?,
    private val onState: (LinkState.Bluetooth) -> Unit,
    private val recent: RecentCentrals,
) {
    private val worker: ScheduledExecutorService = AwakeExecutor(worker, awake, maxHeldDelayMs = HELD_DELAY_MS)

    /**
     * A central that used our service. [link] stays set after it is closed: until the central disconnects, nothing it
     * sends is accepted. Null: refused, there were too many.
     */
    private class Peer(val link: GattLink?) {
        var notifications = false
    }

    /** We ended [link] while its radio link was up. */
    private class Ending(val link: GattLink)

    private class Idle(val sinceMs: Long)

    private class Hold(val sinceMs: Long) {
        var echoed = false
    }

    private enum class Adv { OFF, STARTING, ON }

    // Changed on the worker only.
    private val peers = HashMap<C, Peer>()
    private val endings = HashMap<C, Ending>()
    private val mtus = HashMap<C, Int>()

    /** The links of authenticated iPhones, which we hold. */
    private val holds = HashMap<C, Hold>()

    /** Held until a moment ago; nothing has come from them since. */
    private val letGo = HashMap<C, Hold>()

    /** Connected since before the current server was open and did not use it yet. */
    private val older = HashSet<C>()

    /** The links of iPhones that had a session lately and have not used our service on this one, with when they came. */
    private val idle = HashMap<C, Idle>()

    /** When links were dropped because nothing came over them. */
    private val idleDrops = ArrayDeque<Long>()
    private var current: Server? = null
    private var serverReady = false
    private var serverOpenedMs = 0L
    private var serverFailures = 0
    private var lastReopenMs: Long? = null
    private var adv = Adv.OFF
    private var advAttempt = 0
    private var advStartedMs = 0L
    private var advFailures = 0
    private var advNoted = false
    private var adapterOn: Boolean? = null
    private var closed = false

    fun start() = work { check(retryNow = true) }

    /**
     * The phone was woken, or a permission may have been granted: whatever should run and does not is started, because
     * the timer that should have done it may have been asleep.
     */
    fun check() = work { check(retryNow = true) }

    fun onAdapter(on: Boolean) = work {
        if (on) check(retryNow = true) else adapterOff()
    }

    /** The radio link to [central] is gone. This alone proves it: the server's own news may only mean that we let go of it. */
    fun onLinkDown(central: C) = work {
        // The news may be late, so a connection that was made since is left alone.
        older.remove(central)
        noLongerIdle(central)
        if (peers[central]?.link?.isClosed != false) lost(central)
        if (endings.remove(central) != null) peers[central]?.let { if (it.link?.isClosed != false) peers.remove(central) }
    }

    /** There is a radio link to [central], whoever it is; perhaps the server does not hear of it. */
    fun onLinkUp(central: C) = work {
        letGo.remove(central)
        watchIdle(central)
    }

    fun close() {
        work {
            closed = true
            endAll()
            shut()
        }
        worker.shutdown()
    }

    private fun work(action: () -> Unit) {
        try {
            worker.execute { guarded(action) }
        } catch (_: RejectedExecutionException) {
            // closed
        }
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        try {
            worker.schedule({ if (!closed) guarded(action) }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            // closed
        }
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (_: SecurityException) {
            // A permission was revoked meanwhile; check() starts again.
            report(LinkState.Bluetooth.NO_PERMISSION)
        }
    }

    private fun report(state: LinkState.Bluetooth) {
        if (!closed) onState(state)
    }

    // ------------------------------------------------------------ server

    private fun check(retryNow: Boolean) {
        if (closed) return
        when (radio.power()) {
            BleRadio.Power.UNAVAILABLE -> return report(LinkState.Bluetooth.UNAVAILABLE)
            BleRadio.Power.NO_PERMISSION -> {
                if (current != null) shut()
                return report(LinkState.Bluetooth.NO_PERMISSION)
            }
            BleRadio.Power.OFF -> return adapterOff()
            BleRadio.Power.ON -> adapter(true)
        }
        if (retryNow) {
            serverFailures = 0
            advFailures = 0
        }
        val now = elapsedMs()
        if (current != null && !serverReady && now - serverOpenedMs >= STUCK_MS) shut()
        if (current == null) return open()
        if (!serverReady) return
        when (adv) {
            Adv.OFF -> advertise()
            Adv.STARTING -> if (now - advStartedMs >= STUCK_MS) advertise()
            // Android cannot be asked whether it really advertises.
            Adv.ON -> if (now - advStartedMs >= REFRESH_MS && peers.values.none { it.link?.isClosed == false }) advertise()
        }
    }

    private fun open() {
        report(LinkState.Bluetooth.STARTING)
        val fresh = Server()
        current = fresh
        serverReady = false
        serverOpenedMs = elapsedMs()
        if (!tried { radio.openServer(fresh) }) serverFailed()
    }

    private fun serverFailed() {
        shut()
        report(LinkState.Bluetooth.FAILED)
        later(backoff(serverFailures++)) { if (current == null) check(retryNow = false) }
    }

    private fun backoff(failures: Int) = minOf(FIRST_RETRY_MS shl minOf(failures, 10), LAST_RETRY_MS)

    /** Bluetooth answers with exceptions while it is going off or coming on. */
    private inline fun tried(action: () -> Boolean): Boolean = try {
        action()
    } catch (e: SecurityException) {
        throw e
    } catch (_: RuntimeException) {
        false
    }

    private fun adapterOff() {
        adapter(false)
        shut()
        report(LinkState.Bluetooth.ADAPTER_OFF)
    }

    private fun adapter(on: Boolean) {
        if (adapterOn == on) return
        adapterOn = on
        history?.add(if (on) LinkEvent.ADAPTER_ON else LinkEvent.ADAPTER_OFF)
    }

    /** Everything that is connected is gone with it. */
    private fun shut() {
        stopAdvertising()
        val open = peers.values.toList()
        peers.clear()
        mtus.clear()
        endings.clear()
        older.clear()
        idle.clear()
        holds.clear() // closing the server lets go
        letGo.clear()
        current = null
        serverReady = false
        open.forEach { it.link?.onDisconnected() }
        tried {
            radio.closeServer()
            true
        }
    }

    /** Tells every central that it has no session any more. */
    private fun endAll() {
        val open = peers.values.mapNotNull { it.link }
        if (open.isEmpty()) return
        open.forEach {
            it.end()
            it.forceEnding()
        }
        radio.settle()
    }

    // ------------------------------------------------------------ advertising

    /** Starts, or starts anew. */
    private fun advertise() {
        if (!serverReady || closed) return
        tried { // also what Android says is off: it may turn it on again by itself
            radio.stopAdvertising()
            true
        }
        val attempt = ++advAttempt
        adv = Adv.STARTING
        advStartedMs = elapsedMs()
        val begun = tried {
            radio.advertise { event -> work { onAdvertising(attempt, event) } }
        }
        if (!begun) onAdvertising(attempt, BleRadio.Advertising.FAILED)
    }

    private fun onAdvertising(attempt: Int, event: BleRadio.Advertising) {
        if (attempt != advAttempt) return
        if (event == BleRadio.Advertising.STARTED) {
            adv = Adv.ON
            noteAdvertising(LinkEvent.ADVERTISING_ON)
            return report(LinkState.Bluetooth.READY)
        }
        adv = Adv.OFF
        noteAdvertising(if (event == BleRadio.Advertising.FAILED) LinkEvent.ADVERTISING_FAILED else LinkEvent.ADVERTISING_OFF)
        if (event == BleRadio.Advertising.FAILED) report(LinkState.Bluetooth.FAILED)
        // Nothing but a new trigger makes the delays short again: the wake lock is held during the short ones.
        later(backoff(advFailures++)) { if (advAttempt == attempt && adv == Adv.OFF) advertise() }
    }

    private fun noteAdvertising(event: LinkEvent) {
        val on = event == LinkEvent.ADVERTISING_ON
        if (event != LinkEvent.ADVERTISING_FAILED && on == advNoted) return // started anew
        advNoted = on
        history?.add(event)
    }

    private fun stopAdvertising() {
        advAttempt++
        adv = Adv.OFF
        tried {
            radio.stopAdvertising()
            true
        }
        noteAdvertising(LinkEvent.ADVERTISING_OFF)
    }

    /** Connections may take the advertising with them. */
    private fun readvertise() {
        advFailures = 0
        advertise()
    }

    // ------------------------------------------------------------ centrals

    /**
     * Android reports every LE connection of the phone here, also watches and earbuds that have nothing to do with
     * us. A connection therefore exists for us, and can be dropped by us, only once it touches our service.
     */
    private fun peer(central: C): Peer {
        peers[central]?.let { return it }
        older.remove(central)
        idle.remove(central)
        history?.add(LinkEvent.CONNECTED)
        lateinit var ended: GattLink
        val link = GattLink.open(
            server, { fragment -> radio.notify(central, fragment) },
            ending = { l ->
                ended = l
                work { ending(central, l) }
            },
        ) { work { cancel(central, ended) } }
        mtus[central]?.let { link?.onMtu(it) }
        return Peer(link).also { peers[central] = it }
    }

    /** A closed session must never be left on an open link. */
    private fun ending(central: C, link: GattLink) {
        val peer = peers[central] ?: return
        if (peer.link != null && peer.link !== link) return
        val mine = Ending(link)
        endings[central] = mine
        later(FORCE_MS) { if (endings[central] === mine) link.forceEnding() }
        later(STILL_UP_MS) {
            if (endings[central] === mine) {
                endings.remove(central)
                stillUp(central, link)
            }
        }
    }

    /** Not if the central is gone by now, or connected again. */
    private fun cancel(central: C, link: GattLink) {
        val peer = peers[central] ?: return
        if (peer.link == null || peer.link === link) {
            holds.remove(central)
            radio.disconnect(central)
        }
    }

    /**
     * Nobody on this phone holds a link that an iPhone made. When the last L2CAP channel on it closes, as with the sound of every call, Android
     * starts its idle timer and ends the link 4 s later (seen on the test phone). Only for somebody who has authenticated.
     */
    private fun hold(central: C) {
        if (central in holds) return
        holds[central] = Hold(elapsedMs())
        tried {
            radio.hold(central)
            true
        }
    }

    /** The link ended. If it did while we took hold of it, Android may now try to reach the iPhone by itself: it must not. */
    private fun lost(central: C) {
        val hold = holds.remove(central) ?: return
        if (elapsedMs() - hold.sinceMs >= ATTEMPT_MS) return
        letGo[central] = hold
        later(LET_GO_MS) { // it may be on its way back already, and that link must not be hit
            if (letGo[central] !== hold) return@later
            letGo.remove(central)
            tried {
                radio.disconnect(central)
                true
            }
        }
    }

    private fun isEcho(central: C): Boolean {
        val hold = holds[central] ?: return false
        if (hold.echoed || elapsedMs() - hold.sinceMs >= ECHO_MS || peers[central]?.link?.isClosed != false) return false
        hold.echoed = true
        return true
    }

    private fun stillUp(central: C, link: GattLink) {
        if (link.isSuperseded) { // it came back on another connection; this one is a ghost
            peers[central]?.let { if (it.link === link) peers.remove(central) }
            return
        }
        // Somebody who never had a session cannot make us drop those who have one, nor keep us busy.
        val now = elapsedMs()
        val disturbs = peers.values.any { it.link?.let { l -> l.wasSession && !l.isClosed } == true }
        if (!link.wasSession && (disturbs || lastReopenMs.let { it != null && now - it < REOPEN_GAP_MS })) return
        lastReopenMs = now
        history?.add(LinkEvent.SERVER_REOPENED)
        endAll()
        shut()
        check(retryNow = true)
    }

    /**
     * A link can outlive our server, and our process. Its iPhone still believes in a session, and in its subscription: a
     * reset wakes its app, which begins again whatever it was doing. Nobody else knows our characteristic, so a stranger
     * just drops it. The iPhone does not hear it if our attributes got other handles, so a link known to be ours must go.
     */
    private fun tellOlder(server: Server) {
        tried { older.addAll(radio.connected()) }
        older -= peers.keys
        if (older.isEmpty()) return
        val ours = older.filter { radio.address(it) in recent }
        if (ours.isNotEmpty()) history?.add(LinkEvent.STALE_LINK)
        older.forEach { radio.notify(it, byteArrayOf(RESET)) }
        if (ours.isEmpty()) return
        later(OLDER_MS) {
            if (current === server) ours.filter { older.remove(it) }.forEach { central ->
                tried {
                    radio.drop(central)
                    true
                }
            }
        }
    }

    /**
     * Seen on the test phone: the new link came 4 ms before the loss of the old one was reported, and its GATT stayed silent until the
     * iPhone gave up after 30 s. An iPhone that connects to us uses our service at once, so one that does not is let go again.
     */
    private fun watchIdle(central: C) {
        if (current == null || !serverReady || central in peers || central in older) return
        if (radio.address(central) !in recent) return // a stranger, or an iPhone that we do not know by this address
        val mine = Idle(elapsedMs())
        idle[central] = mine
        later(IDLE_MS) { if (idle[central] === mine) dropIdle(central) }
    }

    /** News of a loss that comes right after a link was made is about the one before it. */
    private fun noLongerIdle(central: C) {
        val since = idle[central] ?: return
        if (elapsedMs() - since.sinceMs >= RACE_MS) idle.remove(central)
    }

    private fun dropIdle(central: C) {
        idle.remove(central)
        if (central in peers) return
        val now = elapsedMs()
        while (idleDrops.isNotEmpty() && now - idleDrops.first() >= IDLE_DROPS_MS) idleDrops.removeFirst()
        // The iPhone may be connected for something else, and that must not be ended again and again.
        if (idleDrops.size >= IDLE_DROPS) return
        idleDrops.addLast(now)
        history?.add(LinkEvent.STALE_LINK)
        tried {
            radio.drop(central)
            true
        }
    }

    private fun violation(central: C, requestId: Int, responseNeeded: Boolean) {
        if (responseNeeded) radio.respond(central, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
        val peer = peer(central)
        if (peer.link?.isClosed != false) radio.disconnect(central) // again
        peer.link?.onViolation()
    }

    private inner class Server : BleServerEvents<C> {
        /** Runs [action] unless this server was closed meanwhile. */
        private fun on(action: () -> Unit) = work { if (current === this) action() }

        override fun onReady(success: Boolean) = on {
            if (!success) return@on serverFailed()
            serverReady = true
            serverFailures = 0
            readvertise()
            tellOlder(this)
        }

        override fun onConnected(central: C) = on {
            letGo.remove(central)
            if (isEcho(central)) return@on
            // What is known of this address is about a connection that ended without our hearing of it.
            holds.remove(central)
            gone(central)
            endings.remove(central)
            // A fresh server hears of every link that is up, before its service is there.
            if (!serverReady) older.add(central) else watchIdle(central)
            readvertise()
        }

        override fun onDisconnected(central: C) = on {
            gone(central)
            lost(central)
            readvertise()
        }

        private fun gone(central: C) {
            mtus.remove(central)
            older.remove(central)
            noLongerIdle(central)
            peers.remove(central)?.link?.onDisconnected()
        }

        override fun onMtu(central: C, mtu: Int) = on {
            mtus[central] = mtu
            peers[central]?.link?.onMtu(mtu)
        }

        override fun onRead(central: C, requestId: Int, offset: Int, characteristic: UUID) = on {
            if (characteristic != BleUuids.INFO) return@on radio.respond(central, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, 0, null)
            val link = peer(central).link
            if (link == null || link.isClosed) return@on radio.respond(central, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
            answer(central, requestId, offset, BleUuids.info(radio.psm()))
        }

        private fun answer(central: C, requestId: Int, offset: Int, value: ByteArray) {
            if (offset > value.size) radio.respond(central, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            else radio.respond(central, requestId, BluetoothGatt.GATT_SUCCESS, offset, value.copyOfRange(offset, value.size))
        }

        override fun onWrite(
            central: C, requestId: Int, characteristic: UUID, prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) = on {
            // One fragment per write request. Long (prepared) writes would let a peer make the stack buffer data.
            if (characteristic != BleUuids.RX || prepared || offset != 0 || !responseNeeded || value == null) {
                return@on violation(central, requestId, responseNeeded)
            }
            val link = peer(central).link
            val dead = link == null || link.isClosed
            // The answer comes after processing, so a central cannot run ahead of us. Without a session it is an error.
            val accepted = link?.onWrite(value) ?: false
            if (accepted && link?.wasSession == true) {
                recent.remember(radio.address(central))
                hold(central)
            }
            radio.respond(central, requestId, if (accepted) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            if (dead) radio.disconnect(central) // again
        }

        override fun onExecuteWrite(central: C, requestId: Int) = on {
            if (central in peers) violation(central, requestId, true)
            else radio.respond(central, requestId, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
        }

        override fun onDescriptorRead(central: C, requestId: Int, offset: Int) = on {
            answer(central, requestId, offset, if (peers[central]?.notifications == true) ENABLE else DISABLE)
        }

        override fun onDescriptorWrite(
            central: C, requestId: Int, descriptor: UUID, prepared: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) = on {
            val enable = when {
                descriptor != BleUuids.CCCD || prepared || offset != 0 || value == null -> null
                value.contentEquals(ENABLE) -> true
                value.contentEquals(DISABLE) -> false
                else -> null // indications are not offered
            } ?: return@on violation(central, requestId, responseNeeded)
            val peer = peer(central)
            val link = peer.link
            if (link == null || link.isClosed) {
                if (responseNeeded) radio.respond(central, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                return@on radio.disconnect(central) // again
            }
            peer.notifications = enable
            link.onNotificationsEnabled(enable)
            if (responseNeeded) radio.respond(central, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }

        override fun onNotificationSent(central: C, success: Boolean) = on {
            peers[central]?.link?.onNotificationSent(success)
        }
    }

    companion object {
        /** The reset may wait this long for what the stack is sending. */
        const val FORCE_MS = 1_000L

        /** `transport.md`. */
        const val STILL_UP_MS = 5_000L

        /** An iPhone that hears the reset is gone long before. Dropping one that does would only hasten what it does itself. */
        const val OLDER_MS = 2_000L

        /** A suspended iPhone needs a second or two from the link to its first request. */
        const val IDLE_MS = 6_000L
        const val IDLE_DROPS = 3
        const val IDLE_DROPS_MS = 600_000L
        const val RACE_MS = 1_000L

        /** Our own taking hold may be told as a connection, this late. */
        const val ECHO_MS = 2_000L

        /** Android tries to reach somebody for 30 s at most. */
        const val ATTEMPT_MS = 30_000L
        const val LET_GO_MS = 100L
        const val FIRST_RETRY_MS = 1_000L
        const val LAST_RETRY_MS = 60_000L
        const val REOPEN_GAP_MS = 60_000L

        /** Bluetooth owes an answer this long. */
        const val STUCK_MS = 10_000L

        /** Without anybody connected, advertising is started anew at a wake-up when it is older. */
        const val REFRESH_MS = 15 * 60_000L

        /** 1, 2, 4 and 8 s. */
        private const val HELD_DELAY_MS = 8_000L

        /** The reset of `transport.md`, as [GattLink] sends it. */
        private const val RESET: Byte = 0
        private val ENABLE = byteArrayOf(1, 0)
        private val DISABLE = byteArrayOf(0, 0)
    }
}
