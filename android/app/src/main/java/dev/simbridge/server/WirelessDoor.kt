package dev.simbridge.server

import java.util.EnumMap

/** Why the helper cannot be started through adb now. Nothing is tried until that changes. [says] is for "Technical details". */
internal enum class Block(val says: String) {
    NO_WIFI("This phone is in no Wi-Fi network."),
    DEVELOPER_OFF("Developer options are off."),
    OFF("Wireless debugging is off, and SimBridge may not turn it on."),
    SWITCHED_OFF("Wireless debugging was switched off, so it stays off."),
    OTHER_WIFI("Wireless debugging is off, and it was never on in this Wi-Fi network."),
    NOT_HERE("Android did not allow Wireless debugging in this Wi-Fi network."),
}

/** What we last did with Wireless debugging, for the user to read. */
internal enum class Did {
    NOTHING,

    /** It was on before. We turned it on and leave it on. */
    TURNED_ON,

    /** It had been switched off. We turned it on and will turn it off again. */
    MOMENT,

    /** ... and did. */
    OFF_AGAIN,
}

/** Survives restarts of the process and of the phone. No names or addresses: [networks] are hashes. */
internal data class DoorMemory(
    /** The phone's boot count when [seenOn] was written. */
    val seenBoot: Int = 0,
    val seenOn: Boolean? = null,
    /** Switched off, and not (or not certainly) by Android: somebody's choice. Ends when somebody switches it on. */
    val userOff: Boolean = false,
    /** The phone restarted or the app was updated, and no helper has connected since. */
    val recovering: Boolean = false,
    /** On only because of us, although [userOff]: to be switched off again. */
    val temporary: Boolean = false,
    /** How often it was switched on for a moment since the restart. */
    val tries: Int = 0,
    val did: Did = Did.NOTHING,
    /** Where Wireless debugging has been on. */
    val networks: List<String> = emptyList(),
)

/**
 * Between the [Supervisor] and adb: says whether the helper can be started now, and is the only place that decides about the
 * setting `adb_wifi_enabled`. A pure state machine; the owner feeds events on one thread.
 *
 * Android switches Wireless debugging off by itself when the phone restarts and when Wi-Fi goes. It is turned on again only with
 * [World.mayWrite] (permission and consent), in a Wi-Fi network where it was on before, and while the helper is wanted:
 *  - it was on before: turned on, and left on, as it was;
 *  - somebody had switched it off ([DoorMemory.userOff]): only after a restart or update, for at most [DEADLINE_MS], and only if
 *    the helper survives switching it off again (USB debugging is on, which keeps adbd running). Otherwise not at all.
 */
internal class WirelessDoor(private val world: World, private val out: Out) {
    interface World {
        /** The settings; null: Android does not tell. */
        val wireless: Boolean?
        val developer: Boolean?
        val usb: Boolean?

        /** The permission is granted and the user wants us to use it. */
        val mayWrite: Boolean
        val boot: Int

        /** Written at once. */
        var memory: DoorMemory

        fun now(): Long

        /** Writes `adb_wifi_enabled`. False: Android refused. */
        fun write(on: Boolean): Boolean

        /** Replaces the timer; [onTimer] when it fires. Null cancels. */
        fun timer(delayMs: Long?)
    }

    interface Out {
        /** The answer to [ask]: start it now. */
        fun go()

        /** The answer to [ask], or the end of a start: wait, until [unblocked] or another reason. */
        fun blocked(block: Block)

        /** Something changed for the better: ask again. */
        fun unblocked()

        /** Still on it, for "Technical details". */
        fun working(text: String)
    }

    /** [print] stands for the network itself, the same at the next visit; blank if unknown. */
    class Wifi(val id: Long, val print: String)

    /** Why the last [ask] was not answered with go, while that lasts. */
    var block: Block? = null
        private set

    private var running = false
    private var asked = false
    private var launching = false

    /** We have just written 1 and look whether Android leaves it. */
    private var expecting = false
    private var wifi: Wifi? = null
    private var wifiSince = 0L
    private var refusals = 0
    private var refusedAt = 0L
    private var offWifi: Long? = null
    private var shuttingDown = false

    private enum class T { SETTLE, CONFIRM, RETRY, BLAME, REMEMBER, DEADLINE }

    private val due = EnumMap<T, Long>(T::class.java)

    // --- The helper

    /** The helper is wanted. Looks at what happened while we were not there. */
    fun start() {
        if (running) return
        running = true
        shuttingDown = false
        val on = world.wireless
        var m = world.memory
        val sameBoot = m.seenBoot == world.boot
        if (!sameBoot) {
            m = m.copy(recovering = true, tries = 0, did = Did.NOTHING)
        } else if (on == false && m.seenOn == true && !m.temporary) {
            m = m.copy(userOff = true) // nobody knows who did it, so leave it
        }
        if (on == false && (m.did == Did.TURNED_ON || m.did == Did.MOMENT)) m = m.copy(did = Did.NOTHING)
        m = when (on) {
            null -> m
            true -> if (m.temporary) m.copy(seenOn = true, seenBoot = world.boot) else m.copy(seenOn = true, seenBoot = world.boot, userOff = false)
            false -> m.copy(seenOn = false, seenBoot = world.boot, temporary = false)
        }
        save(m)
        if (m.temporary) arm(T.DEADLINE, DEADLINE_MS) // the process ended in the middle of it
        remember()
    }

    /** The user turned the helper off. */
    fun stop() {
        if (!running) return
        switchOff()
        running = false
        asked = false
        launching = false
        expecting = false
        block = null
        wifi = null
        offWifi = null
        refusals = 0
        due.clear()
        world.timer(null)
    }

    /** The phone restarted or the app was updated (and no helper is connected). */
    fun recover() {
        save(world.memory.copy(recovering = true, tries = 0))
        step()
    }

    /** May the helper be started? Answers with [Out.go] or [Out.blocked], perhaps later. */
    fun ask() {
        if (!running) return
        asked = true
        block = null
        step()
    }

    /** A tap on "try again". It asks Android once more, but does not overrule what somebody switched off. */
    fun retry() {
        refusals = 0
        due.remove(T.RETRY)
        save(world.memory.copy(tries = 0))
    }

    fun onConnected() {
        asked = false
        launching = false
        block = null
        switchOff()
        save(world.memory.copy(recovering = false, tries = 0))
    }

    /** [notPaired]: no further try helps. */
    fun onFailed(notPaired: Boolean) {
        launching = false
        switchOff()
        if (notPaired) save(world.memory.copy(tries = MAX_TRIES))
    }

    /** Wireless debugging is on in a network that has settled: a helper could be started now, without switching anything on. */
    val reachable: Boolean get() = running && wifi != null && world.now() - wifiSince >= SETTLE_MS && !expecting && world.wireless == true

    // --- The phone

    /** The current Wi-Fi network or null. Again with the same id when [Wifi.print] is known. */
    fun onWifi(now: Wifi?) {
        if (!running) return
        val changed = now?.id != wifi?.id
        wifi = now
        if (changed) {
            wifiSince = world.now()
            refusals = 0
            due.remove(T.SETTLE)
            due.remove(T.RETRY)
            due.remove(T.REMEMBER)
            if (expecting) { // whatever Android did with it there
                expecting = false
                due.remove(T.CONFIRM)
            }
            retime()
        }
        remember()
        step()
        if (changed && now != null && idle()) out.unblocked()
    }

    /** `adb_wifi_enabled` may have changed. */
    fun onSetting() {
        if (!running) return
        val on = world.wireless ?: return
        if (expecting) {
            if (on) see(true) else refused()
            return
        }
        val was = world.memory.seenOn
        if (on) {
            due.remove(T.BLAME)
            offWifi = null
            if (was != true) {
                see(true)
                save(world.memory.copy(userOff = false, temporary = false, did = Did.NOTHING)) // somebody switched it on
                due.remove(T.DEADLINE)
                remember()
                step()
                if (idle()) out.unblocked()
            }
            retime()
            return
        }
        see(false)
        if (was == true) {
            val m = world.memory
            save(m.copy(temporary = false, did = Did.NOTHING))
            if (m.temporary) {
                due.remove(T.DEADLINE)
                retime()
            } else if (wifi != null && !shuttingDown) {
                // Android does it when Wi-Fi goes, perhaps a moment before we hear of that.
                offWifi = wifi?.id
                arm(T.BLAME, BLAME_MS)
            }
        }
        step()
    }

    /** The permission or the consent changed. */
    fun onConsent() {
        if (world.mayWrite) {
            // What we switch on later must not stay on if it is off now.
            if (world.wireless == false) save(world.memory.copy(userOff = true))
        } else {
            switchOff()
            save(world.memory.copy(did = Did.NOTHING, networks = emptyList()))
        }
        remember()
        step()
    }

    /** From here on Android switches everything off; none of that is the user's choice. */
    fun onShutdown() {
        shuttingDown = true
        due.remove(T.BLAME)
        retime()
    }

    fun onTimer() {
        if (!running) return
        val now = world.now()
        val fired = due.filterValues { it <= now }.keys.toList()
        fired.forEach(due::remove)
        fired.forEach(::fire)
        retime()
    }

    private fun fire(t: T) {
        when (t) {
            T.SETTLE, T.RETRY -> step()
            T.CONFIRM -> if (world.wireless == false) {
                refused()
            } else {
                expecting = false
                see(true)
                remember()
                step()
            }
            T.BLAME -> {
                if (wifi != null && wifi?.id == offWifi && world.wireless == false) save(world.memory.copy(userOff = true))
                offWifi = null
                step()
            }
            T.REMEMBER -> {
                val print = wifi?.print.orEmpty()
                val m = world.memory
                if (print.isNotEmpty() && !expecting && world.mayWrite && world.wireless == true && m.networks.lastOrNull() != print) {
                    save(m.copy(networks = (m.networks - print + print).takeLast(MAX_NETWORKS)))
                }
            }
            T.DEADLINE -> switchOff()
        }
    }

    // --- Deciding

    private sealed interface Next {
        data object Go : Next
        data object Write : Next
        class Wait(val text: String) : Next
        class Stop(val block: Block) : Next
    }

    private fun decide(): Next {
        val w = wifi ?: return Next.Stop(Block.NO_WIFI)
        val now = world.now()
        if (now - wifiSince < SETTLE_MS) { // also against a network that comes and goes
            arm(T.SETTLE, SETTLE_MS - (now - wifiSince))
            return Next.Wait("Waiting for Wi-Fi to settle…")
        }
        if (expecting) return Next.Wait("Turning on Wireless debugging…")
        if (world.wireless != false) return Next.Go
        if (offWifi != null) return Next.Wait("Wireless debugging went off…")
        if (world.developer == false) return Next.Stop(Block.DEVELOPER_OFF)
        if (!world.mayWrite) return Next.Stop(Block.OFF)
        val m = world.memory
        if (m.userOff && !(m.recovering && m.tries < MAX_TRIES && world.usb == true)) return Next.Stop(Block.SWITCHED_OFF)
        if (w.print.isNotEmpty() && m.networks.isNotEmpty() && w.print !in m.networks) return Next.Stop(Block.OTHER_WIFI)
        if (refusals >= MAX_REFUSALS) return Next.Stop(Block.NOT_HERE)
        if (refusals > 0 && now - refusedAt < RETRY_MS) {
            arm(T.RETRY, RETRY_MS - (now - refusedAt))
            return Next.Stop(Block.NOT_HERE)
        }
        return Next.Write
    }

    /** Calls to [out] come last: they may lead back here. */
    private fun step() {
        if (!running) return
        if (launching) {
            if (wifi != null) return
            launching = false
            block = Block.NO_WIFI
            return out.blocked(Block.NO_WIFI)
        }
        if (!asked && block == null) return
        when (val next = decide()) {
            is Next.Wait -> if (asked) out.working(next.text)
            is Next.Stop -> if (asked || block != next.block) {
                asked = false
                block = next.block
                out.blocked(next.block)
            }
            Next.Go -> if (asked) {
                asked = false
                launching = true
                out.go()
            } else {
                block = null
                out.unblocked()
            }
            Next.Write -> if (asked) {
                turnOn()
            } else {
                block = null
                out.unblocked()
            }
        }
    }

    private fun turnOn() {
        val m = world.memory
        // Before the write: the process may end in between.
        save(m.copy(temporary = m.userOff, tries = if (m.userOff) m.tries + 1 else m.tries, did = if (m.userOff) Did.MOMENT else Did.TURNED_ON))
        expecting = true
        arm(T.CONFIRM, CONFIRM_MS)
        if (m.userOff) arm(T.DEADLINE, DEADLINE_MS)
        if (world.write(true)) out.working("Turning on Wireless debugging…") else refused()
    }

    /** Android switched it off at once: no network, or one where it must ask the user first (it does). */
    private fun refused() {
        expecting = false
        due.remove(T.CONFIRM)
        due.remove(T.DEADLINE)
        refusals++
        refusedAt = world.now()
        save(world.memory.copy(temporary = false, seenOn = false, seenBoot = world.boot, did = Did.NOTHING))
        retime()
        step()
    }

    private fun switchOff() {
        val m = world.memory
        due.remove(T.DEADLINE)
        retime()
        if (!m.temporary) return
        if (expecting) {
            expecting = false
            due.remove(T.CONFIRM)
        }
        if (world.wireless == false || world.write(false)) {
            save(world.memory.copy(temporary = false, seenOn = false, seenBoot = world.boot, did = if (m.did == Did.MOMENT) Did.OFF_AGAIN else m.did))
        }
    }

    // --- Small things

    /** Nothing in progress that would notice a change by itself. */
    private fun idle() = !asked && !launching && block == null

    private fun see(on: Boolean) = save(world.memory.copy(seenOn = on, seenBoot = world.boot))

    private fun save(memory: DoorMemory) {
        if (memory != world.memory) world.memory = memory
    }

    /** On for a while in one network: not the rest of an old one. */
    private fun remember() {
        if (running && wifi != null && world.wireless == true && world.mayWrite) arm(T.REMEMBER, REMEMBER_MS)
    }

    private fun arm(t: T, delayMs: Long) {
        due[t] = world.now() + delayMs
        retime()
    }

    private fun retime() = world.timer(due.values.minOrNull()?.let { maxOf(0L, it - world.now()) })

    companion object {
        /** A network this old is worth a try. */
        const val SETTLE_MS = 5_000L

        /** Android refuses within this time, or not. */
        const val CONFIRM_MS = 3_000L

        /** The one second try in the same network; Android may show its question again. */
        const val RETRY_MS = 60_000L
        const val MAX_REFUSALS = 2

        /** How long after "off" Wi-Fi may go for it to be Android's doing. */
        const val BLAME_MS = 10_000L
        const val REMEMBER_MS = 12_000L
        const val MAX_NETWORKS = 4

        /** The longest it is on although somebody had switched it off. */
        const val DEADLINE_MS = 120_000L
        const val MAX_TRIES = 3
    }
}
