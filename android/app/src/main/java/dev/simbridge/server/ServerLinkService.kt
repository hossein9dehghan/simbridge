package dev.simbridge.server

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.simbridge.MainActivity
import dev.simbridge.R
import dev.simbridge.adb.AdbLog
import dev.simbridge.ui.soundNotice

/** Keeps the app running while the user wants the shell server. Not exported. */
class ServerLinkService : Service() {
    private val link by lazy { ServerLink.get(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val listener: (ServerLink.Snapshot) -> Unit = { s ->
        if (s.state == Supervisor.State.OFF && !link.wanted) end() else notifications.notify(ID, notification(s))
    }
    private var listening = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.link_call_audio), NotificationManager.IMPORTANCE_LOW),
        )
    }

    @SuppressLint("ForegroundServiceType") // a false alarm: the manifest has the type (LinkUiTest)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            dev.simbridge.link.OldAndroid.startForeground(this, ID, notification(link.current), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: RuntimeException) { // not allowed from the background
            AdbLog.e("the server link cannot become a foreground service", e)
            stopSelf()
            return START_NOT_STICKY
        }
        when {
            intent?.action == ACTION_STOP -> link.disable()
            intent?.action == ACTION_START -> link.enable(tap = true)
            link.wanted -> link.enable() // resumed, also by the system after the process ended (null intent)
        }
        if (!listening) {
            listening = true
            link.listen(listener)
        }
        return if (link.wanted) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        link.unlisten(listener)
        super.onDestroy()
    }

    private fun end() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** The same sentences as in the app: after a restart this may be the only place where they are seen. */
    private fun notification(s: ServerLink.Snapshot): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.stat_notify_sync)
        .setContentTitle(getString(R.string.link_call_audio))
        .setContentText(getString(soundNotice(s)))
        .setStyle(Notification.BigTextStyle().bigText(getString(soundNotice(s))))
        .setOngoing(true)
        .setLocalOnly(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    companion object {
        private const val ACTION_START = "dev.simbridge.server.START"
        private const val ACTION_STOP = "dev.simbridge.server.STOP"
        private const val ACTION_RESUME = "dev.simbridge.server.RESUME"
        private const val CHANNEL = "server_link"
        private const val ID = 10

        /** A tap of the user, while the app is visible. */
        fun start(context: Context) = send(context, ACTION_START)

        /** What should run anyway, if it is wanted: while the app is visible, or after the phone restarted. */
        fun resume(context: Context) = send(context, ACTION_RESUME)

        fun stop(context: Context) = send(context, ACTION_STOP)

        private fun send(context: Context, action: String) {
            context.startForegroundService(Intent(context, ServerLinkService::class.java).setAction(action))
        }
    }
}
