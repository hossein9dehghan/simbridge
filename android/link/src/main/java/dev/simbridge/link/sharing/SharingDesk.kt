package dev.simbridge.link.sharing

import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SharingRequest
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.Error as ProtoError

/** Internet sharing for the iPhones (`sharing.md`). Use from one thread. */
internal class SharingDesk(
    private val port: () -> SharingPort?,
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) {
    /** A session on which the iPhone asked, so it knows these messages. */
    private class Asked(var told: SharingState, var toldMs: Long, var waiting: Boolean = false)

    private val asked = HashMap<ControlSession, Asked>()
    private val active = HashMap<String, ControlSession>()
    private val switched = HashMap<String, ArrayDeque<Long>>()
    private var watching = false

    fun onRequest(request: LinkRequest) {
        val port = port() ?: return run { request.error(ProtoError.Code.UNSUPPORTED) }
        when (request.envelope.sharingRequest.action) {
            SharingRequest.Action.GET -> {
                port.seen()
                port.look()
            }
            SharingRequest.Action.ON, SharingRequest.Action.OFF, SharingRequest.Action.BLUETOOTH_ON, SharingRequest.Action.BLUETOOTH_OFF -> {
                if (!allowed(peerTag(request.session.peerStaticKey))) return run { request.error(ProtoError.Code.BUSY) }
                when (val action = request.envelope.sharingRequest.action) {
                    SharingRequest.Action.ON, SharingRequest.Action.OFF -> port.switch(action == SharingRequest.Action.ON)
                    else -> port.switchBluetooth(action == SharingRequest.Action.BLUETOOTH_ON)
                }
            }
            else -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        }
        val state = port.state()
        request.reply(Envelope.newBuilder().setSharingState(state))
        if (!request.session.isOpen) return // its end was heard of before
        asked[request.session] = Asked(settled(state), clock.nowMs())
        watch()
        // The other devices hear of it now (several.md).
        if (request.envelope.sharingRequest.action != SharingRequest.Action.GET) onChanged()
    }

    private fun allowed(peer: String): Boolean {
        val mine = switched.getOrPut(peer) { ArrayDeque() }
        val now = clock.nowMs()
        while (mine.isNotEmpty() && now - mine.first() >= 60_000) mine.removeFirst()
        if (mine.size >= PER_MINUTE) return false
        mine.addLast(now)
        return true
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        if (session == null) active.remove(peer) else active[peer] = session
    }

    fun onClosed(session: ControlSession) {
        asked.remove(session)
        active.values.remove(session)
        watch()
    }

    fun onChanged() {
        val state = port()?.state() ?: return
        for (session in active.values.toList()) tell(session, state)
    }

    private fun tell(session: ControlSession, state: SharingState) {
        val known = asked[session] ?: return
        if (known.waiting || settled(state) == known.told) return
        val wait = known.toldMs + GAP_MS - clock.nowMs()
        if (wait > 0) {
            known.waiting = true
            later(wait) {
                known.waiting = false
                if (asked[session] === known && session in active.values) port()?.state()?.let { tell(session, it) }
            }
            return
        }
        known.told = settled(state)
        known.toldMs = clock.nowMs()
        session.send(Envelope.newBuilder().setSharingState(state)) // needs no Ack
    }

    /** Without what runs on by itself; a changed timer does not need a message of its own. */
    private fun settled(state: SharingState): SharingState = state.toBuilder().setEndsInS(sign(state.endsInS)).apply {
        if (hasBluetooth()) setBluetooth(bluetooth.toBuilder().setEndsInS(sign(bluetooth.endsInS)).setUndoInS(sign(bluetooth.undoInS)))
    }.build()

    private fun sign(seconds: Int) = if (seconds > 0) 1 else 0

    private fun watch() {
        val now = asked.isNotEmpty()
        if (now == watching) return
        watching = now
        port()?.watch(now)
    }

    private companion object {
        const val PER_MINUTE = 10
        const val GAP_MS = 1_000L
    }
}
