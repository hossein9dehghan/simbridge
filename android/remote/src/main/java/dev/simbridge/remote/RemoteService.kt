package dev.simbridge.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanResult
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import dev.simbridge.remote.ble.AndroidCentralPort

/**
 * Keeps the second phone's process alive while the connection is wanted. If Android ends the process, it starts this service again (sticky); where it may not
 * run in the foreground then, the SIM phone's advertisement, a restart or opening the app does it.
 */
class RemoteService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            dev.simbridge.link.OldAndroid.startForeground(this, NOTIFICATION_ID, notification(), type())
        } catch (_: RuntimeException) {
            // Not allowed to run in the foreground now (started by the system in the background).
            if (Remote.isOn(this)) Remote.get(this).start()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Remote.isOn(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        Remote.get(this).start()
        return START_STICKY
    }

    override fun onDestroy() {
        if (!Remote.isOn(this)) Remote.get(this).stop()
        super.onDestroy()
    }

    /** Android 10 and 11 find devices for an app in the background only if its service says that it uses the location. SimBridge asks for none. */
    private fun type(): Int {
        val device = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        return if (Build.VERSION.SDK_INT < 31 && AndroidCentralPort.hasPermissions(this)) device or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else device
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.simbridge_remote_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
            .setContentTitle(getString(R.string.simbridge_remote_notification_title))
            .setContentText(getString(R.string.simbridge_remote_notification_text))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val CHANNEL = "simbridge_remote"
        const val NOTIFICATION_ID = 0x5B21
    }
}

/** The SIM phone advertises, and this phone slept or had no process of ours. Not exported: only Android's Bluetooth has the PendingIntent. */
class RemoteScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Remote.isOn(context)) return
        @Suppress("DEPRECATION")
        val results = intent.getParcelableArrayListExtra<ScanResult>(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT).orEmpty()
        if (results.isEmpty()) return
        val remote = Remote.get(context)
        val hold = remote.link.awake.begin()
        val pending = goAsync()
        Remote.ensureRunning(context)
        remote.link.wokenByPhone()
        results.forEach(remote.port::found)
        // The handshake holds the CPU by itself; until it began this does.
        Thread({
            try {
                Thread.sleep(WAIT_MS)
            } catch (_: InterruptedException) {
            }
            hold.close()
            pending.finish()
        }, "simbridge-remote-wake").start()
    }

    private companion object {
        /** A broadcast may take 10 s. */
        const val WAIT_MS = 6_000L
    }
}

/** Not exported, and not aware of direct boot: nothing of ours can be read before the first unlock. */
class RemoteBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Remote.ensureRunning(context.applicationContext)
    }
}
