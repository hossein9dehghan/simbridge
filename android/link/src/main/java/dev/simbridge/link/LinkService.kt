package dev.simbridge.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/**
 * Keeps the process alive while the link is enabled. If Android ends the process, it starts this service again (sticky);
 * where it may not run in the foreground then, the next SMS, call, restart of the phone (started by the app) or opening of the app does it.
 */
class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            OldAndroid.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: RuntimeException) {
            // Not allowed to run in the foreground now (started by the system in the background).
            if (SimBridgeLink.isEnabled(this)) SimBridgeLink.startTransports(applicationContext)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!SimBridgeLink.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        SimBridgeLink.startTransports(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        // Not when Android stopped us, or did not let us into the foreground: the link goes on as long as the process.
        if (!SimBridgeLink.isEnabled(this)) SimBridgeLink.stopTransports()
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.simbridge_link_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.simbridge_link_notification)
            .setContentTitle(getString(R.string.simbridge_link_notification_title))
            .setContentText(getString(R.string.simbridge_link_notification_text))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL = "simbridge_link"
        const val NOTIFICATION_ID = 0x5B11
    }
}
