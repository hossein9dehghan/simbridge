package dev.simbridge.checkup

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import dev.simbridge.R
import dev.simbridge.server.ServerLink
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.Route

/** Looks twice a day, when Android is awake anyway, and says [KeyExpiry] in a notification with both ways out. Main thread. */
internal object KeyWatch {
    private const val CHANNEL = "helper_key"
    private const val ID = 14
    private const val TOLD = "key_told"

    fun start(context: Context) {
        val pending = PendingIntent.getBroadcast(context, 0, Intent(context, KeyWatchReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(AlarmManager::class.java).setInexactRepeating(AlarmManager.RTC, System.currentTimeMillis() + FIRST_MS, AlarmManager.INTERVAL_HALF_DAY, pending)
    }

    fun look(context: Context) {
        val server = ServerLink.get(context)
        server.lookAtKey()
        val pairedAt = server.pairedAtMs
        val stage = KeyExpiry.stage(server.wanted, AndroidCheckup.keyExpires(context), KeyAge.days(pairedAt, System.currentTimeMillis()))
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (stage == KeyExpiry.Stage.NONE) return notifications.cancel(ID)
        val prefs = context.getSharedPreferences("server", Context.MODE_PRIVATE)
        if (!KeyExpiry.tell(stage, pairedAt, prefs.getString(TOLD, null))) return
        prefs.edit().putString(TOLD, KeyExpiry.note(stage, pairedAt)).apply()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.key_channel), NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) },
        )
        notifications.notify(ID, notice(context, stage))
    }

    private fun notice(context: Context, stage: KeyExpiry.Stage): Notification {
        val text = context.getString(
            when (stage) {
                KeyExpiry.Stage.OVER -> R.string.key_over_text
                KeyExpiry.Stage.LAST_DAY -> R.string.key_last_text
                else -> R.string.key_soon_text
            },
        )
        fun open(request: Int, intent: Intent) =
            PendingIntent.getActivity(context, request, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val renew = open(21, Intent(context, LinkActivity::class.java).putExtra(LinkActivity.EXTRA_PAGE, Route.RENEW))
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(R.string.key_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setLocalOnly(true)
            .setContentIntent(renew)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.sound_pair_again), renew).build())
            .addAction(Notification.Action.Builder(null, context.getString(R.string.key_keep), open(22, Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))).build())
            .build()
    }

    /** After the start, when what runs at the start is done. */
    private const val FIRST_MS = 5 * 60_000L
}

/** Only our own PendingIntent reaches it. */
class KeyWatchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = KeyWatch.look(context.applicationContext)
}
