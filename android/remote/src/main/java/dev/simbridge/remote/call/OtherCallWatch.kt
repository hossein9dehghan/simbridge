package dev.simbridge.remote.call

/**
 * Whether this phone has a call that is not ours (its own SIM, another app), from the mode of its sound: Telecom says so only to apps that may read the state of
 * the phone, and SimBridge does not ask for that. Pure; looked at every now and then while a call of ours is there.
 */
class OtherCallWatch {
    enum class Mode { NORMAL, RINGTONE, IN_CALL, IN_COMMUNICATION }

    private var isThere = false
    private var looks = 0

    /** [talks]: a call of ours talks or is dialled; [rings]: one of ours rings. True or false: news. Null: as before. */
    fun look(mode: Mode, talks: Boolean, rings: Boolean): Boolean? {
        val other = when (mode) {
            Mode.NORMAL -> false
            Mode.IN_CALL -> true
            Mode.RINGTONE -> !rings
            Mode.IN_COMMUNICATION -> !talks
        }
        if (other == isThere) {
            looks = 0
            return null
        }
        // Between two calls the mode changes for a moment.
        if (++looks < NEEDED) return null
        looks = 0
        isThere = other
        return other
    }

    /** No call of ours is left. */
    fun reset() {
        isThere = false
        looks = 0
    }

    private companion object {
        const val NEEDED = 2
    }
}
