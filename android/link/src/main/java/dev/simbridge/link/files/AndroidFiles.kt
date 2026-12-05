package dev.simbridge.link.files

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.text.format.Formatter
import dev.simbridge.link.R
import dev.simbridge.link.SimBridgeLink
import java.io.File
import java.io.IOException

/** Downloads/SimBridge, through MediaStore: no storage permission, and what is there belongs to the user. Android 8 and 9: [OldDownloads]. */
internal class AndroidFileSink(private val context: Context) : FileSink {
    override fun freeBytes(): Long = try {
        StatFs(context.noBackupFilesDir.path).availableBytes
    } catch (_: IllegalArgumentException) {
        0
    }

    override fun publish(file: File, name: String, contentType: String) {
        if (Build.VERSION.SDK_INT < 29) { // OldDownloads.used
            OldDownloads.save(context, file, name)
            return
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, contentType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SimBridge")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (e: RuntimeException) {
            throw IOException(e)
        } ?: throw IOException("no MediaStore")
        try {
            (resolver.openOutputStream(uri, "w") ?: throw IOException("no stream")).use { out -> file.inputStream().use { it.copyTo(out, 256 * 1024) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e as? IOException ?: IOException(e)
        }
    }
}

/** What the notification says about all transfers together. No Android types. */
internal data class FilesSummary(
    val asking: List<FileTransfer> = emptyList(),
    val running: List<FileTransfer> = emptyList(),
    /** Came whole since the user last looked. */
    val done: Int = 0,
) {
    val percent: Int get() = running.sumOf { it.size }.let { total -> if (total <= 0) 0 else (running.sumOf { it.moved } * 100 / total).toInt().coerceIn(0, 100) }

    companion object {
        fun of(all: List<FileTransfer>): FilesSummary = FilesSummary(
            asking = all.filter { it.incoming && it.state == dev.simbridge.protocol.v1.FileState.State.ASKING },
            running = all.filter { it.state == dev.simbridge.protocol.v1.FileState.State.RUNNING },
            done = all.count { it.incoming && it.state == dev.simbridge.protocol.v1.FileState.State.DONE },
        )
    }
}

/**
 * Asks before anything of a file is fetched, shows how far it is, and says where it is. On the lock screen without names. Use from one
 * thread.
 */
internal class FilesNotice(private val context: Context) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private var asked = emptySet<String>()
    private var shownPercent = -1
    private var done = 0

    init {
        // Of a process before this one; what is still so is shown again.
        notifications.cancel(ID_ASK)
        notifications.cancel(ID_RUNNING)
    }

    fun show(all: List<FileTransfer>) {
        val now = FilesSummary.of(all)
        asking(now.asking)
        running(now)
        if (now.done > done) finished(now.done - done)
        done = now.done
    }

    private fun channel(id: String, name: Int, importance: Int) =
        notifications.createNotificationChannel(NotificationChannel(id, context.getString(name), importance).apply { if (importance < NotificationManager.IMPORTANCE_DEFAULT) setShowBadge(false) })

    private fun asking(files: List<FileTransfer>) {
        val ids = files.mapTo(HashSet()) { "${it.phone}/${it.id}" }
        if (ids == asked) return
        val more = (ids - asked).isNotEmpty()
        asked = ids
        if (files.isEmpty()) return notifications.cancel(ID_ASK)
        channel(CHANNEL_ASK, R.string.simbridge_files_channel, NotificationManager.IMPORTANCE_HIGH)
        val size = Formatter.formatShortFileSize(context, files.sumOf { it.size })
        val line = if (files.size == 1) "${files[0].name}, $size" else context.resources.getQuantityString(R.plurals.simbridge_files_several, files.size, files.size, size)
        val b = builder(CHANNEL_ASK, context.getString(R.string.simbridge_files_ask_title), line)
            .setStyle(Notification.BigTextStyle().bigText(files.take(5).joinToString("\n") { it.name } + "\n" + size))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(builder(CHANNEL_ASK, context.getString(R.string.simbridge_files_ask_title), context.getString(R.string.simbridge_files_ask_public)).build())
            .setOnlyAlertOnce(!more)
            .setTimeoutAfter(FileRules.ANSWER_MS)
            .addAction(action(R.string.simbridge_files_accept, FilesReceiver.ACCEPT))
            .addAction(action(R.string.simbridge_files_refuse, FilesReceiver.REFUSE))
        notifications.notify(ID_ASK, b.build())
    }

    private fun running(now: FilesSummary) {
        val percent = if (now.running.isEmpty()) -1 else now.percent
        if (percent == shownPercent) return
        shownPercent = percent
        if (percent < 0) return notifications.cancel(ID_RUNNING)
        channel(CHANNEL, R.string.simbridge_files_progress_channel, NotificationManager.IMPORTANCE_LOW)
        val title = context.getString(if (now.running.all { it.incoming }) R.string.simbridge_files_receiving else if (now.running.none { it.incoming }) R.string.simbridge_files_sending else R.string.simbridge_files_both)
        notifications.notify(
            ID_RUNNING,
            builder(CHANNEL, title, Formatter.formatShortFileSize(context, now.running.sumOf { it.size }))
                .setProgress(100, percent, false).setOngoing(true).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(action(R.string.simbridge_files_cancel, FilesReceiver.CANCEL)).build(),
        )
    }

    private fun finished(count: Int) {
        channel(CHANNEL, R.string.simbridge_files_progress_channel, NotificationManager.IMPORTANCE_LOW)
        val old = OldDownloads.used
        val done = builder(CHANNEL, context.resources.getQuantityString(R.plurals.simbridge_files_done, count, count), context.getString(if (old) R.string.simbridge_files_done_text_old else R.string.simbridge_files_done_text))
        // Android 8 and 9: Downloads does not show SimBridge's own folder, so the app's page of files is opened (the builder's own).
        if (!old) done.setContentIntent(PendingIntent.getActivity(context, 7, Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE))
        notifications.notify(ID_DONE, done.setAutoCancel(true).build())
    }

    private fun builder(channel: String, title: String, text: String): Notification.Builder {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.let { PendingIntent.getActivity(context, 6, it.putExtra(EXTRA_PAGE, PAGE_FILES), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        return Notification.Builder(context, channel).setSmallIcon(R.drawable.simbridge_link_notification).setContentTitle(title).setContentText(text).setContentIntent(open).setLocalOnly(true)
    }

    private fun action(word: Int, what: String): Notification.Action {
        val intent = Intent(context, FilesReceiver::class.java).setAction(what)
        return Notification.Action.Builder(null, context.getString(word), PendingIntent.getBroadcast(context, what.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
    }

    companion object {
        const val EXTRA_PAGE = "dev.simbridge.page"
        const val PAGE_FILES = "files"
        private const val CHANNEL_ASK = "simbridge_files_ask"
        private const val CHANNEL = "simbridge_files"
        private const val ID_ASK = 0x5B14
        private const val ID_RUNNING = 0x5B15
        private const val ID_DONE = 0x5B16
    }
}

/** The notifications' buttons; only our own PendingIntents reach it. They are about everything that the notification was about. */
class FilesReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACCEPT -> SimBridgeLink.files { it.answerAll(true) }
            REFUSE -> SimBridgeLink.files { it.answerAll(false) }
            CANCEL -> SimBridgeLink.files { it.cancelRunning() }
        }
    }

    internal companion object {
        const val ACCEPT = "dev.simbridge.files.ACCEPT"
        const val REFUSE = "dev.simbridge.files.REFUSE"
        const val CANCEL = "dev.simbridge.files.CANCEL"
    }
}
