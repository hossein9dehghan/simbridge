package dev.simbridge.link.scheduled

import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.base64Url
import dev.simbridge.link.store.fromBase64Url
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.ScheduledList
import dev.simbridge.protocol.v1.ScheduledRequest
import dev.simbridge.protocol.v1.ScheduledSms
import dev.simbridge.protocol.v1.ScheduledSms.State
import dev.simbridge.protocol.v1.SendSms
import java.io.IOException
import dev.simbridge.protocol.v1.Error as ProtoError

/** Wakes this phone at a time. */
internal interface SendAlarm {
    /** Android lets us choose the moment. */
    val exact: Boolean

    /** Null: not at all. Replaces the one before. */
    fun set(atMs: Long?)
}

/**
 * SMS for a later time (`scheduled.md`). What waits is on disk, text and number included, and nothing of that after it was handed over
 * or ended. The sending itself is [OutgoingSms], which sends an id once, also when this process dies in between. On the hub's thread.
 */
internal class ScheduledDesk(
    private val outgoing: OutgoingSms,
    private val alarm: SendAlarm,
    private val store: AtomicTextFile,
    clock: LinkClock,
    private val wallMs: () -> Long,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val changed: () -> Unit = {},
) : RequestDesk {
    private class Item(val peer: String, val sms: SendSms, val atMs: Long, val maxLateS: Int) {
        var state = State.WAITING
        var endedMs = 0L
    }

    private val items = LinkedHashMap<Pair<String, String>, Item>()
    private val active = HashMap<String, ControlSession>()
    private val asked = HashSet<ControlSession>()
    private val rate = RateLimit(clock, A_DAY, DAY_MS)

    init {
        try {
            restore(store.read().orEmpty())
        } catch (_: IOException) {
        }
    }

    override val kind = Envelope.PayloadCase.SCHEDULE_SMS
    override val kinds = setOf(Envelope.PayloadCase.SCHEDULE_SMS, Envelope.PayloadCase.SCHEDULED_REQUEST)

    /** How many wait, for the screen. */
    val waiting get() = items.values.count { it.state == State.WAITING }

    override fun onRequest(request: LinkRequest) {
        if (request.envelope.hasScheduleSms()) schedule(request) else list(request)
    }

    private fun schedule(request: LinkRequest) {
        val wish = request.envelope.scheduleSms
        val peer = peerTag(request.session.peerStaticKey)
        val id = wish.sms.clientMessageId
        val known = items[peer to id]
        if (known != null) return answer(request, listOf(known))
        if (OutgoingSms.ID.matches(id) && outgoing.knows(peer, id)) return answer(request, listOf(Item(peer, SendSms.newBuilder().setClientMessageId(id).build(), wish.sendAtMs, 0).apply { state = State.HANDED_OVER }))
        val now = wallMs()
        if (wish.sendAtMs < now - PAST_MS || wish.sendAtMs > now + AHEAD_MS || wish.maxLateS !in 0..86_400) return run { request.error(ProtoError.Code.INVALID_ARGUMENT, "time") }
        if (outgoing.answer(request, outgoing.check(wish.sms))) return
        val item = Item(peer, wish.sms, wish.sendAtMs, if (wish.maxLateS == 0) 3_600 else wish.maxLateS)
        val mine = items.values.filter { it.peer == peer && it.state == State.WAITING }
        if (mine.size >= MAX_WAITING || mine.sumOf { it.sms.serializedSize } + wish.sms.serializedSize > MAX_BYTES || !rate.take(peer)) return run { request.error(ProtoError.Code.BUSY) }
        items[peer to id] = item
        try {
            save()
        } catch (e: IOException) {
            items.remove(peer to id) // not remembered, so not promised
            throw e
        }
        answer(request, listOf(item))
        tell(peer, except = request.session)
        arm()
    }

    private fun list(request: LinkRequest) {
        val wish = request.envelope.scheduledRequest
        val peer = peerTag(request.session.peerStaticKey)
        when (wish.action) {
            ScheduledRequest.Action.GET -> answer(request, of(peer))
            ScheduledRequest.Action.CANCEL -> {
                val item = items[peer to wish.clientMessageId] ?: return run { request.error(ProtoError.Code.NOT_FOUND) }
                if (item.state == State.WAITING) end(item, State.CANCELLED)
                answer(request, of(peer))
                tell(peer, except = request.session)
                arm()
            }
            else -> request.error(ProtoError.Code.INVALID_ARGUMENT)
        }
    }

    private fun answer(request: LinkRequest, items: List<Item>) {
        asked += request.session
        request.reply(Envelope.newBuilder().setScheduledList(message(items)))
    }

    private fun of(peer: String) = items.values.filter { it.peer == peer }

    private fun message(items: List<Item>): ScheduledList = ScheduledList.newBuilder().setInexact(!alarm.exact).addAllMessages(
        items.sortedBy { it.atMs }.map {
            val b = ScheduledSms.newBuilder().setClientMessageId(it.sms.clientMessageId).setState(it.state).setSendAtMs(it.atMs)
            if (it.state == State.WAITING) b.setAddress(it.sms.address).setBody(it.sms.body).setSubscriptionId(it.sms.subscriptionId)
            b.build()
        },
    ).build()

    private fun tell(peer: String, except: ControlSession? = null) {
        val session = active[peer]?.takeIf { it in asked && it !== except } ?: return
        session.send(Envelope.newBuilder().setScheduledList(message(of(peer))))
    }

    /** The alarm went off, the phone started, or it woke up anyway. */
    fun onTime() {
        val now = wallMs()
        val due = items.values.filter { it.state == State.WAITING && it.atMs <= now }
        due.forEach { handOver(it, now) }
        due.map { it.peer }.distinct().forEach { tell(it) }
        val old = items.values.filter { it.state != State.WAITING && now - it.endedMs >= KEEP_MS }
        if (old.isNotEmpty()) {
            old.forEach { items.remove(it.peer to it.sms.clientMessageId) }
            saveQuietly()
        }
        arm()
    }

    private fun handOver(item: Item, now: Long) {
        val most = maxOf(item.maxLateS, if (alarm.exact) 0 else INEXACT_S) * 1_000L
        if (now - item.atMs > most) return end(item, State.MISSED)
        val outcome = try {
            outgoing.send(item.peer, item.sms)
        } catch (_: IOException) {
            later(AGAIN_MS) { onTime() } // nothing was sent: the disk is full
            return
        }
        end(item, if (outcome.error == null) State.HANDED_OVER else State.FAILED)
    }

    private fun end(item: Item, state: State) {
        item.state = state
        item.endedMs = wallMs()
        // Text and number are not needed any more.
        val bare = Item(item.peer, SendSms.newBuilder().setClientMessageId(item.sms.clientMessageId).build(), item.atMs, item.maxLateS)
        bare.state = state
        bare.endedMs = item.endedMs
        items[item.peer to item.sms.clientMessageId] = bare
        saveQuietly()
    }

    private var armed: Long? = null
    private var set = false

    private fun arm() {
        val next = items.values.filter { it.state == State.WAITING }.minOfOrNull { it.atMs }
        if (next != armed || !set) alarm.set(next)
        armed = next
        set = true
        changed()
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    override fun onClosed(session: ControlSession) {
        asked -= session
        active.values.remove(session)
    }

    override fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        active.remove(peer)
        if (items.keys.removeAll { it.first == peer }) {
            saveQuietly()
            arm()
        }
    }

    private fun saveQuietly() = try {
        save()
    } catch (_: IOException) {
        // OutgoingSms knows the id: after a restart it is not sent again.
    }

    private fun save() = store.write(
        listOf(HEADER) + items.values.map {
            listOf(it.peer, it.state.number, it.atMs, it.maxLateS, it.endedMs, base64Url(it.sms.toByteArray())).joinToString("\t")
        },
    )

    private fun restore(lines: List<String>) {
        if (lines.firstOrNull() != HEADER) return
        for (line in lines.drop(1)) {
            val f = line.split('\t')
            if (f.size != 6) continue
            try {
                val item = Item(f[0], SendSms.parseFrom(fromBase64Url(f[5]) ?: continue), f[2].toLong(), f[3].toInt())
                item.state = State.forNumber(f[1].toInt()) ?: continue
                item.endedMs = f[4].toLong()
                if (OutgoingSms.ID.matches(item.sms.clientMessageId)) items[item.peer to item.sms.clientMessageId] = item
            } catch (_: NumberFormatException) {
            } catch (_: IOException) {
            }
        }
    }

    companion object {
        const val PAST_MS = 60_000L
        const val AHEAD_MS = 366L * 24 * 3_600_000
        const val MAX_WAITING = 50

        /** A list fits in a GATT message. */
        const val MAX_BYTES = 40 * 1024
        const val A_DAY = 100
        const val DAY_MS = 24 * 3_600_000L
        const val KEEP_MS = 7 * DAY_MS
        const val AGAIN_MS = 60_000L

        /** Android may be that late without exact alarms. */
        const val INEXACT_S = 1_800
        private const val HEADER = "simbridge-scheduled-1"
    }
}
