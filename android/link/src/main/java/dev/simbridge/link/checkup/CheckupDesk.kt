package dev.simbridge.link.checkup

import dev.simbridge.link.ask.Askers
import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.CheckupReport
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError

/** What SimBridge needs on this phone and whether it is there; implemented by the app. Any thread. Nothing personal. */
fun interface CheckupPort {
    fun report(): CheckupReport
}

/** The check-up for the iPhones (`device.md`). */
internal class CheckupDesk(
    private val port: () -> CheckupPort?,
    clock: LinkClock,
    later: (delayMs: Long, action: () -> Unit) -> Unit,
) : RequestDesk {
    private val askers = Askers(clock, later, GAP_MS, state = { port()?.report() }, envelope = { Envelope.newBuilder().setCheckupReport(it) })

    override val kind = Envelope.PayloadCase.CHECKUP_REQUEST

    override fun onRequest(request: LinkRequest) {
        val report = port()?.report() ?: return run { request.error(ProtoError.Code.UNSUPPORTED) }
        request.reply(Envelope.newBuilder().setCheckupReport(report))
        askers.onAsked(request.session, report)
    }

    /** Something of it may be different now. */
    fun onChanged() = askers.onChanged()

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = askers.onActiveChanged(peerStaticKey, session)
    override fun onClosed(session: ControlSession) = askers.onClosed(session)

    private companion object {
        const val GAP_MS = 2_000L
    }
}
