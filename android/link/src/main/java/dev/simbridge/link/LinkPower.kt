package dev.simbridge.link

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import dev.simbridge.link.history.ConnectionHistory
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.link.power.AndroidCpuLock
import dev.simbridge.link.power.AwakeExecutor
import dev.simbridge.link.power.WakeHolds
import java.io.File
import java.util.concurrent.Executors

/** What exists before the link does, from the first moment a broadcast started the process. One per process. */
internal class LinkPower(context: Context) {
    val awake: WakeHolds = WakeHolds(AndroidCpuLock(context), SystemClock::elapsedRealtime, onOverLimit = { history.add(LinkEvent.WAKE_LOCK_OVER_LIMIT) })

    val history: ConnectionHistory = ConnectionHistory(
        File(File(context.noBackupFilesDir, "simbridge_link"), "history"),
        AwakeExecutor(Executors.newSingleThreadScheduledExecutor { Thread(it, "simbridge-history").apply { isDaemon = true } }, awake, 0),
    ).apply { add(LinkEvent.PROCESS_START) }
}

/** Whether Android lets the link run while the phone sleeps. */
enum class BatteryState {
    /** Nothing to do. */
    EXEMPT,

    /** Say why, and then start [SimBridgeLink.askBatteryExemption]. Once. */
    NOT_ASKED,

    /** The user said no, or took it back: only the settings help, [SimBridgeLink.batterySettings]. */
    ASKED,
}

internal object BatteryExemption {
    private const val ASKED = "battery_asked"

    fun state(context: Context): BatteryState = when {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) -> BatteryState.EXEMPT
        SimBridgeLink.prefs(context).getBoolean(ASKED, false) -> BatteryState.ASKED
        else -> BatteryState.NOT_ASKED
    }

    /** Store rules allow it for apps that keep another device connected; a push service cannot replace a Bluetooth link. */
    @SuppressLint("BatteryLife")
    fun ask(context: Context): Intent {
        SimBridgeLink.prefs(context).edit().putBoolean(ASKED, true).apply()
        return Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))
    }

    fun settings(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}
