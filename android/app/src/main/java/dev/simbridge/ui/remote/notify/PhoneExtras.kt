package dev.simbridge.ui.remote.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.simbridge.R
import dev.simbridge.remote.Remote
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.ui.remote.RemoteActivity
import dev.simbridge.ui.remote.RemoteFiles
import dev.simbridge.ui.remote.RemoteSettings
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * What the later parts add to every SIM phone (N-53.9): where files go, whether a call lives, and the notifications of files and of the SIM phone's own apps.
 * Started in SimBridgeApp.begin(SECOND). Nothing here logs a name, a text or a size.
 */
internal object PhoneExtras {
    const val FILES = "simbridge_remote_files"
    const val MIRROR = "simbridge_remote_mirror"
    private const val FILE_ID = 0x5B41
    private const val MIRROR_ID = 0x5B42
    private const val MIRROR_GROUP = "mirror"
    private val problems = CoroutineExceptionHandler { _, _ -> } // may quote user data: not logged
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + problems)

    fun begin(context: Context) {
        val app = context.applicationContext
        app.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(FILES, app.getString(R.string.r_channel_files), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(MIRROR, app.getString(R.string.r_channel_mirror), NotificationManager.IMPORTANCE_LOW),
            ),
        )
        val remote = Remote.get(app)
        val before = remote.onPhone
        val shelf = RemoteFiles.Shelf(app)
        remote.onPhone = { phone ->
            before(phone)
            attach(app, remote, phone, shelf)
        }
        scope.launch {
            remote.calls.state.collectLatest { remote.phone.value?.files?.callsChanged() }
        }
        scope.launch {
            remote.phone.collectLatest { if (it == null && remote.link.phones.value.isEmpty()) forget(app) }
        }
    }

    private fun attach(context: Context, remote: Remote, phone: RemotePhone, shelf: RemoteFiles.Shelf) {
        phone.files.shelf = shelf
        phone.files.inCall = { remote.calls.state.value.lines.isNotEmpty() }
        phone.files.onOffered = { quietly { offered(context, it) } }
        phone.files.onArrived = { quietly { arrived(context, it) } }
        phone.files.onSettled = { id -> quietly { if (phone.files.state.value.transfers.none { it.id == id && it.state == FileTransfer.State.DONE }) cancel(context, id) } }
        phone.mirror.onPosted = { item -> if (!remote.isLooked) quietly { mirrored(context, item) } }
        phone.mirror.onRemoved = { key -> quietly { context.getSystemService(NotificationManager::class.java).cancel(key.hashCode().toString(), MIRROR_ID) } }
    }

    private fun quietly(body: () -> Unit) = try {
        body()
    } catch (_: RuntimeException) {
        // Too many, or no permission: what came is kept all the same.
    }

    private fun content(context: Context) = RemoteNotifications.get(context).settings.content

    /** Nothing about the file on the lock screen. */
    private fun offered(context: Context, t: FileTransfer) {
        val content = content(context)
        val builder = Notification.Builder(context, FILES).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setCategory(Notification.CATEGORY_MESSAGE)
            .setContentTitle(context.getString(R.string.r_files_offered)).setAutoCancel(true).setContentIntent(open(context))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(context, FILES).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setContentTitle(context.getString(R.string.r_files_offered)).build())
        if (content != NoticeSettings.Content.NEVER) builder.setContentText(t.name)
        context.getSystemService(NotificationManager::class.java).notify(t.id, FILE_ID, builder.build())
    }

    private fun arrived(context: Context, t: FileTransfer) {
        val content = content(context)
        val builder = Notification.Builder(context, FILES).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setCategory(Notification.CATEGORY_STATUS)
            .setContentTitle(context.getString(R.string.r_files_arrived)).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE)
        if (content != NoticeSettings.Content.NEVER) builder.setContentText(t.name)
        val file = t.savedName?.let(Uri::parse)
        builder.setContentIntent(
            if (file == null) open(context) else PendingIntent.getActivity(
                context, t.id.hashCode(), Intent(Intent.ACTION_VIEW).setDataAndType(file, t.type.ifEmpty { "*/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        context.getSystemService(NotificationManager::class.java).notify(t.id, FILE_ID, builder.build())
    }

    private fun cancel(context: Context, id: String) = context.getSystemService(NotificationManager::class.java).cancel(id, FILE_ID)

    /** With the app's name, never as if it were this phone's own app; quiet, and only the app's name on the lock screen. */
    private fun mirrored(context: Context, item: MirroredNotifications.Item) {
        val content = content(context)
        val title = if (item.hidden || item.title.isEmpty() || content == NoticeSettings.Content.NEVER) item.appName else context.getString(R.string.r_mirror_line, item.appName, item.title)
        val builder = Notification.Builder(context, MIRROR).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setCategory(Notification.CATEGORY_STATUS)
            .setContentTitle(title).setSubText(context.getString(R.string.remote_sim_phone)).setGroup(MIRROR_GROUP).setAutoCancel(true).setOnlyAlertOnce(true)
            .setWhen(item.postedMs).setShowWhen(item.postedMs > 0).setContentIntent(open(context, RemoteSettings.MIRROR))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(Notification.Builder(context, MIRROR).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setContentTitle(item.appName).build())
        if (!item.hidden && content != NoticeSettings.Content.NEVER && item.text.isNotEmpty()) builder.setContentText(item.text).setStyle(Notification.BigTextStyle().bigText(item.text))
        if (item.hidden) builder.setContentText(context.getString(R.string.r_mirror_hidden))
        context.getSystemService(NotificationManager::class.java).notify(item.key.hashCode().toString(), MIRROR_ID, builder.build())
    }

    private fun open(context: Context, route: String = RemoteSettings.FILES): PendingIntent {
        val intent = Intent(context, RemoteActivity::class.java).setAction(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(RemoteActivity.SETTING, route).setData(Uri.fromParts("simbridge", "setting-$route", null))
        return PendingIntent.getActivity(context, route.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Nothing of a phone that is gone stays. */
    fun forget(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.id == FILE_ID || it.id == MIRROR_ID }.forEach { manager.cancel(it.tag, it.id) }
    }
}
