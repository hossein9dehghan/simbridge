package dev.simbridge.checkup

/**
 * When the user is told that Android will forget the helper's pairing. A connection over Wi-Fi does not renew it (AOSP, `adbd_wifi_secure_connect` and
 * MSG_WIFI_DEVICE_CONNECTED: only a cable's connection and a pairing set the time), so only pairing again, or switching the limit off, helps. No Android types.
 */
internal object KeyExpiry {
    enum class Stage { NONE, SOON, LAST_DAY, OVER }

    /** [days] since the pairing, null = unknown. [expires] false: the user switched Android's limit off. */
    fun stage(wanted: Boolean, expires: Boolean?, days: Int?): Stage = when {
        !wanted || expires == false || days == null || days < Checkup.KEY_DAYS -> Stage.NONE
        days >= LIMIT_DAYS -> Stage.OVER
        days == LIMIT_DAYS - 1 -> Stage.LAST_DAY
        else -> Stage.SOON
    }

    /** Each stage is said once for one pairing. [told]: what was said last, as [note] wrote it. */
    fun tell(stage: Stage, pairedAtMs: Long, told: String?): Boolean {
        if (stage == Stage.NONE) return false
        val (at, was) = told.orEmpty().split(' ').let { (it.getOrNull(0)?.toLongOrNull() ?: 0L) to (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        return at != pairedAtMs || stage.ordinal > was
    }

    fun note(stage: Stage, pairedAtMs: Long) = "$pairedAtMs ${stage.ordinal}"

    /** Android's own default. */
    const val LIMIT_DAYS = 7
}
