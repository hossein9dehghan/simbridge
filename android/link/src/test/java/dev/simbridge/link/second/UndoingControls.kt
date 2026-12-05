package dev.simbridge.link.second

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.link.harness.FakeControls
import dev.simbridge.protocol.v1.ControlItem.Control

/**
 * [FakeControls], and what the helper of the SIM phone does with airplane mode (controls.md): after it is switched on, it is taken back
 * [undoMs] later unless a phone has asked for the controls since. Thread-safe.
 */
internal class UndoingControls(
    private val after: (Long, () -> Unit) -> Unit,
    private val undoMs: Long = 2_000,
    private val changed: () -> Unit,
) : ControlsPort {
    val inner = FakeControls(after, changed)

    /** Taken back, how often. */
    @Volatile var undone = 0
        private set
    private var round = 0
    private var proven = true

    override val allowed get() = inner.allowed
    override fun items() = inner.items()
    override fun watch(watching: Boolean) = inner.watch(watching)

    @Synchronized
    override fun set(control: Control, value: Int) {
        inner.set(control, value)
        if (control != Control.AIRPLANE_MODE || value != 1) return
        val mine = ++round
        proven = false
        // FakeControls has done it 500 ms later and says undo_in_s from then on.
        after(WORK_MS + undoMs) { undo(mine) }
    }

    @Synchronized
    override fun seen() {
        // Only an answer after the change counts: the one that began it does not prove the link.
        if (inner.items().none { it.control == Control.AIRPLANE_MODE && it.working }) proven = true
        inner.seen()
    }

    @Synchronized
    private fun undo(mine: Int) {
        if (mine != round || proven) return
        undone++
        inner.command(listOf("undone", "airplane_mode"))
    }

    fun value(control: Control) = inner.items().first { it.control == control }.value

    private companion object {
        const val WORK_MS = 500L
    }
}
