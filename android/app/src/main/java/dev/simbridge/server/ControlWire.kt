package dev.simbridge.server

import dev.simbridge.link.controls.ControlsPort
import dev.simbridge.protocol.v1.ControlItem.Control
import dev.simbridge.protocol.v1.ControlItem.Reason

/** What the shell server says about the controls (CONTROL_STATE_OK). Their values are not in it: the app reads them itself. */
internal data class ControlReport(
    /** Asked for, and not over. */
    val working: Set<Control> = emptySet(),
    /** How the last wish ended, if not well, for a minute. */
    val failed: Map<Control, Reason> = emptyMap(),
    /** Seconds until it is taken back, unless an iPhone is there. */
    val undo: Map<Control, Int> = emptyMap(),
) {
    fun encode(): ByteArray = Fields.encode(
        (working + failed.keys + undo.keys).associate { control ->
            control.name.lowercase() to "${if (control in working) 1 else 0} ${failed[control]?.name ?: "-"} ${undo[control] ?: 0}"
        },
    )

    companion object {
        /** A control that a newer server may know and we do not is left out; such a reason is FAILED. */
        fun decode(payload: ByteArray): ControlReport {
            val working = LinkedHashSet<Control>()
            val failed = LinkedHashMap<Control, Reason>()
            val undo = LinkedHashMap<Control, Int>()
            for ((key, value) in Fields.decode(payload)) {
                val control = control(key) ?: continue
                val parts = value.split(' ')
                val left = parts.getOrNull(2)?.toIntOrNull() ?: throw WireException(ErrorCode.BAD_FRAME, "bad control")
                if (parts[0] == "1") working += control
                if (parts[1] != "-") failed[control] = Reason.values().firstOrNull { it.name == parts[1] } ?: Reason.FAILED
                if (left > 0) undo[control] = left
            }
            return ControlReport(working, failed, undo)
        }

        fun encodeModes(modes: Map<Control, NetworkMode>?): ByteArray = Fields.encode(
            if (modes == null) emptyMap() else mapOf(READ to "1") + modes.entries.associate { (control, mode) -> control.name.lowercase() to "${mode.value} ${mode.options.joinToString(",")}" },
        )

        /** Null: not read yet. */
        fun decodeModes(payload: ByteArray): Map<Control, NetworkMode>? {
            val fields = Fields.decode(payload)
            if (READ !in fields) return null
            return buildMap {
                for (control in ControlsPort.NETWORK_MODES) {
                    val parts = fields[control.name.lowercase()]?.split(' ') ?: continue
                    val value = parts[0].toIntOrNull()
                    val options = parts.getOrNull(1)?.split(',')?.map { it.toIntOrNull() }
                    if (value == null || options == null || null in options) throw WireException(ErrorCode.BAD_FRAME, "bad network mode")
                    put(control, NetworkMode(value, options.filterNotNull()))
                }
            }
        }

        private const val READ = "read"

        private fun control(key: String) =
            Control.values().firstOrNull { it.name.lowercase() == key && it != Control.UNRECOGNIZED && it != Control.CONTROL_UNSPECIFIED }

        /** The payload of CONTROL_SET. */
        fun wish(control: Control, value: Int): ByteArray = Fields.encode(mapOf("control" to control.name.lowercase(), "value" to value.toString()))

        /** Null: nothing that this version knows. */
        fun decodeWish(payload: ByteArray): Pair<Control, Int>? {
            val fields = Fields.decode(payload)
            return (fields["control"]?.let(::control) ?: return null) to (fields["value"]?.toIntOrNull() ?: return null)
        }
    }
}

/** The app's side of the messages. */
internal interface ControlRequests {
    fun controlState(): ControlReport
    fun controlSet(control: Control, value: Int): ControlReport

    /** An iPhone has just asked: the link works. */
    fun controlSeen(): ControlReport

    /** What only the server can read. Null: not read yet, or an older server. */
    fun networkModes(): Map<Control, NetworkMode>? = null
}
