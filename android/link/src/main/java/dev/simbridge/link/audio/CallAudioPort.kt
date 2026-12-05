package dev.simbridge.link.audio

/**
 * While a call's sound is carried: whether this phone's own microphone and earpiece are silent, so that it neither sends
 * nor plays the call. [takenBack]: they were, until something on this phone undid it again and again; the phone is not silent in this call any more.
 */
data class PhoneSilence(val mic: Boolean = false, val ear: Boolean = false, val takenBack: Boolean = false) {
    companion object {
        val NONE = PhoneSilence()
    }
}

/**
 * The sound of the phone call, implemented by the app with its shell server. A frame is 20 ms of PCM, 16 kHz mono signed
 * 16 bit little-endian, [FRAME_BYTES] bytes.
 */
fun interface CallAudioPort {
    /**
     * Starts both directions. Must not block: whether it works is told later ([Callbacks.onClosed]). Null when there is
     * no way right now.
     */
    fun open(callbacks: Callbacks): AutoCloseable?

    /** A call rings or is dialled, and an iPhone may take it; also when there is no way to carry it. Must not block. */
    fun prepare() = Unit

    /** An iPhone takes a call that is dialled, answered or moved for it now. Its sound follows. Must not block, like the two others. */
    fun take() = Unit

    /** That call has another state. */
    fun changed(active: Boolean) = Unit

    /** It ended, or is not the iPhone's any more. */
    fun over() = Unit

    /** It ended, just before [over]. */
    fun ended() = Unit

    /** One more call rings on this phone, whoever will take it; and none does any more. Must not block. */
    fun rings() = Unit
    fun ringsNoMore() = Unit

    /** Called on the port's own thread. */
    interface Callbacks {
        /** What the other party says. [index] counts frames from any start; a gap means lost frames. */
        fun onDownlink(index: Long, frame: ByteArray)

        /** The next frame for the other party, or null for silence. Asked about once every 20 ms. */
        fun nextUplink(): ByteArray?

        /** What this phone does with the call itself; NONE until the first one and after [onClosed]. */
        fun onSilence(state: PhoneSilence) = Unit

        /** It ended or could not start. Called once, also after close. */
        fun onClosed()
    }

    companion object {
        const val FRAME_MS = 20
        const val FRAME_BYTES = 640
    }
}
