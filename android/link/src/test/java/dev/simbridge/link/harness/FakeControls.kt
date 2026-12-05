package dev.simbridge.link.harness

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason

/** A phone that changes what it is told to after a moment, as the last `next` says. Thread-safe. */
internal class FakeControls(private val after: (Long, () -> Unit) -> Unit, private val changed: () -> Unit = {}, private val out: (String) -> Unit = {}) : ControlsPort {
    private val items = LinkedHashMap<Control, ControlItem>()
    private var next = "works"
    override var allowed = true
    val begun = ArrayList<Pair<Control, Int>>()
    var proofs = 0
    var watched = false
        private set

    init {
        for (control in Control.values()) if (control != Control.UNRECOGNIZED && control != Control.CONTROL_UNSPECIFIED) {
            items[control] = ControlItem.newBuilder().setControl(control).setKnown(control != Control.RESTART && control != Control.REFRESH_NETWORK)
                .setValue(if (control == Control.DATA_SIM || control in ON) 1 else 0).setMost(if (control == Control.RING_VOLUME) 15 else 0).build()
        }
        for (control in ControlsPort.NETWORK_MODES) edit(control) {
            setValue(5)
            addAllOptions(listOf(5, 4, 3, 2))
        }
    }

    @Synchronized
    override fun items(): List<ControlItem> = items.values.toList()

    @Synchronized
    fun edit(control: Control, change: ControlItem.Builder.() -> Unit) {
        items[control] = items.getValue(control).toBuilder().apply(change).build()
    }

    @Synchronized
    override fun set(control: Control, value: Int) {
        begun += control to value
        out("CONTROL $control $value next=$next")
        val end = next
        next = "works"
        edit(control) { setWorking(true).clearFailed() }
        after(WORK_MS) {
            edit(control) {
                clearWorking()
                if (end != "works") setFailed(Reason.FAILED) else if (known) setValue(value)
                if (end == "works" && control == Control.AIRPLANE_MODE) setUndoInS(if (value == 1) 60 else 0)
                if (end == "works" && control in ControlsPort.NETWORK_MODES) setUndoInS(60)
            }
            changed()
        }
    }

    @Synchronized
    override fun seen() {
        proofs++
        for (control in items.keys.toList()) edit(control) { clearUndoInS() }
    }

    override fun watch(watching: Boolean) {
        watched = watching
    }

    /** On the phone itself. */
    fun command(words: List<String>) {
        val control = Control.values().firstOrNull { it.name.equals(words.getOrNull(1), ignoreCase = true) && it in items }
        when (words.getOrNull(0)) {
            "allow" -> allowed = words.getOrNull(1) != "off"
            "next" -> next = words.getOrElse(1) { "works" }
            "value" -> if (control != null) edit(control) { setValue(words.getOrNull(2)?.toIntOrNull() ?: 0) }
            "reason" -> if (control != null) edit(control) { setReason(Reason.values().firstOrNull { it.name.equals(words.getOrNull(2), ignoreCase = true) && it != Reason.UNRECOGNIZED } ?: Reason.REASON_UNSPECIFIED) }
            "undone" -> if (control != null) edit(control) { setValue(0).clearUndoInS().setFailed(Reason.UNDONE) }
        }
        changed()
        out("CONTROL allowed=$allowed proofs=$proofs")
    }

    private companion object {
        const val WORK_MS = 500L
        val ON = setOf(Control.MOBILE_DATA, Control.WIFI, Control.LOCATION, Control.SCREEN)
    }
}
