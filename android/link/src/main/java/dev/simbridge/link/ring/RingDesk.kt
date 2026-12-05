package dev.simbridge.link.ring

import dev.simbridge.link.ask.Askers
import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.RingDevice
import dev.simbridge.protocol.v1.RingState
import dev.simbridge.protocol.v1.RingState.Ended
import dev.simbridge.protocol.v1.Error as ProtoError

/** Makes this phone heard. Nothing here may block. */
internal interface Ringer {
    /** Loud, also when the phone is silent. False: there is no sound. */
    fun start(): Boolean

    /** The sound goes on. */
    fun works(): Boolean

    /** A volume key was pressed since [start]. */
    fun touched(): Boolean

    /** Puts everything back. */
    fun stop()

    /** While it rings, or would: the phone might not be heard. */
    fun maybeSilent(): Boolean
}

/** Finding this phone by its sound (`device.md`). */
internal class RingDesk(
    private val ringer: Ringer,
    private val clock: LinkClock,
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) : RequestDesk {
    private var began = 0L
    private var ringing = false
    private var ended = Ended.ENDED_UNSPECIFIED
    private var endedMs = 0L
    private var silent = false
    private var calls = false

    /** Of the ringing that a tick belongs to. */
    private var round = 0
    private val starts = RateLimit(clock, STARTS, STARTS_MS)
    private val askers = Askers(
        clock, later, gapMs = 0, state = ::state, envelope = { Envelope.newBuilder().setRingState(it) },
        matters = { it.toBuilder().clearEndsInS().build() },
    )

    override val kind = Envelope.PayloadCase.RING_DEVICE

    override fun onRequest(request: LinkRequest) {
        askers.onAsking(request.session)
        when (request.envelope.ringDevice.action) {
            RingDevice.Action.GET -> Unit
            RingDevice.Action.START -> if (!ringing) {
                if (calls || !starts.take(peerTag(request.session.peerStaticKey))) return run { request.error(ProtoError.Code.BUSY) }
                start()
            }
            RingDevice.Action.STOP -> stop(Ended.BY_REMOTE)
            else -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        }
        val state = state()
        request.reply(Envelope.newBuilder().setRingState(state))
        askers.onAsked(request.session, state)
    }

    private fun state(): RingState {
        val recent = clock.nowMs() - endedMs < REMEMBER_MS
        return RingState.newBuilder().setRinging(ringing)
            .setEndsInS(if (ringing) ((began + LONGEST_MS - clock.nowMs() + 999) / 1_000).coerceAtLeast(1).toInt() else 0)
            .setEnded(if (ringing || !recent) Ended.ENDED_UNSPECIFIED else ended)
            .setMayBeSilent(if (ringing) silent else ringer.maybeSilent())
            .build()
    }

    private fun start() {
        began = clock.nowMs()
        val mine = ++round
        ringing = true
        if (!ringer.start()) return stop(Ended.FAILED)
        silent = ringer.maybeSilent()
        askers.onChanged()
        later(TICK_MS) { tick(mine) }
    }

    /** Short steps: the hub's executor keeps the CPU awake for each of them. */
    private fun tick(mine: Int) {
        if (!ringing || mine != round) return
        when {
            clock.nowMs() - began >= LONGEST_MS -> stop(Ended.TIME_UP)
            ringer.touched() -> stop(Ended.ON_PHONE)
            !ringer.works() -> stop(Ended.FAILED)
            else -> {
                val now = ringer.maybeSilent()
                if (now != silent) {
                    silent = now
                    askers.onChanged()
                }
                later(TICK_MS) { tick(mine) }
            }
        }
    }

    private fun stop(reason: Ended) {
        if (!ringing) return
        ringing = false
        ended = reason
        endedMs = clock.nowMs()
        ringer.stop()
        askers.onChanged()
    }

    /** Somebody has this phone in the hand. */
    fun onTouched() = stop(Ended.ON_PHONE)

    /** The link is switched off. */
    fun onLinkOff() = stop(Ended.ON_PHONE)

    override fun onCalls(live: Boolean) {
        calls = live
        if (live) stop(Ended.CALL)
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = askers.onActiveChanged(peerStaticKey, session)
    override fun onClosed(session: ControlSession) = askers.onClosed(session)

    companion object {
        const val LONGEST_MS = 60_000L
        const val TICK_MS = 250L
        const val REMEMBER_MS = 600_000L
        private const val STARTS = 6
        private const val STARTS_MS = 600_000L
    }
}
