package dev.simbridge.boot

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import dev.simbridge.adb.AdbLog
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.server.PhoneWorld
import dev.simbridge.server.ServerLink
import dev.simbridge.server.ServerLinkService

/**
 * Not exported, so only Android itself reaches it, and not aware of direct boot: BOOT_COMPLETED comes after the first unlock.
 * Both broadcasts allow starting foreground services of the type connectedDevice from the background, also on Android 15
 * and later.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = BootStart.eventOf(intent.action) ?: return
        BootStart(AndroidPhone(context.applicationContext)).run(event)
    }

    companion object {
        /** As if Android had told us of the update. Any thread. */
        fun updated(context: Context) {
            Handler(Looper.getMainLooper()).post { BootStart(AndroidPhone(context)).run(BootStart.Event.UPDATE) }
        }
    }
}

private class AndroidPhone(private val context: Context) : BootStart.Phone {
    override val unlocked get() = context.getSystemService(UserManager::class.java).isUserUnlocked
    override val linkOn get() = SimBridgeLink.isEnabled(context)
    override val helperOn get() = ServerLink.get(context).wanted
    override fun heard() = RestartNotes.heard(context)
    override fun startLink() = SimBridgeLink.enable(context)
    override fun recoverHelper() = ServerLink.get(context).recover()
    override fun startHelper() = ServerLinkService.resume(context)
    override fun refused(what: String, e: RuntimeException) = AdbLog.e("start after a restart: $what: ${e.javaClass.simpleName}")
}

/** [BootNotes] of this phone. */
internal object RestartNotes {
    /** Android may be late with its broadcast, Samsung by minutes. */
    private const val PATIENCE_MS = 3 * 60_000L
    private var openedAt = 0L

    fun heard(context: Context) = change(context) { it.heard(PhoneWorld.bootCount(context)) }

    fun opened(context: Context) {
        if (openedAt == 0L) openedAt = SystemClock.elapsedRealtime()
        change(context) { it.opened(PhoneWorld.bootCount(context)) }
    }

    /** Android has not told us of this start of the phone. */
    fun missed(context: Context): Boolean {
        val notes = read(context)
        return notes.missed != 0 && notes.missed == PhoneWorld.bootCount(context) && SystemClock.elapsedRealtime() - openedAt > PATIENCE_MS
    }

    private fun prefs(context: Context) = context.getSharedPreferences("boot", Context.MODE_PRIVATE)

    private fun read(context: Context) = prefs(context).let { BootNotes(it.getInt("known", 0), it.getInt("missed", 0)) }

    @SuppressLint("ApplySharedPref")
    private fun change(context: Context, change: (BootNotes) -> BootNotes) {
        val was = read(context)
        val now = change(was)
        if (now != was) prefs(context).edit().putInt("known", now.known).putInt("missed", now.missed).commit()
    }
}
