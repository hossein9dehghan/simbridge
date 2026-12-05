package dev.simbridge.link.controls

import dev.simbridge.link.ask.Askers
import dev.simbridge.link.ask.RateLimit
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason
import dev.simbridge.protocol.v1.ControlRequest
import dev.simbridge.protocol.v1.ControlState
import dev.simbridge.protocol.v1.Envelope
import java.io.IOException
import dev.simbridge.protocol.v1.Error as ProtoError

/** Settings of this phone for the iPhones (`controls.md`). On the hub's thread. */
internal class ControlDesk(
    private val port: () -> ControlsPort?,
    store: AtomicTextFile,
    clock: LinkClock,
    wallMs: () -> Long,
    later: (delayMs: Long, action: () -> Unit) -> Unit,
) : RequestDesk {
    private val restarts = RestartBook(store, wallMs)
    private val all = RateLimit(clock, ALL, ALL_MS)
    private val radios = RateLimit(clock, RADIOS, RADIOS_MS)
    private val asked = HashSet<ControlSession>()
    private var watching = false
    private var calls = false
    private val askers = Askers(
        clock, later, GAP_MS, state = { port()?.let(::state) }, envelope = { Envelope.newBuilder().setControlState(it) }, matters = ::settled,
    )

    override val kind = Envelope.PayloadCase.CONTROL_REQUEST

    override fun onRequest(request: LinkRequest) {
        val port = port() ?: return run { request.error(ProtoError.Code.UNSUPPORTED) }
        askers.onAsking(request.session)
        val refused = when (request.envelope.controlRequest.action) {
            ControlRequest.Action.GET -> {
                port.seen()
                Reason.REASON_UNSPECIFIED
            }
            ControlRequest.Action.SET -> set(request, port)
            else -> no(request, ProtoError.Code.INVALID_ARGUMENT, "action")
        }
        if (refused == null) return
        val state = state(port)
        request.reply(Envelope.newBuilder().setControlState(state.toBuilder().setRefused(refused)))
        askers.onAsked(request.session, state)
        // The other devices hear of it now, not only when Android has done it (several.md).
        if (request.envelope.controlRequest.action == ControlRequest.Action.SET) askers.onChanged()
        if (!request.session.isOpen) return // its end was heard of before
        asked += request.session
        watch()
    }

    /** Why it was not begun; null: it was answered with an Error. */
    private fun set(request: LinkRequest, port: ControlsPort): Reason? {
        val wish = request.envelope.controlRequest
        val control = wish.control
        if (control == Control.CONTROL_UNSPECIFIED || control == Control.UNRECOGNIZED) return no(request, ProtoError.Code.INVALID_ARGUMENT, "control")
        if (control == Control.RESTART && !CLIENT_ID.matches(wish.clientId)) return no(request, ProtoError.Code.INVALID_ARGUMENT, "client_id")
        if (!port.allowed) return Reason.REASON_UNSPECIFIED // the state says it
        val item = items(port).firstOrNull { it.control == control } ?: return Reason.NOT_ON_THIS_PHONE
        if (!fits(wish.control, wish.value, item)) return no(request, ProtoError.Code.INVALID_ARGUMENT, "value")
        if (control == Control.RESTART && restarts.knows(wish.clientId)) return Reason.REASON_UNSPECIFIED // never twice
        val peer = peerTag(request.session.peerStaticKey)
        if (!all.take(peer)) return no(request, ProtoError.Code.BUSY)
        if (item.reason != Reason.REASON_UNSPECIFIED) return item.reason
        if (control == Control.WIFI && wish.value == 0 && request.session.kind != TransportKind.GATT) return Reason.NEEDS_BLUETOOTH
        if (cuts(control, wish.value) && !radios.take(peer)) return no(request, ProtoError.Code.BUSY)
        if (control == Control.RESTART) {
            if (restarts.tooMany()) return no(request, ProtoError.Code.BUSY)
            try {
                restarts.add(wish.clientId) // whatever happens now, a repeat must not restart again
            } catch (_: IOException) {
                return no(request, ProtoError.Code.INTERNAL)
            }
        }
        port.set(control, wish.value)
        return Reason.REASON_UNSPECIFIED
    }

    private fun no(request: LinkRequest, code: ProtoError.Code, detail: String = ""): Reason? {
        request.error(code, detail)
        return null
    }

    private fun fits(control: Control, value: Int, item: ControlItem): Boolean = when (control) {
        Control.REFRESH_NETWORK -> true
        Control.DATA_SIM -> value > 0
        Control.SOUND_MODE -> value in 0..2
        Control.RING_VOLUME -> value in 1..item.most
        Control.SCREEN -> value == 0
        Control.MEDIA -> value in 1..3
        Control.RESTART -> value == 1
        in ControlsPort.NETWORK_MODES -> value in item.optionsList
        else -> value in 0..1
    }

    /** The way back is never refused. */
    private fun cuts(control: Control, value: Int): Boolean = when (control) {
        Control.AIRPLANE_MODE -> value == 1
        Control.WIFI -> value == 0
        Control.REFRESH_NETWORK, Control.MOBILE_DATA, Control.DATA_SIM, Control.DATA_ROAMING, in ControlsPort.NETWORK_MODES -> true
        else -> false
    }

    private fun items(port: ControlsPort): List<ControlItem> = port.items().map {
        if (calls && it.control in ControlsPort.NOT_IN_CALLS && it.reason == Reason.REASON_UNSPECIFIED) it.toBuilder().setReason(Reason.IN_A_CALL).build() else it
    }

    private fun state(port: ControlsPort): ControlState {
        val allowed = port.allowed
        return ControlState.newBuilder().setAllowed(allowed).addAllItems(if (allowed) items(port) else emptyList()).build()
    }

    /** Without what runs on by itself. */
    private fun settled(state: ControlState): ControlState = state.toBuilder().clearItems().addAllItems(
        state.itemsList.map {
            val item = it.toBuilder().setUndoInS(if (it.undoInS > 0) 1 else 0)
            (if (it.control == Control.SCREEN || it.control == Control.MEDIA) item.clearValue() else item).build()
        },
    ).build()

    /** Something of it may be different now. */
    fun onChanged() = askers.onChanged()

    override fun onCalls(live: Boolean) {
        if (live == calls) return
        calls = live
        askers.onChanged()
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = askers.onActiveChanged(peerStaticKey, session)

    override fun onClosed(session: ControlSession) {
        askers.onClosed(session)
        asked -= session
        watch()
    }

    private fun watch() {
        val now = asked.isNotEmpty()
        if (now == watching) return
        watching = now
        port()?.watch(now)
    }

    private companion object {
        const val GAP_MS = 1_000L
        const val ALL = 30
        const val ALL_MS = 60_000L
        const val RADIOS = 12
        const val RADIOS_MS = 600_000L
        val CLIENT_ID = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
