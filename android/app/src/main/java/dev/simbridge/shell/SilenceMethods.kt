package dev.simbridge.shell

/**
 * How this phone's own microphone and earpiece are silenced while a call's sound is carried to the iPhone. In each list
 * the first one that the phone accepts is used. One method may stand in both.
 *
 * A method belongs here only after somebody has heard, on that model, that it silences and that capture and injection
 * go on (`ShellMain audio-hold`, `audio-mic`, `audio-ear`).
 */
internal data class SilenceMethods(val mic: List<Setting>, val ear: List<Setting>) {
    /** Something may be tried on this phone. */
    val known get() = mic.isNotEmpty() || ear.isNotEmpty()

    companion object {
        val NONE = SilenceMethods(emptyList(), emptyList())

        /**
         * A Samsung test phone (Android 17), heard on 2026-11-24 in a call that the iPhone carried over Bluetooth: with MIC_MUTE the
         * other side still heard the iPhone clearly; with VOICE_MUTE this phone was silent and the iPhone still heard the other
         * side. VOICE_VOLUME does not go to silence there. With FAKE_HEADSET ([VirtualHeadset], heard on 2026-11-25) nothing at all came from the phone, also where the
         * mute is forgotten for a moment, and the capture is not quieter.
         */
        val TESTED = SilenceMethods(mic = listOf(Setting.MIC_MUTE), ear = listOf(Setting.FAKE_HEADSET, Setting.VOICE_MUTE))

        private val confirmed = mapOf("SM-A546E" to TESTED)

        /** "MIC_MUTE,FAKE_HEADSET/VOICE_MUTE": the microphone's, then the earpiece's. Null: not that. */
        fun parse(text: String): SilenceMethods? {
            val roles = text.split('/').map { role ->
                role.split(',').filter { it.isNotEmpty() }.map { name -> Setting.entries.firstOrNull { it.name == name } ?: return null }
            }
            return if (roles.size == 2) SilenceMethods(roles[0], roles[1]) else null
        }

        fun of(model: String): SilenceMethods = confirmed[model] ?: NONE
    }
}
