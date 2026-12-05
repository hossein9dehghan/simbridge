package dev.simbridge.ui

import dev.simbridge.R
import dev.simbridge.checkup.Versions

/** The words that differ on Android 8 and 9 (API 26 to 28), so that every case has a test. Everything that is not there at all is in [Versions]. */
internal object OldAndroidTexts {
    /** The SIM phone's files page. */
    fun filesHow(v: Versions): Int = if (v.downloads) R.string.files_how else R.string.files_how_old

    /** The second phone's files page. */
    fun filesWhere(v: Versions): Int = if (v.downloads) R.string.r_files_where else R.string.r_files_where_old

    /** "What is kept here" of the privacy page, for files; [text] stays for everything else. */
    fun kept(text: Int, v: Versions): Int = when {
        v.downloads -> text
        text == R.string.privacy_kept_files_text -> R.string.privacy_kept_files_text_old
        text == R.string.r_kept_files_text -> R.string.r_kept_files_text_old
        else -> text
    }

    /** The SIM phone's sound page, under "not on this Android": what else is less than on newer ones. Empty from Android 9 on. */
    fun soundNotes(v: Versions): List<Int> = listOfNotNull(R.string.old_end_call.takeIf { !v.endCall })

    /** No sound came over Bluetooth on the second phone. */
    fun noSoundBluetooth(v: Versions): Int = if (v.l2cap) R.string.call_no_sound_bluetooth else R.string.call_no_sound_bluetooth_old
}
