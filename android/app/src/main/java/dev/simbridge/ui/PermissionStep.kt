package dev.simbridge.ui

import android.Manifest
import android.annotation.SuppressLint
import dev.simbridge.R
import dev.simbridge.checkup.Versions

/** One question to the user, always after a tap. The order is the order on the screen. */
@SuppressLint("InlinedApi") // only names; asked for where Android knows them
internal enum class PermissionStep(val permissions: List<String>, val title: Int, val reason: Int) {
    BLUETOOTH(
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE),
        R.string.perm_bluetooth, R.string.perm_bluetooth_reason,
    ),
    SMS(
        listOf(Manifest.permission.READ_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.SEND_SMS),
        R.string.perm_sms, R.string.perm_sms_reason,
    ),
    PHONE(
        listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS),
        R.string.perm_phone, R.string.perm_phone_reason,
    ),
    ANSWER_CALLS(
        listOf(Manifest.permission.ANSWER_PHONE_CALLS),
        R.string.perm_answer, R.string.perm_answer_reason,
    ),
    PLACE_CALLS(
        listOf(Manifest.permission.CALL_PHONE),
        R.string.perm_place, R.string.perm_place_reason,
    ),
    CALL_LOG(
        listOf(Manifest.permission.READ_CALL_LOG),
        R.string.perm_call_log, R.string.perm_call_log_reason,
    ),
    CONTACTS(
        listOf(Manifest.permission.READ_CONTACTS),
        R.string.perm_contacts, R.string.perm_contacts_reason,
    ),
    SAVE_CONTACTS(
        listOf(Manifest.permission.WRITE_CONTACTS),
        R.string.perm_save_contacts, R.string.perm_save_contacts_reason,
    ),
    NOTIFICATIONS(
        listOf(Manifest.permission.POST_NOTIFICATIONS),
        R.string.perm_notifications, R.string.perm_notifications_reason,
    ),
    ;

    enum class State {
        GRANTED,

        /** The system can show its question. */
        ASK,

        /** The system does not ask any more; only its settings page helps. */
        SETTINGS,
    }

    companion object {
        /** Request codes are the ordinals, offset so that they are not 0. */
        const val FIRST_REQUEST = 100

        fun ofRequest(code: Int): PermissionStep? = entries.getOrNull(code - FIRST_REQUEST)

        /**
         * [answered]: the user has answered this question before. [rationale]: the system says that asking again is
         * possible (it says so only after a first refusal). [askable]: this Android version has such a question.
         */
        fun state(granted: Boolean, answered: Boolean, rationale: Boolean, askable: Boolean): State = when {
            granted -> State.GRANTED
            !askable || (answered && !rationale) -> State.SETTINGS
            else -> State.ASK
        }
    }

    /** What there is to ask for. */
    fun permissions(versions: Versions): List<String> = if (this == BLUETOOTH && !versions.bluetoothAsks) emptyList() else permissions

    val requestCode: Int get() = FIRST_REQUEST + ordinal
}
