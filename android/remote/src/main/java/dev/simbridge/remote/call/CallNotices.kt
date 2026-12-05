package dev.simbridge.remote.call

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.telephony.PhoneNumberUtils
import dev.simbridge.remote.R
import dev.simbridge.remote.Remote

/** The call screen of the app ([dev.simbridge.remote] has none), and what it is opened for. */
object CallScreens {
    const val ACTIVITY = "dev.simbridge.ui.remote.CallActivity"

    /** The id of the call. */
    const val CALL = "call"
    const val ANSWER = "dev.simbridge.call.ANSWER"

    /** Choose a text to reject the call with. */
    const val TEXT = "dev.simbridge.call.TEXT"
    const val SHOW = "dev.simbridge.call.SHOW"

    /** The channel whose sound is the ringtone. */
    const val RINGING = "simbridge_remote_ring"

    fun intent(context: Context, action: String, id: String?): Intent =
        Intent(action).setClassName(context, ACTIVITY).putExtra(CALL, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)

    internal fun pending(context: Context, action: String, id: String): PendingIntent =
        PendingIntent.getActivity(context, (action + id).hashCode(), intent(context, action, id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** A number for people: grouped, and from left to right in every language. */
    fun number(number: String): String =
        "\u2066" + (PhoneNumberUtils.formatNumber(number, java.util.Locale.getDefault().country.ifEmpty { "US" }) ?: number) + "\u2069" // isolated, whatever is around it
}

/**
 * The notifications of calls. A call that rings: Android plays the ringtone of its channel, so silence, vibration and Do Not Disturb are as the user set them on this
 * phone; a full-screen page on the lock screen, a banner otherwise. On the main thread.
 */
internal class CallNotices(private val context: Context, private val detail: (id: String) -> String?, private val isWaiting: () -> Boolean) : TelecomSystem.RingView {
    private class Ring(val number: String, val name: String?, var isQuiet: Boolean)

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val rings = HashMap<String, Ring>()

    override fun show(id: String, number: String, name: String?) {
        // Beside a call there is the knocking tone instead.
        rings[id] = Ring(number, name, rings[id]?.isQuiet ?: isWaiting())
        post(id)
    }

    override fun silence(id: String) {
        val ring = rings[id] ?: return
        ring.isQuiet = true
        post(id)
    }

    override fun hide(id: String) {
        if (rings.remove(id) != null) manager.cancel(id, RING)
    }

    private fun post(id: String) {
        val ring = rings.getValue(id)
        channels()
        // Another channel without a sound ends the ringing of the first one.
        val title = title(ring.number, ring.name)
        val open = CallScreens.pending(context, CallScreens.SHOW, id)
        val answer = CallScreens.pending(context, CallScreens.ANSWER, id)
        val decline = CallActionReceiver.end(context, id)
        val builder = builder(if (ring.isQuiet) QUIET else RINGING, title, context.getString(R.string.simbridge_remote_incoming), id)
            .setContentIntent(open).setFullScreenIntent(open, true)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setStyle(Notification.CallStyle.forIncomingCall(person(ring.number, title), decline, answer))
        } else {
            if (Build.VERSION.SDK_INT >= 28) {
                builder.addPerson(person(ring.number, title))
            } else if (ring.number.isNotEmpty()) {
                @Suppress("DEPRECATION")
                builder.addPerson(Uri.fromParts("tel", ring.number, null).toString()) // Android 8 has no Person yet
            }
            builder.addAction(action(R.string.simbridge_remote_decline, decline))
            builder.addAction(action(R.string.simbridge_remote_answer, answer))
        }
        if (RemoteCalls.canText(ring.number)) builder.addAction(action(R.string.simbridge_remote_text, CallScreens.pending(context, CallScreens.TEXT, id)))
        val notification = builder.build()
        // Until it is answered.
        if (!ring.isQuiet) notification.flags = notification.flags or Notification.FLAG_INSISTENT
        notify(id, RING, notification)
    }

    /** The call that is carried here, in the foreground service if Android allows it. Null: it ended a moment ago. */
    fun ongoing(line: CallLine?, inService: Boolean): Notification {
        channels()
        if (line == null) return Notification.Builder(context, ONGOING).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setContentTitle(context.getString(R.string.simbridge_remote_ongoing)).build()
        val call = line.call
        val title = title(call.number, line.name)
        val text = when {
            call.state == LiveCall.State.HOLDING || call.isHeldHere -> R.string.simbridge_remote_on_hold
            call.connectedAtMs == null -> R.string.simbridge_remote_calling
            else -> R.string.simbridge_remote_ongoing
        }
        val end = CallActionReceiver.end(context, call.id)
        val builder = builder(ONGOING, title, context.getString(text), call.id).setContentIntent(CallScreens.pending(context, CallScreens.SHOW, call.id))
        call.connectedAtMs?.let { builder.setUsesChronometer(true).setShowWhen(true).setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - it)) }
        if (Build.VERSION.SDK_INT >= 31 && inService) {
            builder.setStyle(Notification.CallStyle.forOngoingCall(person(call.number, title), end))
        } else {
            builder.addAction(action(R.string.simbridge_remote_hang_up, end))
        }
        return builder.build()
    }

    fun update(line: CallLine, inService: Boolean) = notify(null, CALL, ongoing(line, inService))

    fun over() = manager.cancel(CALL)

    private fun builder(channel: String, title: String, text: String, id: String) = Notification.Builder(context, channel)
        .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setContentTitle(title).setContentText(text).setSubText(detail(id))
        .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setVisibility(Notification.VISIBILITY_PUBLIC).setLocalOnly(false)

    private fun action(text: Int, intent: PendingIntent) =
        Notification.Action.Builder(Icon.createWithResource(context, dev.simbridge.link.R.drawable.simbridge_link_notification), context.getString(text), intent).build()

    /** With the number, so that "only from contacts" of Do Not Disturb works. */
    @android.annotation.TargetApi(28) // only called where Android is 9 or later
    private fun person(number: String, title: String): Person =
        Person.Builder().setName(title).setImportant(true).apply { if (number.isNotEmpty()) setUri(Uri.fromParts("tel", number, null).toString()) }.build()

    private fun title(number: String, name: String?): String = name ?: if (number.isEmpty()) context.getString(R.string.simbridge_remote_unknown) else CallScreens.number(number)

    @SuppressLint("MissingPermission", "NotificationPermission") // calls of an app that manages its own calls need none
    private fun notify(tag: String?, id: Int, notification: Notification) {
        try {
            manager.notify(tag, id, notification)
        } catch (_: RuntimeException) {
            // Android refuses it in this form; the call goes on.
        }
    }

    private fun channels() {
        val sound = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
        manager.createNotificationChannel(
            NotificationChannel(RINGING, context.getString(R.string.simbridge_remote_channel_ring), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(Settings.System.DEFAULT_RINGTONE_URI, sound)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 1000, 1000)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(QUIET, context.getString(R.string.simbridge_remote_channel_quiet), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(ONGOING, context.getString(R.string.simbridge_remote_channel_call), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
    }

    companion object {
        const val RINGING = CallScreens.RINGING
        private const val QUIET = "simbridge_remote_ring_quiet"
        private const val ONGOING = "simbridge_remote_call"
        private const val RING = 0x5B30
        const val CALL = 0x5B31
    }
}

/** Decline and hang up, from a notification. Not exported. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.schemeSpecificPart ?: return
        Remote.get(context).calls.end(id)
    }

    internal companion object {
        fun end(context: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
            context, 0, Intent(context, CallActionReceiver::class.java).setData(Uri.fromParts("call", id, null)), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

/**
 * Runs while a call is carried here, so that Android leaves the microphone to it with the screen off. Started when the user answers or dials; where Android allows no
 * new foreground service at that moment (answered with a headset, in the background), the connection's own service keeps the process, and the microphone comes with the
 * next look at the app ([AndroidCalls.visible]).
 */
class CallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        begun = true
        val calls = Remote.get(this).calls
        val line = calls.state.value.talking
        val types = listOf(
            if (Build.VERSION.SDK_INT >= 30 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL,
        ).distinct()
        val notification = calls.notice(line, inService = true)
        val inForeground = types.any { type ->
            try {
                dev.simbridge.link.OldAndroid.startForeground(this, CallNotices.CALL, notification, type)
                true
            } catch (_: RuntimeException) {
                false // not allowed now, or not with the microphone
            }
        }
        calls.inService(inForeground)
        if (line == null || !inForeground) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        begun = false
        Remote.get(this).calls.inService(false)
        super.onDestroy()
    }

    internal companion object {
        private var begun = false

        /** Also when it runs: with the microphone, if that was refused before. */
        fun start(context: Context) {
            val intent = Intent(context, CallService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (_: RuntimeException) {
                // Android 12 and later: not from the background.
            }
        }

        /** One that has not begun yet ends itself: Android wants to see it in the foreground first. */
        fun stop(context: Context) {
            if (begun) context.stopService(Intent(context, CallService::class.java))
        }
    }
}
