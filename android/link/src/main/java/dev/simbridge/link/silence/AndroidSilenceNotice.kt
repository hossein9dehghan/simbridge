package dev.simbridge.link.silence

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.simbridge.link.R
import dev.simbridge.link.SimBridgeLink

/** A notification of fixed words: nobody's name or number. */
internal class AndroidSilenceNotice(private val context: Context) : SilenceNotice.View {
    private val notifications = context.getSystemService(NotificationManager::class.java)

    override fun show() {
        notifications.createNotificationChannel(
            // Also on lock screens that leave out silent notifications; but the phone makes no sound for it.
            NotificationChannel(CHANNEL, context.getString(R.string.simbridge_silence_channel), NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        val here = PendingIntent.getBroadcast(context, 0, Intent(context, ContinueHereReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(
            ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.simbridge_link_notification)
                .setContentTitle(context.getString(R.string.simbridge_silence_title))
                .setContentText(context.getString(R.string.simbridge_silence_text))
                .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.simbridge_silence_text)))
                .setCategory(Notification.CATEGORY_CALL)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setTimeoutAfter(SilenceNotice.LIFE_MS)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.simbridge_silence_here), here).build())
                .build(),
        )
    }

    override fun hide() = notifications.cancel(ID)

    private companion object {
        const val CHANNEL = "simbridge_silence"
        const val ID = 0x5B13
    }
}

/** "Continue on this phone". Reached only through our own PendingIntent. */
class ContinueHereReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = SimBridgeLink.continueHere()
}
