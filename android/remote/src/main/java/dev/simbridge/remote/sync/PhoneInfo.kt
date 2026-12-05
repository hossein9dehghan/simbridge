package dev.simbridge.remote.sync

import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupReport
import dev.simbridge.protocol.v1.CheckupRequest
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SimList
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.pack
import dev.simbridge.remote.store.readBlock
import dev.simbridge.remote.store.unpack
import dev.simbridge.remote.store.writeBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** On this scope's single thread, whoever asks, and to its end also when whoever asked is gone. The scope needs a SupervisorJob. */
internal suspend fun <T> CoroutineScope.here(body: suspend () -> T): T = async { body() }.await()

/** What went wrong with a request, for a screen. */
enum class RequestProblem {
    NOT_CONNECTED, NO_ANSWER, NOT_ALLOWED, INVALID, NOT_FOUND,

    /** Too often, another one runs, or a call is live. */
    BUSY,

    /** The SIM phone's app does not know it yet. */
    NEEDS_UPDATE, FAILED;

    companion object {
        fun of(e: LinkFailure): RequestProblem = when (e.kind) {
            LinkFailure.Kind.NOT_CONNECTED -> NOT_CONNECTED
            LinkFailure.Kind.REMOTE -> when (e.code) {
                ProtoError.Code.UNSUPPORTED -> NEEDS_UPDATE
                ProtoError.Code.BUSY -> BUSY
                ProtoError.Code.PERMISSION_DENIED -> NOT_ALLOWED
                ProtoError.Code.INVALID_ARGUMENT -> INVALID
                ProtoError.Code.NOT_FOUND -> NOT_FOUND
                else -> FAILED
            }
            else -> NO_ANSWER
        }
    }
}

/** Why calls have no sound here: the phone's fixed words (DeviceStatus). */
enum class SoundProblem(val word: String) {
    HELPER_OFF("helper_off"), HELPER_STARTING("helper_starting"), NO_WIFI("no_wifi"), DEVELOPER_OPTIONS_OFF("developer_options_off"),
    WIRELESS_DEBUGGING_OFF("wireless_debugging_off"), OTHER_WIFI("other_wifi"), NOT_PAIRED("not_paired"), NOT_CONNECTED("not_connected"), OLD_ANDROID("old_android");

    companion object {
        /** Null when it is ready. A word that this version does not know says only that it is not. */
        fun of(status: DeviceStatus): SoundProblem? =
            if (status.callAudioReady) null else entries.firstOrNull { it.word == status.callAudioUnavailableReason } ?: NOT_CONNECTED
    }
}

/** What the phone told about itself last. Kept, so that it can be shown while the phone is away. */
data class PhoneSnapshot(
    val sims: List<Sim> = emptyList(),
    val defaultSms: Int = 0,
    val defaultVoice: Int = 0,
    /** 1 to 100; null: it did not say. */
    val battery: Int? = null,
    val charging: Boolean = false,
    val signals: Map<Int, Signal> = emptyMap(),
    val updatedAtMs: Long = 0,
    /** Null also when the phone has not said anything on this connection. */
    val soundProblem: SoundProblem? = null,
) {
    data class Sim(val subscription: Int, val slotIndex: Int, val name: String, val carrier: String, val number: String, val color: Int)
    data class Signal(val level: Int, val network: String)

    /** 1 or 2: the first two SIMs by slot. With a single SIM its slot decides. Null: not in the phone. */
    fun slot(subscription: Int): Int? {
        val i = sims.indexOfFirst { it.subscription == subscription }
        return if (i < 0) null else if (sims.size == 1) (if (sims[0].slotIndex == 1) 2 else 1) else (i + 1).takeIf { it <= 2 }
    }

    fun subscription(slot: Int): Int? = sims.firstOrNull { slot(it.subscription) == slot }?.subscription
}

/** One alert when the phone's battery gets low, and the next only after it was charged. Pure. */
class LowBattery {
    private var armed = true

    /** True: now. */
    fun update(battery: Int?, charging: Boolean): Boolean {
        if (battery == null) return false
        if (battery >= REARM || charging) {
            armed = true
            return false
        }
        if (battery > THRESHOLD || !armed) return false
        armed = false
        return true
    }

    private companion object {
        const val THRESHOLD = 20
        const val REARM = 30
    }
}

/** SIMs, battery, signal and whether calls have sound. On [scope]'s single thread. */
class PhoneInfo(private val scope: CoroutineScope, private val db: PhoneDb, private val now: () -> Long = System::currentTimeMillis) {
    var announcer: Announcer = Announcer.None
    private var sims = SimList.getDefaultInstance()
    private var status = DeviceStatus.getDefaultInstance()
    private var updatedAt = 0L
    private val battery = LowBattery()
    private val states = MutableStateFlow(load())
    val state: StateFlow<PhoneSnapshot> get() = states

    private fun load(): PhoneSnapshot {
        db.value(KEY)?.let { unpack(it) { Triple(readBlock(), readBlock(), readLong()) } }?.let { (a, b, at) ->
            sims = SimList.parseFrom(a)
            status = DeviceStatus.parseFrom(b)
            updatedAt = at
        }
        // Not the sound: it is only true for the connection that told it.
        return snapshot().copy(soundProblem = null)
    }

    fun receive(list: SimList) {
        sims = list
        changed()
    }

    fun receive(new: DeviceStatus) {
        status = new
        changed()
        val percent = states.value.battery
        if (battery.update(percent, new.charging) && percent != null) scope.launch { announcer.lowBattery(percent) }
    }

    private fun changed() {
        updatedAt = now()
        states.value = snapshot()
        db.setValue(KEY, pack {
            writeBytes(sims.toByteArray())
            writeBytes(status.toByteArray())
            writeLong(updatedAt)
        })
    }

    private fun snapshot() = PhoneSnapshot(
        sims.simsList.map { PhoneSnapshot.Sim(it.subscriptionId, it.slotIndex, it.displayName, it.carrierName, it.number, it.colorArgb) }.sortedWith(compareBy({ it.slotIndex }, { it.subscription })),
        sims.defaultSmsSubscriptionId, sims.defaultVoiceSubscriptionId, status.batteryPercent.takeIf { it in 1..100 }, status.charging,
        status.signalsList.associate { it.subscriptionId to PhoneSnapshot.Signal(it.level.coerceIn(0, 4), it.networkType) }, updatedAt, if (updatedAt == 0L) null else SoundProblem.of(status),
    )

    private companion object {
        const val KEY = "phone"
    }
}

/** What SimBridge on the SIM phone lacks. On [scope]'s single thread. */
class Checkup(private val scope: CoroutineScope, private val link: PhoneLink) {
    enum class Severity { OK, NOTE, WARNING, PROBLEM }

    /** [check] and [reason] are UNSPECIFIED for what this version does not know. */
    data class Item(val check: CheckupItem.Check, val severity: Severity, val reason: CheckupItem.Reason, val value: Int) {
        companion object {
            fun of(item: CheckupItem) = Item(
                item.check.takeIf { it != CheckupItem.Check.UNRECOGNIZED } ?: CheckupItem.Check.CHECK_UNSPECIFIED,
                when (item.severity) {
                    CheckupItem.Severity.OK -> Severity.OK
                    CheckupItem.Severity.NOTE -> Severity.NOTE
                    CheckupItem.Severity.PROBLEM -> Severity.PROBLEM
                    else -> Severity.WARNING
                },
                item.reason.takeIf { it != CheckupItem.Reason.UNRECOGNIZED } ?: CheckupItem.Reason.REASON_UNSPECIFIED,
                item.value,
            )
        }
    }

    data class Report(val items: List<Item>, val phone: String, val android: String, val app: String) {
        /** In the phone's order. */
        val attention get() = items.filter { it.severity != Severity.OK }
        val worst get() = items.maxOfOrNull { it.severity } ?: Severity.OK

        companion object {
            fun of(m: CheckupReport) = Report(m.itemsList.take(100).map(Item::of), listOf(m.manufacturer, m.model).filter { it.isNotEmpty() }.joinToString(" "), m.androidRelease, m.appVersion)
        }
    }

    data class State(val report: Report? = null, val problem: RequestProblem? = null)

    /** The phone's model became known. */
    var onModel: (String) -> Unit = {}
    private val states = MutableStateFlow(State())
    val state: StateFlow<State> get() = states
    private var open = false
    private var session = 0L

    /** Its page is on the screen: the phone's changes come from now on. */
    suspend fun opened() = scope.here {
        open = true
        ask()
    }

    fun closed() {
        open = false
    }

    /** Asked for once with each connection: the report has the model's name. */
    fun connected() {
        if (open || states.value.report == null) scope.launch { ask() }
    }

    suspend fun ask() {
        states.value = try {
            val reply = link.request(Envelope.newBuilder().setCheckupRequest(CheckupRequest.getDefaultInstance()))
            if (reply.hasCheckupReport()) State(report(reply.checkupReport)) else states.value.copy(problem = RequestProblem.NEEDS_UPDATE)
        } catch (e: LinkFailure) {
            states.value.copy(problem = RequestProblem.of(e))
        }
    }

    fun receive(report: CheckupReport, session: Long) {
        if (session < this.session) return
        this.session = session
        states.value = State(report(report))
    }

    private fun report(m: CheckupReport) = Report.of(m).also { if (it.phone.isNotEmpty()) onModel(it.phone) }

    fun reset() {
        states.value = State()
    }
}
