package dev.simbridge.remote.link

import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope

/** What the user allows. */
enum class ConnectionMode {
    AUTOMATIC, BLUETOOTH_ONLY, WIFI_ONLY;

    fun allows(kind: TransportKind): Boolean = when (this) {
        AUTOMATIC -> true
        BLUETOOTH_ONLY -> kind == TransportKind.GATT
        WIFI_ONLY -> kind == TransportKind.TCP
    }
}

/** The two ways of control, in the order in which they are preferred. */
internal val WAYS = listOf(TransportKind.TCP, TransportKind.GATT)

/** Exponential delay with jitter between attempts. */
class Backoff(private val firstMs: Long = 500, private val longestMs: Long = 30_000, private val jitter: Double = 0.2) {
    private var failures = 0

    /** Notes a failure, and says how long to wait. [random] is uniform in 0..1. */
    fun nextMs(random: Double): Long {
        val delay = minOf(firstMs shl minOf(failures, 20), longestMs)
        failures++
        return (delay * (1 - jitter * random)).toLong()
    }

    fun reset() {
        failures = 0
    }
}

/** Remembers who failed, so that the next attempt tries others first. Bounded: strangers cannot make it grow. */
class PenaltyBox(private val firstMs: Long = 1_000, private val longestMs: Long = 60_000, private val capacity: Int = 64) {
    private class Entry(var until: Long) {
        var failures = 0
    }

    private val entries = LinkedHashMap<String, Entry>()

    fun penalize(id: String, now: Long) {
        if (id !in entries && entries.size >= capacity) entries.remove(entries.minByOrNull { it.value.until }!!.key)
        val entry = entries.getOrPut(id) { Entry(now) }
        entry.until = now + minOf(firstMs shl minOf(entry.failures, 20), longestMs)
        entry.failures++
    }

    fun forgive(id: String) {
        entries.remove(id)
    }

    fun clear() = entries.clear()
    fun failures(id: String): Int = entries[id]?.failures ?: 0
    fun isPenalized(id: String, now: Long): Boolean = entries[id]?.let { now < it.until } ?: false

    /** When the next penalty that still runs ends. */
    fun nextExpiry(now: Long): Long? = entries.values.map { it.until }.filter { it > now }.minOrNull()
}

/**
 * Which transports to connect. Pure: the time is passed in, and the caller runs the attempts (`transport.md`, "Session rules").
 *
 * One control session for each kind; both may be open together. TCP is the active one when it is open, otherwise Bluetooth. Bluetooth is wanted all
 * the time: it costs little, and it wakes the phones. Wi-Fi is wanted while the app is looked at, in a call, and while Bluetooth does not carry
 * anything: in a pocket it would only cost battery beside a Bluetooth that works.
 */
class TransportSelector {
    class Plan(val attempts: Set<TransportKind>, val close: Set<TransportKind>, val wakeAtMs: Long?)

    private class Open(val since: Long, var confirmed: Boolean = false)

    private val backoff = WAYS.associateWith { Backoff() }
    private val blockedUntil = HashMap<TransportKind, Long>()
    private val sessions = HashMap<TransportKind, Open>()

    /** The phone was found on Wi-Fi. */
    var tcpAvailable = false
        private set

    /** Bluetooth is on and allowed. */
    var bleAvailable = false
    var mode = ConnectionMode.AUTOMATIC
    var foreground = false
    var callActive = false

    /** False until started, and while unpaired. */
    var enabled = false
        private set

    /** Set while the rule would choose the worse one. */
    var preferred: TransportKind? = null

    /** Where unsolicited messages go. */
    val active: TransportKind?
        get() = preferred?.takeIf { sessions[it]?.confirmed == true } ?: WAYS.firstOrNull { sessions[it]?.confirmed == true }

    /** Transports with a session that the phone accepted. */
    val confirmed: Set<TransportKind> get() = sessions.filterValues { it.confirmed }.keys

    val wantsWifi: Boolean
        get() = mode.allows(TransportKind.TCP) && (foreground || callActive || sessions[TransportKind.GATT]?.confirmed != true)

    val wantsBluetooth: Boolean get() = mode.allows(TransportKind.GATT)

    fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        sessions.clear()
        preferred = null
        retryNow()
    }

    /** [isNew]: an advertisement appeared that was not there before, so earlier failures say nothing about it. */
    fun setTcpAvailable(available: Boolean, isNew: Boolean) {
        tcpAvailable = available
        if (available && isNew) retryNow(TransportKind.TCP)
    }

    /** The user looks, or asked for it. */
    fun retryNow() = WAYS.forEach(::retryNow)

    /** Something changed, so earlier failures of this kind say nothing. */
    fun retryNow(kind: TransportKind) {
        blockedUntil.remove(kind)
        backoff.getValue(kind).reset()
    }

    /** ServerFinished was verified. */
    fun established(kind: TransportKind, now: Long) {
        sessions[kind] = Open(now)
    }

    /** The phone sent a record, so it verified ClientFinished. */
    fun confirmed(kind: TransportKind) {
        sessions[kind]?.confirmed = true
    }

    /** A session ended, not by this side's choice. */
    fun closed(kind: TransportKind, now: Long, random: Double) {
        val session = sessions.remove(kind) ?: return
        // A choice between two ends with one of them.
        preferred = null
        if (kind == TransportKind.GATT && session.confirmed) {
            // A lost connection is looked for at once, always.
            backoff.getValue(kind).reset()
            return
        }
        if (session.confirmed && now - session.since >= STABLE_MS) backoff.getValue(kind).reset()
        failed(kind, now, random)
    }

    fun closedLocally(kind: TransportKind) {
        sessions.remove(kind)
        preferred = null
    }

    fun failed(kind: TransportKind, now: Long, random: Double) {
        blockedUntil[kind] = now + backoff.getValue(kind).nextMs(random)
    }

    fun plan(now: Long): Plan {
        if (!enabled) return Plan(emptySet(), emptySet(), null)
        val close = sessions.keys.filterTo(HashSet()) { !mode.allows(it) }
        if (!wantsWifi && TransportKind.TCP in sessions) close += TransportKind.TCP
        val attempts = HashSet<TransportKind>()
        var wakeAt: Long? = null
        for (kind in WAYS) {
            if (kind in sessions) continue
            if (!(if (kind == TransportKind.TCP) tcpAvailable && wantsWifi else bleAvailable && wantsBluetooth)) continue
            val until = blockedUntil[kind]
            if (until != null && until > now) wakeAt = minOf(wakeAt ?: until, until) else attempts += kind
        }
        return Plan(attempts, close, wakeAt)
    }

    companion object {
        /** Sessions shorter than this count as failures for the backoff. */
        const val STABLE_MS = 10_000L
    }
}

/**
 * Knows the SmsReceived and SmsStatus that the phone sends again: SmsReceived by `SmsMessage.id` and `date_ms` (Android may reuse the id of a deleted
 * message), SmsStatus by its content. An Ack is due only after the app has stored the message, so a repeat can come before that: it is dropped, and
 * the later Ack goes to every place that the message came from. In memory only.
 */
class RepeatFilter<Origin>(private val capacity: Int = 1024) {
    sealed interface Verdict {
        /** Not one that is acknowledged. */
        data object Ordinary : Verdict

        /** [acknowledge] when it is stored. */
        class New(val key: Any) : Verdict

        /** A repeat that is not stored yet. */
        data object Waiting : Verdict

        /** A repeat that is stored: acknowledge it now. */
        data object Stored : Verdict
    }

    /** Null: stored. */
    private val entries = LinkedHashMap<Any, ArrayList<Origin>?>()

    fun receive(envelope: Envelope, from: Origin): Verdict {
        val key: Any = when {
            envelope.hasSmsReceived() -> envelope.smsReceived.message.let { if (it.id != 0L) it.id to it.dateMs else envelope.smsReceived.toByteString() }
            envelope.hasSmsStatus() -> envelope.smsStatus.toByteString()
            else -> return Verdict.Ordinary
        }
        if (key !in entries) {
            if (entries.size >= capacity) entries.remove(entries.keys.first())
            entries[key] = arrayListOf(from)
            return Verdict.New(key)
        }
        val origins = entries[key] ?: return Verdict.Stored
        origins += from
        return Verdict.Waiting
    }

    /** The message is stored. Where to send the Acks; empty when that was done before. */
    fun acknowledge(key: Any): List<Origin> {
        val origins = entries[key] ?: return emptyList()
        entries[key] = null
        return origins
    }
}

/** What this phone is connected to. [names]: the networks in use, only to notice that something changed. */
data class NetworkPath(val onWifi: Boolean, val hasTunnel: Boolean = false, val names: List<String> = emptyList())

/** Why Wi-Fi does not carry the connection, as far as this phone can see it. What cannot be seen is not guessed. */
enum class WifiProblem {
    NOT_ON_WIFI,

    /** The phone does not show up on this network. */
    NOT_FOUND,

    /** It shows up, and connections to it get no answer: the network, or a VPN, keeps the two apart. */
    UNREACHABLE,

    /** It shows up, and refuses: the network is fine, the app there is not listening. */
    REFUSED,
}

/** How a TCP connection failed. */
enum class ConnectFailure { REFUSED, NO_ANSWER, OTHER }

/** Collects what is seen of Wi-Fi. Pure. */
class WifiDiagnosis {
    private var path: NetworkPath? = null
    private var searchingSince: Long? = null
    private var found = false
    private val failures = ArrayDeque<ConnectFailure>()

    val hasTunnel: Boolean get() = path?.hasTunnel ?: false

    fun changed(new: NetworkPath, now: Long) {
        if (new == path) return
        path = new
        failures.clear()
        if (searchingSince != null) searchingSince = now
    }

    fun searching(on: Boolean, now: Long) {
        if (!on) {
            searchingSince = null
            failures.clear()
        } else if (searchingSince == null) {
            searchingSince = now
        }
    }

    fun found(isFound: Boolean, isNew: Boolean, now: Long) {
        // Gone: it gets the time to come back under a new name.
        if (found && !isFound && searchingSince != null) searchingSince = now
        if (isNew || !isFound) failures.clear()
        found = isFound
    }

    fun connected() = failures.clear()

    fun failed(failure: ConnectFailure) {
        failures += failure
        if (failures.size > FAILURES_NEEDED) failures.removeFirst()
    }

    /** [isOpen]: a session over Wi-Fi is there, so nothing is wrong. */
    fun problem(isOpen: Boolean, now: Long): WifiProblem? {
        val since = searchingSince
        if (isOpen || since == null) return null
        if (found) {
            if (failures.size < FAILURES_NEEDED) return null
            return when {
                failures.all { it == ConnectFailure.NO_ANSWER } -> WifiProblem.UNREACHABLE
                failures.all { it == ConnectFailure.REFUSED } -> WifiProblem.REFUSED
                else -> null
            }
        }
        if (now - since < SEARCH_MS) return null
        return path?.let { if (it.onWifi) WifiProblem.NOT_FOUND else WifiProblem.NOT_ON_WIFI }
    }

    /** When [problem] may change by itself. */
    fun wakeAt(now: Long): Long? = searchingSince?.takeUnless { found }?.let { it + SEARCH_MS }?.takeIf { it > now }

    companion object {
        /** Answers to an mDNS query take up to a few seconds; before that nothing is missing. */
        const val SEARCH_MS = 8_000L

        /** One failure is a coincidence. */
        private const val FAILURES_NEEDED = 2
    }
}

/** Outside calls, with the app looked at and both ways open: whether Wi-Fi is so slow that Bluetooth is the better one. Pure. */
class WifiWatch {
    private var roundTrip: Long? = null
    private var missed = 0
    private var bad = 0
    private var good = 0

    fun reset() {
        roundTrip = null
        missed = 0
        bad = 0
        good = 0
    }

    /** A Ping over Wi-Fi took so long; null: no answer in time. */
    fun pinged(ms: Long?) {
        if (ms == null) {
            missed++
            return
        }
        missed = 0
        // Worse counts sooner than better.
        roundTrip = roundTrip?.let { if (ms > it) (it + ms) / 2 else (it * 3 + ms) / 4 } ?: ms
    }

    /** One look. True: prefer Bluetooth; false: do not any more; null: as it is. */
    fun look(): Boolean? {
        val trip = roundTrip
        when {
            missed >= 2 || (trip ?: 0) > SLOW_MS -> {
                bad++
                good = 0
            }
            missed == 0 && trip != null && trip < FAST_MS -> {
                good++
                bad = 0
            }
            else -> {
                bad = 0
                good = 0
            }
        }
        return if (bad >= 2) true else if (good >= 3) false else null
    }

    private companion object {
        const val SLOW_MS = 800L
        const val FAST_MS = 250L
    }
}
