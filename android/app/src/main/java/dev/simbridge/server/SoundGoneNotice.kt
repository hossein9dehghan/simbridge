package dev.simbridge.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.provider.Settings
import dev.simbridge.MainActivity
import dev.simbridge.R

/** [SoundGone] as a notification of fixed words, with the one button that helps. */
internal class SoundGoneNotice(private val context: Context) {
    private val notifications = context.getSystemService(NotificationManager::class.java)

    fun show(why: SoundGone.Why) {
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.sound_gone_channel), NotificationManager.IMPORTANCE_DEFAULT).apply { setSound(null, null) },
        )
        val text = context.getString(text(why))
        val (word, page) = when (why) {
            SoundGone.Why.NO_WIFI -> R.string.sound_gone_wifi_button to Intent(if (android.os.Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS)
            SoundGone.Why.WIRELESS_OFF, SoundGone.Why.OTHER_WIFI -> R.string.open_developer_options to Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            SoundGone.Why.DEVELOPER_OFF, SoundGone.Why.NOT_PAIRED -> R.string.see_how to Intent(context, MainActivity::class.java)
        }
        fun open(request: Int, intent: Intent) = PendingIntent.getActivity(context, request, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notifications.notify(
            ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle(context.getString(R.string.sound_gone_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_ERROR)
                .setLocalOnly(true)
                .setContentIntent(open(1, Intent(context, MainActivity::class.java)))
                .addAction(Notification.Action.Builder(null, context.getString(word), open(2 + why.ordinal, page)).build())
                .build(),
        )
    }

    fun hide() = notifications.cancel(ID)

    private fun text(why: SoundGone.Why): Int = when (why) {
        SoundGone.Why.NO_WIFI -> R.string.sound_gone_wifi
        SoundGone.Why.DEVELOPER_OFF -> R.string.sound_developer_off
        SoundGone.Why.WIRELESS_OFF -> R.string.sound_wireless_off
        SoundGone.Why.OTHER_WIFI -> R.string.sound_not_here
        SoundGone.Why.NOT_PAIRED -> R.string.sound_not_paired
    }

    private companion object {
        const val CHANNEL = "sound_gone"
        const val ID = 13
    }
}
