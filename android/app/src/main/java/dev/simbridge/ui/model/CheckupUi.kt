package dev.simbridge.ui.model

import dev.simbridge.R
import dev.simbridge.checkup.KeyExpiry
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.ui.Route

/** The check-up in this app's words, and the button for each thing. No Android types but resource numbers. */
internal object CheckupUi {
    enum class Fix(val word: Int) {
        TURN_ON(R.string.turn_on),
        RESTART(R.string.restart),
        BLUETOOTH(R.string.open_bluetooth),
        WIFI(R.string.open_wifi),
        PERMISSIONS(R.string.see_permissions),
        SLEEP(R.string.see_how),
        GUIDE(R.string.see_how),
        PAIR_AGAIN(R.string.sound_pair_again),
        SOUND(R.string.checkup_open_sound),
        DEVELOPER(R.string.open_developer_options),
        RENEW(R.string.sound_pair_again),
        SOUND_TEST(R.string.sound_test_open),
    }

    fun open(items: List<CheckupItem>): List<CheckupItem> = items.filter { it.severity != Severity.OK }
    fun fine(items: List<CheckupItem>): List<CheckupItem> = items.filter { it.severity == Severity.OK }

    /** What the user should look at; notes are not among it. */
    fun count(items: List<CheckupItem>): Int = items.count { it.severity == Severity.PROBLEM || it.severity == Severity.WARNING }

    fun severity(severity: Severity): Int = when (severity) {
        Severity.PROBLEM -> R.string.checkup_problem
        Severity.WARNING -> R.string.checkup_warning
        Severity.OK -> R.string.checkup_ok
        else -> R.string.checkup_note
    }

    fun title(check: Check): Int = when (check) {
        Check.LINK -> R.string.link_switch
        Check.BLUETOOTH -> R.string.bluetooth
        Check.WIFI -> R.string.wifi
        Check.BATTERY -> R.string.sleep_title
        Check.SIM -> R.string.checkup_sim
        Check.PERMISSION_BLUETOOTH -> R.string.perm_bluetooth
        Check.PERMISSION_SMS -> R.string.perm_sms
        Check.PERMISSION_PHONE -> R.string.perm_phone
        Check.PERMISSION_CALLS -> R.string.checkup_calls
        Check.PERMISSION_CALL_LOG -> R.string.perm_call_log
        Check.PERMISSION_CONTACTS -> R.string.perm_contacts
        Check.PERMISSION_SAVE_CONTACTS -> R.string.perm_save_contacts
        Check.PERMISSION_NOTIFICATIONS -> R.string.perm_notifications
        Check.CALL_CONTROL -> R.string.call_control
        Check.HELPER -> R.string.checkup_helper
        Check.WIRELESS_DEBUGGING -> R.string.pairing_title
        Check.HELPER_RETURNS -> R.string.after_restart_title
        Check.HELPER_KEY -> R.string.checkup_key
        Check.CALL_CAPTURE -> R.string.checkup_capture
        Check.CALL_INJECTION -> R.string.checkup_injection
        Check.CALL_SILENCE -> R.string.silence_switch
        Check.CHECK_UNSPECIFIED, Check.UNRECOGNIZED -> R.string.unknown
    }

    /** What is missing and what does not work because of it. */
    fun text(item: CheckupItem): Int = if (notThere(item)) R.string.sound_not_there_text else when (item.check) {
        Check.LINK -> when (item.reason) {
            Reason.OFF -> R.string.link_off
            Reason.FAILED -> R.string.link_failed
            else -> R.string.link_starting
        }
        Check.BLUETOOTH -> when (item.reason) {
            Reason.OFF -> R.string.task_bluetooth_text
            Reason.NOT_ALLOWED -> R.string.perm_bluetooth_reason
            Reason.NOT_AVAILABLE -> R.string.bluetooth_unavailable
            Reason.FAILED -> R.string.task_restart_bluetooth_text
            Reason.STARTING -> R.string.bluetooth_starting
            else -> R.string.bluetooth_off
        }
        Check.WIFI -> R.string.checkup_wifi_text
        Check.BATTERY -> if (item.reason == Reason.RESTRICTED) R.string.sleep_restricted_text else R.string.sleep_why
        Check.SIM -> if (item.reason == Reason.UNKNOWN) R.string.sims_not_allowed else R.string.sims_none
        Check.PERMISSION_BLUETOOTH -> R.string.perm_bluetooth_reason
        Check.PERMISSION_SMS -> R.string.perm_sms_reason
        Check.PERMISSION_PHONE -> R.string.perm_phone_reason
        Check.PERMISSION_CALLS -> R.string.checkup_calls_text
        Check.PERMISSION_CALL_LOG -> R.string.perm_call_log_reason
        Check.PERMISSION_CONTACTS -> R.string.perm_contacts_reason
        Check.PERMISSION_SAVE_CONTACTS -> R.string.perm_save_contacts_reason
        Check.PERMISSION_NOTIFICATIONS -> R.string.perm_notifications_reason
        Check.CALL_CONTROL -> if (item.reason == Reason.NOT_AVAILABLE) R.string.call_control_not_there else R.string.call_control_reason
        Check.HELPER -> when (item.reason) {
            Reason.OFF -> R.string.sound_off_text
            Reason.NOT_PAIRED -> R.string.sound_not_paired
            Reason.NO_WIFI -> R.string.sound_no_wifi
            Reason.DEVELOPER_OPTIONS_OFF -> R.string.sound_developer_off
            Reason.WIRELESS_DEBUGGING_OFF -> R.string.sound_wireless_off
            Reason.OTHER_WIFI -> R.string.sound_not_here
            Reason.STARTING -> R.string.sound_starting_text
            Reason.OLD_VERSION -> R.string.checkup_old_helper
            else -> R.string.sound_not_started
        }
        Check.WIRELESS_DEBUGGING -> if (item.severity == Severity.NOTE) R.string.checkup_wireless_text else R.string.sound_wireless_off
        Check.HELPER_RETURNS -> R.string.after_restart_by_hand
        Check.HELPER_KEY -> when (item.reason) {
            Reason.EXPIRES_SOON -> if (item.value >= KeyExpiry.LIMIT_DAYS) R.string.key_over_text else R.string.key_soon_text
            Reason.UNKNOWN -> R.string.checkup_key_unknown
            else -> if (item.severity == Severity.PROBLEM) R.string.sound_not_paired else R.string.task_sound_setup_text
        }
        Check.CALL_CAPTURE, Check.CALL_INJECTION -> when (item.reason) {
            Reason.NOT_TRIED -> R.string.checkup_not_tried
            Reason.NOT_CONFIRMED -> R.string.capture_unconfirmed
            else -> R.string.checkup_injection_none
        }
        Check.CALL_SILENCE -> when (item.reason) {
            Reason.SWITCHED_OFF_HERE -> R.string.checkup_silence_off
            Reason.NOT_AVAILABLE -> R.string.silence_none
            else -> R.string.silence_unknown
        }
        Check.CHECK_UNSPECIFIED, Check.UNRECOGNIZED -> R.string.unknown
    }

    /** This version of Android has no helper (`Versions`). */
    private fun notThere(item: CheckupItem) = item.reason == Reason.NOT_AVAILABLE && item.severity == Severity.NOTE && item.check != Check.CALL_CONTROL

    /** Null: there is nothing to press, only to wait, or to know. */
    fun fix(item: CheckupItem): Fix? = if (item.reason == Reason.NOT_AVAILABLE && (item.check != Check.CALL_SILENCE || notThere(item))) null else when (item.check) {
        Check.LINK -> when (item.reason) {
            Reason.OFF -> Fix.TURN_ON
            Reason.FAILED -> Fix.RESTART
            else -> null
        }
        Check.BLUETOOTH -> when (item.reason) {
            Reason.OFF -> Fix.BLUETOOTH
            Reason.NOT_ALLOWED -> Fix.PERMISSIONS
            Reason.FAILED -> Fix.RESTART
            else -> null
        }
        Check.WIFI -> Fix.WIFI
        Check.BATTERY -> Fix.SLEEP
        Check.SIM -> if (item.reason == Reason.UNKNOWN) Fix.PERMISSIONS else null
        Check.PERMISSION_BLUETOOTH, Check.PERMISSION_SMS, Check.PERMISSION_PHONE, Check.PERMISSION_CALLS, Check.PERMISSION_CALL_LOG, Check.PERMISSION_CONTACTS,
        Check.PERMISSION_SAVE_CONTACTS, Check.PERMISSION_NOTIFICATIONS, Check.CALL_CONTROL,
        -> Fix.PERMISSIONS
        Check.HELPER -> when (item.reason) {
            Reason.STARTING, Reason.OLD_VERSION -> null
            Reason.NOT_PAIRED -> Fix.PAIR_AGAIN
            Reason.NO_WIFI -> Fix.WIFI
            Reason.WIRELESS_DEBUGGING_OFF, Reason.OTHER_WIFI -> Fix.DEVELOPER
            Reason.DEVELOPER_OPTIONS_OFF -> Fix.GUIDE
            else -> Fix.SOUND
        }
        Check.WIRELESS_DEBUGGING -> if (item.severity == Severity.NOTE) null else Fix.DEVELOPER
        Check.HELPER_RETURNS -> Fix.SOUND
        Check.CALL_SILENCE -> if (item.reason == Reason.SWITCHED_OFF_HERE) Fix.SOUND else Fix.SOUND_TEST
        Check.HELPER_KEY -> when {
            item.reason == Reason.NOT_PAIRED -> if (item.severity == Severity.PROBLEM) Fix.PAIR_AGAIN else Fix.GUIDE
            item.reason == Reason.EXPIRES_SOON -> Fix.RENEW
            else -> null
        }
        Check.CALL_CAPTURE, Check.CALL_INJECTION, Check.CHECK_UNSPECIFIED, Check.UNRECOGNIZED -> null
    }

    fun run(fix: Fix, adbPaired: Boolean, actions: Actions, open: (String) -> Unit) {
        when (fix) {
            Fix.TURN_ON -> actions.turnOn()
            Fix.RESTART -> actions.restartLink()
            Fix.BLUETOOTH -> actions.openBluetooth()
            Fix.WIFI -> actions.openWifi()
            Fix.PERMISSIONS -> open(Route.PERMISSIONS)
            Fix.SLEEP -> open(Route.SLEEP)
            Fix.GUIDE, Fix.PAIR_AGAIN -> open(Route.GUIDE)
            Fix.SOUND -> open(if (adbPaired) Route.SOUND else Route.GUIDE)
            Fix.DEVELOPER -> actions.openDeveloperOptions()
            Fix.RENEW -> open(Route.RENEW)
            Fix.SOUND_TEST -> open(Route.SOUND_TEST)
        }
    }
}
