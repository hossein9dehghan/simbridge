package dev.simbridge.checkup

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import dev.simbridge.BuildConfig
import dev.simbridge.link.BatteryState
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupReport
import dev.simbridge.server.PhoneWorld
import dev.simbridge.server.ServerLink
import dev.simbridge.shell.SilenceMethods
import dev.simbridge.ui.PermissionStep

/** Reads [CheckupFacts] from Android. Starts nothing, writes nothing. Any thread. */
internal object AndroidCheckup {
    fun report(context: Context): CheckupReport =
        Checkup.report(facts(context), Build.MANUFACTURER, Build.MODEL, Build.VERSION.RELEASE, Build.VERSION.SDK_INT, BuildConfig.VERSION_NAME)

    private fun facts(context: Context): CheckupFacts {
        val server = ServerLink.get(context)
        val helper = server.current
        val link = SimBridgeLink.state
        return CheckupFacts(
            linkEnabled = SimBridgeLink.isEnabled(context),
            phase = link.phase,
            bluetooth = link.bluetooth,
            wifiOn = context.getSystemService(WifiManager::class.java)?.let { wifi -> runCatching { wifi.isWifiEnabled }.getOrNull() },
            wifiConnected = wifi(context),
            exempt = SimBridgeLink.batteryState(context) == BatteryState.EXEMPT,
            restricted = SimBridgeLink.isBackgroundRestricted(context),
            sims = sims(context),
            permissions = permissions(context),
            callControl = callControl(context),
            helperWanted = server.wanted,
            helper = helper.state,
            block = helper.block,
            forgotten = helper.forgotten,
            oldHelper = helper.oldCode,
            developerOptions = setting(context, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            wirelessDebugging = setting(context, PhoneWorld.WIRELESS),
            returns = helper.recovery.allowed && allowed(context, Manifest.permission.WRITE_SECURE_SETTINGS),
            keyDays = KeyAge.days(server.pairedAtMs, System.currentTimeMillis()),
            keyExpires = keyExpires(context),
            sound = server.soundSeen,
            silenceKnown = SilenceMethods.of(Build.MODEL).known || server.silence.report?.isKnown == true,
            silenceHopeless = !SilenceMethods.of(Build.MODEL).known && server.silence.report?.isHopeless == true,
            silenceWanted = server.silencePhone,
            versions = versions,
        )
    }

    val versions = Versions(Build.VERSION.SDK_INT)

    fun callControl(context: Context): Boolean = Build.VERSION.SDK_INT >= 31 && context.getSystemService(TelecomManager::class.java)?.hasManageOngoingCallsPermission() == true

    private fun allowed(context: Context, permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun permissions(context: Context): Map<Check, CheckupFacts.Allowed> = STEPS.mapValues { (check, steps) ->
        val all = steps.flatMap { it.permissions(versions) }
        val some = all.count { allowed(context, it) }
        when {
            // Also false when the user switched the notifications off.
            check == Check.PERMISSION_NOTIFICATIONS ->
                if (context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) CheckupFacts.Allowed.ALL else CheckupFacts.Allowed.NONE
            some == all.size -> CheckupFacts.Allowed.ALL
            some == 0 -> CheckupFacts.Allowed.NONE
            else -> CheckupFacts.Allowed.SOME
        }
    }

    @Suppress("DEPRECATION") // its replacement is a callback
    private fun wifi(context: Context): Boolean? {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching {
            manager.allNetworks.any { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        }.getOrNull()
    }

    private fun sims(context: Context): Int? = try {
        if (!allowed(context, Manifest.permission.READ_PHONE_STATE)) null
        else context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty().size
    } catch (_: RuntimeException) {
        null
    }

    private fun setting(context: Context, name: String): Boolean? = try {
        Settings.Global.getInt(context.contentResolver, name, 0) != 0
    } catch (_: RuntimeException) {
        null
    }

    /** "Disable adb authorization timeout"; on the phone it is a time, 0 for never, and unset for Android's own 7 days. */
    fun keyExpires(context: Context): Boolean? = try {
        Settings.Global.getLong(context.contentResolver, "adb_allowed_connection_time", 1) != 0L
    } catch (_: RuntimeException) {
        null
    }

    /** The questions behind each check. */
    val STEPS: Map<Check, List<PermissionStep>> = mapOf(
        Check.PERMISSION_BLUETOOTH to listOf(PermissionStep.BLUETOOTH),
        Check.PERMISSION_SMS to listOf(PermissionStep.SMS),
        Check.PERMISSION_PHONE to listOf(PermissionStep.PHONE),
        Check.PERMISSION_CALLS to listOf(PermissionStep.ANSWER_CALLS, PermissionStep.PLACE_CALLS),
        Check.PERMISSION_CALL_LOG to listOf(PermissionStep.CALL_LOG),
        Check.PERMISSION_CONTACTS to listOf(PermissionStep.CONTACTS),
        Check.PERMISSION_SAVE_CONTACTS to listOf(PermissionStep.SAVE_CONTACTS),
        Check.PERMISSION_NOTIFICATIONS to listOf(PermissionStep.NOTIFICATIONS),
    )
}
