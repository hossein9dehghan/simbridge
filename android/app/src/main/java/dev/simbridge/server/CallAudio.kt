package dev.simbridge.server

import dev.simbridge.checkup.Versions

/** What the iPhone is told about call audio (`DeviceStatus`): it needs the shell server. */
internal object CallAudio {
    /**
     * Null when ready, otherwise one of the fixed words in the proto. A fixed text: the supervisor's own one may contain what adb said.
     * [forgotten]: Wireless debugging does not know our key any more.
     */
    fun unavailableReason(state: Supervisor.State, block: Block? = null, forgotten: Boolean = false): String? = when (state) {
        Supervisor.State.CONNECTED -> null
        Supervisor.State.OFF, Supervisor.State.STOPPING -> "helper_off"
        Supervisor.State.WAIT_ATTACH, Supervisor.State.STARTING, Supervisor.State.AWAIT_ATTACH -> "helper_starting"
        Supervisor.State.BACKOFF -> if (forgotten) "not_paired" else "not_connected"
        Supervisor.State.WAITING -> if (forgotten) "not_paired" else when (block) {
            Block.NO_WIFI -> "no_wifi"
            Block.DEVELOPER_OFF -> "developer_options_off"
            Block.OFF, Block.SWITCHED_OFF -> "wireless_debugging_off"
            Block.OTHER_WIFI, Block.NOT_HERE -> "other_wifi"
            null -> "not_connected"
        }
    }

    /** [versions]: what this Android has at all. */
    fun unavailableReason(s: ServerLink.Snapshot, versions: Versions): String? = if (versions.helper) unavailableReason(s.state, s.block, s.forgotten) else NOT_THERE

    /** Not among the words of the first iPhone apps, which then say "not connected". */
    const val NOT_THERE = "old_android"
}
