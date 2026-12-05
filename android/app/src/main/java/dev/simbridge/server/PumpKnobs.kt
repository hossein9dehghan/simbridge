package dev.simbridge.server

import dev.simbridge.link.audio.SoundGain
import dev.simbridge.shell.DebugProps

/** What may be tried during a call; the defaults are what release builds have. */
internal class PumpKnobs(val uplinkDb: Int = 0, val downlinkDb: Int = 0, val target: Int = TARGET, val level: Boolean = true) {
    override fun equals(other: Any?) = other is PumpKnobs && other.uplinkDb == uplinkDb && other.downlinkDb == downlinkDb && other.target == target && other.level == level
    override fun hashCode() = (uplinkDb * 31 * 31 + downlinkDb * 31 + target) * 2 + (if (level) 1 else 0)
    override fun toString() = "$uplinkDb/$downlinkDb dB, $target, $level"

    companion object {
        /** Frames that wait in the server: one answer may come a little late. */
        const val TARGET = 2

        /** Debug builds look at the phone's properties; others, and phones that do not let the app read them, get the defaults. */
        fun now(number: (String) -> Int? = DebugProps::number) = PumpKnobs(
            uplinkDb = db(number("uplink_db")),
            downlinkDb = db(number("downlink_db")),
            target = number("pump_target")?.takeIf { it in 1..TARGET } ?: TARGET,
            level = number("level") != 0,
        )

        private fun db(wanted: Int?) = wanted?.coerceIn(SoundGain.LOWEST_DB, SoundGain.HIGHEST_DB) ?: 0
    }
}
