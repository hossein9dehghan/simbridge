package dev.simbridge.link.ring

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import dev.simbridge.link.R
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.store.AtomicTextFile
import java.io.File

/** Alarm stream, torch and notification. Needs no permission; from Android 17 on sound and volume need the link's foreground service. */
internal class AndroidRinger(private val context: Context, directory: File) : Ringer {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val cameras = context.getSystemService(CameraManager::class.java)
    private val volume = AlarmVolume(
        object : AlarmStream {
            override val max get() = audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            override var volume: Int
                get() = audio.getStreamVolume(AudioManager.STREAM_ALARM)
                set(value) = try {
                    audio.setStreamVolume(AudioManager.STREAM_ALARM, value, 0)
                } catch (_: SecurityException) {
                    // "Do not disturb" does not let us; told by maybeSilent.
                }
        },
        AtomicTextFile(File(directory, "ring_volume")),
    )
    private var track: AudioTrack? = null
    private var torch: String? = null
    private var raised = true

    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = SimBridgeLink.phoneInHand()
    }

    /** At the start of the process. */
    fun recover() {
        runCatching { volume.recover() }
    }

    override fun start(): Boolean {
        raised = runCatching { volume.raise() }.getOrDefault(false)
        val started = runCatching { siren().also { track = it } }.isSuccess
        if (!started) {
            runCatching { volume.restore() }
            return false
        }
        context.registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT)) // the system only
        runCatching { notifications.notify(ID, notification()) }
        torch = runCatching { light() }.getOrNull()
        return true
    }

    private fun siren(): AudioTrack {
        val sound = Siren.round()
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(Siren.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(sound.size * 2).build()
        try {
            check(track.write(sound, 0, sound.size) == sound.size)
            check(track.setLoopPoints(0, sound.size, -1) == AudioTrack.SUCCESS)
            track.play()
            check(track.playState == AudioTrack.PLAYSTATE_PLAYING)
        } catch (e: RuntimeException) {
            track.release()
            throw e
        }
        return track
    }

    private fun light(): String? {
        val id = cameras.cameraIdList.firstOrNull { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return null
        cameras.setTorchMode(id, true)
        return id
    }

    private fun notification(): Notification {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.simbridge_ring_channel), NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null) // the sound is ours
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notifications.createNotificationChannel(channel)
        val stop = PendingIntent.getBroadcast(context, 0, Intent(context, RingStopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { PendingIntent.getActivity(context, 1, it, PendingIntent.FLAG_IMMUTABLE) }
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.simbridge_link_notification)
            .setContentTitle(context.getString(R.string.simbridge_ring_title))
            .setContentText(context.getString(R.string.simbridge_ring_text))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(open) // which stops it, see LinkActivity
            .setDeleteIntent(stop)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.simbridge_ring_stop), stop).build())
            .setOngoing(false)
            .setTimeoutAfter(RingDesk.LONGEST_MS + 5_000)
            .build()
    }

    override fun works(): Boolean = track?.playState == AudioTrack.PLAYSTATE_PLAYING

    override fun touched(): Boolean = raised && volume.lowered()

    override fun stop() {
        track?.run {
            runCatching { stop() }
            release()
        }
        track = null
        runCatching { volume.restore() }
        runCatching { context.unregisterReceiver(unlocked) }
        notifications.cancel(ID)
        try {
            torch?.let { cameras.setTorchMode(it, false) }
        } catch (_: CameraAccessException) {
        } catch (_: RuntimeException) {
        }
        torch = null
    }

    override fun maybeSilent(): Boolean = (track != null && !raised) || runCatching { disturbed() || !foreground() }.getOrDefault(false)

    private fun disturbed(): Boolean = when (notifications.currentInterruptionFilter) {
        NotificationManager.INTERRUPTION_FILTER_NONE -> true
        NotificationManager.INTERRUPTION_FILTER_PRIORITY ->
            // Before Android 11 only apps that may change it may read it.
            Build.VERSION.SDK_INT >= 30 && notifications.consolidatedNotificationPolicy.priorityCategories and NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS == 0
        else -> false
    }

    /** Android 17 makes the sound of a background app silent, without telling it. */
    private fun foreground(): Boolean {
        val mine = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
        return mine.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE
    }

    private companion object {
        const val CHANNEL = "simbridge_ring"
        const val ID = 0x5B12
    }
}

/** The notification's button, or its being swiped away. Reached only through our own PendingIntents. */
class RingStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = SimBridgeLink.phoneInHand()
}
