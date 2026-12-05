package dev.simbridge.link.scheduled

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import dev.simbridge.link.SimBridgeLink

/** AlarmManager. Exact if Android allows it (the "Alarms & reminders" access, or the battery exemption), otherwise when it suits Android. */
internal class AndroidSendAlarm(private val context: Context) : SendAlarm {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    override val exact: Boolean get() = mayBeExact(alarms)

    override fun set(atMs: Long?) {
        val pending = PendingIntent.getBroadcast(context, 0, Intent(context, SendAlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        if (atMs == null) return alarms.cancel(pending)
        try {
            if (exact) return alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
        } catch (_: SecurityException) {
            // Taken away just now.
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pending)
    }
}

/** Before Android 12 every app may. */
internal fun mayBeExact(alarms: AlarmManager) = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()

/** Only our own PendingIntent reaches it. */
class SendAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        SimBridgeLink.onSendAlarm(context.applicationContext) { pending.finish() }
    }
}
