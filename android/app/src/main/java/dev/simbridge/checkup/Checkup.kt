package dev.simbridge.checkup

import dev.simbridge.link.LinkState
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.protocol.v1.CheckupReport
import dev.simbridge.server.Block
import dev.simbridge.server.Supervisor

/** What [Checkup] judges. No names, numbers or networks. Null: Android does not say. */
internal data class CheckupFacts(
    val linkEnabled: Boolean = true,
    val phase: LinkState.Phase = LinkState.Phase.ON,
    val bluetooth: LinkState.Bluetooth = LinkState.Bluetooth.READY,
    val wifiOn: Boolean? = true,
    val wifiConnected: Boolean? = true,
    val exempt: Boolean = true,
    val restricted: Boolean = false,
    val sims: Int? = 1,
    val permissions: Map<Check, Allowed> = emptyMap(),
    val callControl: Boolean = true,
    val helperWanted: Boolean = true,
    val helper: Supervisor.State = Supervisor.State.CONNECTED,
    val block: Block? = null,
    /** The helper that runs is of another version. */
    val oldHelper: Boolean = false,
    /** Wireless debugging refused our key. */
    val forgotten: Boolean = false,
    val developerOptions: Boolean? = true,
    val wirelessDebugging: Boolean? = true,
    val returns: Boolean = true,
    /** Since the pairing that we know of. */
    val keyDays: Int? = 0,
    /** False: "Disable adb authorization timeout" is on. */
    val keyExpires: Boolean? = true,
    val sound: SoundSeen? = null,
    val silenceKnown: Boolean = true,
    /** Everything was tried on this phone, and nothing silences it. */
    val silenceHopeless: Boolean = false,
    val silenceWanted: Boolean = true,
    val versions: Versions = Versions(),
) {
    enum class Allowed { ALL, SOME, NONE }
}

/** The last call with sound: the number of the source it was captured from, and how the voice got in (0: not at all). */
internal data class SoundSeen(val capture: Int, val injection: Int)

/** What SimBridge needs on this phone, judged (`device.md`). No Android types. */
internal object Checkup {
    /** Android's own limit is 7 days. */
    const val KEY_DAYS = 5

    /** Problems first, then in the order in which they are worth fixing. */
    fun items(facts: CheckupFacts): List<CheckupItem> = judged(facts)
        .map { if (it.check in OF_THE_HELPER && !facts.versions.helper) item(it.check, Severity.NOTE, Reason.NOT_AVAILABLE) else it }
        .sortedByDescending { it.severity.number }

    /** What there is nothing of where this Android has no way for a helper. */
    private val OF_THE_HELPER = setOf(
        Check.HELPER, Check.HELPER_KEY, Check.WIRELESS_DEBUGGING, Check.HELPER_RETURNS, Check.CALL_CAPTURE, Check.CALL_INJECTION, Check.CALL_SILENCE,
    )

    fun report(facts: CheckupFacts, manufacturer: String, model: String, release: String, sdk: Int, app: String): CheckupReport =
        CheckupReport.newBuilder().addAllItems(items(facts)).setManufacturer(manufacturer).setModel(model).setAndroidRelease(release).setAndroidSdk(sdk)
            .setAppVersion(app).build()

    private fun judged(f: CheckupFacts): List<CheckupItem> = buildList {
        add(link(f))
        permission(f, Check.PERMISSION_BLUETOOTH, none = Severity.PROBLEM, some = Severity.PROBLEM)
        add(bluetooth(f))
        add(battery(f))
        permission(f, Check.PERMISSION_SMS, none = Severity.PROBLEM, some = Severity.PROBLEM)
        permission(f, Check.PERMISSION_PHONE, none = Severity.PROBLEM, some = Severity.WARNING)
        permission(f, Check.PERMISSION_CALLS, none = Severity.PROBLEM, some = Severity.PROBLEM)
        add(
            when (f.sims) {
                null -> item(Check.SIM, Severity.NOTE, Reason.UNKNOWN)
                0 -> item(Check.SIM, Severity.PROBLEM, Reason.NOT_AVAILABLE)
                else -> item(Check.SIM)
            },
        )
        add(helper(f))
        add(key(f))
        add(wireless(f))
        add(if (f.returns) item(Check.HELPER_RETURNS) else item(Check.HELPER_RETURNS, if (f.helperWanted) Severity.WARNING else Severity.NOTE, Reason.NOT_ALLOWED))
        add(
            when {
                f.callControl -> item(Check.CALL_CONTROL)
                !f.versions.callControl -> item(Check.CALL_CONTROL, Severity.NOTE, Reason.NOT_AVAILABLE)
                else -> item(Check.CALL_CONTROL, Severity.WARNING, Reason.NOT_ALLOWED)
            },
        )
        permission(f, Check.PERMISSION_CALL_LOG, none = Severity.WARNING, some = Severity.WARNING)
        add(
            when {
                f.wifiConnected == true -> item(Check.WIFI)
                f.wifiOn == false -> item(Check.WIFI, Severity.NOTE, Reason.OFF)
                f.wifiConnected == null -> item(Check.WIFI, Severity.NOTE, Reason.UNKNOWN)
                else -> item(Check.WIFI, Severity.NOTE, Reason.NOT_CONNECTED)
            },
        )
        for (check in listOf(Check.PERMISSION_CONTACTS, Check.PERMISSION_SAVE_CONTACTS, Check.PERMISSION_NOTIFICATIONS)) permission(f, check, Severity.NOTE, Severity.NOTE)
        val seen = f.sound
        add(if (seen == null) item(Check.CALL_CAPTURE, Severity.NOTE, if (f.versions.captureKnown) Reason.NOT_TRIED else Reason.NOT_CONFIRMED) else item(Check.CALL_CAPTURE, value = seen.capture))
        add(
            when (seen?.injection) {
                null -> item(Check.CALL_INJECTION, Severity.NOTE, Reason.NOT_TRIED)
                0 -> item(Check.CALL_INJECTION, Severity.PROBLEM, Reason.NOT_AVAILABLE)
                else -> item(Check.CALL_INJECTION, value = seen.injection)
            },
        )
        add(
            when {
                !f.silenceWanted -> item(Check.CALL_SILENCE, Severity.NOTE, Reason.SWITCHED_OFF_HERE)
                f.silenceHopeless -> item(Check.CALL_SILENCE, Severity.WARNING, Reason.NOT_AVAILABLE)
                !f.silenceKnown -> item(Check.CALL_SILENCE, Severity.NOTE, Reason.NOT_CONFIRMED)
                else -> item(Check.CALL_SILENCE)
            },
        )
    }

    private fun MutableList<CheckupItem>.permission(f: CheckupFacts, check: Check, none: Severity, some: Severity) {
        add(
            when (f.permissions[check] ?: CheckupFacts.Allowed.ALL) {
                CheckupFacts.Allowed.ALL -> item(check)
                CheckupFacts.Allowed.SOME -> item(check, some, Reason.PARTLY_ALLOWED)
                CheckupFacts.Allowed.NONE -> item(check, none, Reason.NOT_ALLOWED)
            },
        )
    }

    private fun link(f: CheckupFacts) = when {
        !f.linkEnabled -> item(Check.LINK, Severity.PROBLEM, Reason.OFF)
        f.phase == LinkState.Phase.FAILED -> item(Check.LINK, Severity.PROBLEM, Reason.FAILED)
        f.phase == LinkState.Phase.OFF -> item(Check.LINK, Severity.NOTE, Reason.STARTING)
        else -> item(Check.LINK)
    }

    private fun bluetooth(f: CheckupFacts) = when (f.bluetooth) {
        LinkState.Bluetooth.READY -> item(Check.BLUETOOTH)
        LinkState.Bluetooth.STARTING -> item(Check.BLUETOOTH, Severity.NOTE, Reason.STARTING)
        LinkState.Bluetooth.ADAPTER_OFF -> item(Check.BLUETOOTH, Severity.PROBLEM, Reason.OFF)
        LinkState.Bluetooth.NO_PERMISSION -> item(Check.BLUETOOTH, Severity.PROBLEM, Reason.NOT_ALLOWED)
        LinkState.Bluetooth.UNAVAILABLE -> item(Check.BLUETOOTH, Severity.PROBLEM, Reason.NOT_AVAILABLE)
        LinkState.Bluetooth.FAILED -> item(Check.BLUETOOTH, Severity.PROBLEM, Reason.FAILED)
        LinkState.Bluetooth.OFF -> item(Check.BLUETOOTH, Severity.NOTE, Reason.UNKNOWN) // the connection is off; that is said already
    }

    private fun battery(f: CheckupFacts) = when {
        f.restricted -> item(Check.BATTERY, Severity.PROBLEM, Reason.RESTRICTED)
        !f.exempt -> item(Check.BATTERY, Severity.WARNING, Reason.MAY_SLEEP)
        else -> item(Check.BATTERY)
    }

    private fun helper(f: CheckupFacts): CheckupItem {
        fun problem(reason: Reason) = item(Check.HELPER, Severity.PROBLEM, reason)
        return when {
            f.helper == Supervisor.State.CONNECTED -> if (f.oldHelper) item(Check.HELPER, Severity.NOTE, Reason.OLD_VERSION) else item(Check.HELPER)
            !f.helperWanted -> item(Check.HELPER, Severity.WARNING, Reason.OFF)
            f.forgotten -> problem(Reason.NOT_PAIRED)
            f.helper == Supervisor.State.WAITING -> problem(
                when (f.block) {
                    Block.NO_WIFI -> Reason.NO_WIFI
                    Block.DEVELOPER_OFF -> Reason.DEVELOPER_OPTIONS_OFF
                    Block.OFF, Block.SWITCHED_OFF -> Reason.WIRELESS_DEBUGGING_OFF
                    Block.OTHER_WIFI, Block.NOT_HERE -> Reason.OTHER_WIFI
                    null -> Reason.NOT_CONNECTED
                },
            )
            f.helper == Supervisor.State.BACKOFF -> problem(
                when {
                    f.developerOptions == false -> Reason.DEVELOPER_OPTIONS_OFF
                    f.wirelessDebugging == false -> Reason.WIRELESS_DEBUGGING_OFF
                    f.wifiConnected == false -> Reason.NO_WIFI
                    else -> Reason.NOT_CONNECTED
                },
            )
            else -> item(Check.HELPER, Severity.NOTE, Reason.STARTING)
        }
    }

    private fun key(f: CheckupFacts): CheckupItem {
        val days = f.keyDays ?: 0
        return when {
            f.forgotten -> item(Check.HELPER_KEY, Severity.PROBLEM, Reason.NOT_PAIRED, days)
            !f.helperWanted && f.keyDays == null -> item(Check.HELPER_KEY, Severity.NOTE, Reason.NOT_PAIRED)
            f.keyExpires == false -> item(Check.HELPER_KEY, value = days)
            f.keyDays == null -> item(Check.HELPER_KEY, Severity.NOTE, Reason.UNKNOWN)
            days >= KEY_DAYS -> item(Check.HELPER_KEY, Severity.WARNING, Reason.EXPIRES_SOON, days)
            else -> item(Check.HELPER_KEY, value = days)
        }
    }

    private fun wireless(f: CheckupFacts): CheckupItem {
        // The helper goes on without it, once it runs.
        val severity = if (!f.helperWanted || f.helper == Supervisor.State.CONNECTED) Severity.NOTE else Severity.PROBLEM
        return when {
            f.developerOptions == false -> item(Check.WIRELESS_DEBUGGING, severity, Reason.DEVELOPER_OPTIONS_OFF)
            f.wirelessDebugging == false -> item(Check.WIRELESS_DEBUGGING, severity, Reason.WIRELESS_DEBUGGING_OFF)
            f.wirelessDebugging == null -> item(Check.WIRELESS_DEBUGGING, Severity.NOTE, Reason.UNKNOWN)
            else -> item(Check.WIRELESS_DEBUGGING)
        }
    }

    private fun item(check: Check, severity: Severity = Severity.OK, reason: Reason = Reason.REASON_UNSPECIFIED, value: Int = 0): CheckupItem =
        CheckupItem.newBuilder().setCheck(check).setSeverity(severity).setReason(reason).setValue(value).build()
}

/** When this phone's Wireless debugging was paired, as far as we know, and what that means today. */
internal object KeyAge {
    /** Null: unknown, or the clock was set back. */
    fun days(pairedAtMs: Long, nowMs: Long): Int? = if (pairedAtMs <= 0 || nowMs < pairedAtMs) null else ((nowMs - pairedAtMs) / 86_400_000L).toInt()
}
