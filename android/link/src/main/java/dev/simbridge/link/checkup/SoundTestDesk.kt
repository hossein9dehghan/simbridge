package dev.simbridge.link.checkup

import dev.simbridge.link.ask.RequestDesk
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SoundTestRequest.Action
import dev.simbridge.protocol.v1.SoundTestState
import dev.simbridge.protocol.v1.Error as ProtoError

/** The test of a call's sound on this phone; implemented by the app. Methods return at once and may be called from any thread; [state] says what came of it, a little later. */
interface SoundTestPort {
    /** As it is known. Being asked is a reason to look again. */
    fun state(): SoundTestState
    fun start()
    fun stop()

    /** What the user heard of this phone in [step]. */
    fun listened(step: SoundTestState.Step, silent: Boolean)
}

/** The test for the iPhones (`device.md`). */
internal class SoundTestDesk(private val port: () -> SoundTestPort?) : RequestDesk {
    override val kind = Envelope.PayloadCase.SOUND_TEST_REQUEST

    override fun onRequest(request: LinkRequest) {
        val port = port() ?: return run { request.error(ProtoError.Code.UNSUPPORTED) }
        val wish = request.envelope.soundTestRequest
        when (wish.action) {
            Action.GET -> Unit
            Action.START -> port.start()
            Action.STOP -> port.stop()
            Action.LISTENED -> if (wish.step in LISTENED) port.listened(wish.step, wish.silent) else return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
            else -> return run { request.error(ProtoError.Code.INVALID_ARGUMENT) }
        }
        request.reply(Envelope.newBuilder().setSoundTestState(port.state()))
    }

    override fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) = Unit
    override fun onClosed(session: ControlSession) = Unit

    private companion object {
        val LISTENED = setOf(SoundTestState.Step.HEADSET, SoundTestState.Step.MUTE)
    }
}
