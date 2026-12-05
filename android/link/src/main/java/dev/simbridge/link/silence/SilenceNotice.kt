package dev.simbridge.link.silence

/**
 * Says on this phone why it is silent in a call, for as long as it is, with the way to take the call back. Use from one thread.
 */
internal class SilenceNotice(
    private val view: View,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
) {
    interface View {
        /** Again and again while it is shown: it disappears by itself when nobody does. */
        fun show()
        fun hide()
    }

    private var silent = false
    private var shown = false
    private var round = 0

    fun onSilence(silent: Boolean) {
        if (this.silent == silent) return
        this.silent = silent
        val mine = ++round
        if (silent) {
            show(mine)
        } else if (shown) {
            later(GAP_MS) { if (mine == round) hide() } // the sound may just be changing its way
        }
    }

    private fun show(mine: Int) {
        shown = true
        view.show()
        later(AGAIN_MS) { if (mine == round && shown) show(mine) }
    }

    /** The call is over, or goes on here. */
    fun end() {
        round++
        silent = false
        hide()
    }

    private fun hide() {
        if (!shown) return
        shown = false
        view.hide()
    }

    companion object {
        const val GAP_MS = 2_000L
        const val AGAIN_MS = 60_000L

        /** After this without being shown again it disappears, for example because our process ended. */
        const val LIFE_MS = 150_000L
    }
}
