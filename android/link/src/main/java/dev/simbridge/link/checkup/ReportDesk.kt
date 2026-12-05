package dev.simbridge.link.checkup

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.ProblemReport
import dev.simbridge.protocol.v1.Error as ProtoError

/** What this phone says to a problem report; implemented by the app. Any thread. */
interface ReportPort {
    /** The user of this phone lets an iPhone include it. */
    val allowed: Boolean

    /** The text that this phone's own user is shown; [then] on any thread, null: it could not be made. */
    fun make(then: (String?) -> Unit)
}

/** The Android phone's part of a problem report (`device.md`): only by the wish of the user of this phone. */
internal class ReportDesk(
    private val port: () -> ReportPort?,
    /** Runs an action on the thread of this desk. */
    private val here: (Runnable) -> Unit,
) : RequestDesk {
    private var making = false

    override val kind = Envelope.PayloadCase.PROBLEM_REPORT_REQUEST

    override fun onRequest(request: LinkRequest) {
        val port = port() ?: return run { request.error(ProtoError.Code.UNSUPPORTED) }
        if (!port.allowed) return run { request.reply(answer(false, "")) }
        if (making) return run { request.error(ProtoError.Code.BUSY) }
        making = true
        port.make { text ->
            here {
                making = false
                when {
                    text == null -> request.error(ProtoError.Code.INTERNAL)
                    port.allowed -> request.reply(answer(true, text.take(MOST)))
                    else -> request.reply(answer(false, "")) // meanwhile
                }
            }
        }
    }

    private fun answer(allowed: Boolean, text: String) = Envelope.newBuilder().setProblemReport(ProblemReport.newBuilder().setAllowed(allowed).setText(text))

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = Unit
    override fun onClosed(session: ControlSession) = Unit

    companion object {
        /** It is ASCII. */
        const val MOST = 12_000
    }
}
