package dev.simbridge.link.mirror

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Process
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import dev.simbridge.link.SimBridgeLink
import java.io.ByteArrayOutputStream

/**
 * Android's notifications, if the user gave SimBridge "notification access" and switched the mirror on. Only notifications of chosen
 * apps are looked into; nothing is stored, logged, changed or dismissed.
 */
class MirrorService : NotificationListenerService() {
    override fun onListenerConnected() {
        running = this
        if (MirrorSettings(this).on) report()
        else runCatching { requestUnbind() } // switched off meanwhile
    }

    override fun onListenerDisconnected() {
        if (running === this) running = null
        SimBridgeLink.mirror(this) { it.onAll(null) }
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankings: RankingMap) {
        val seen = seen(sbn, rankings) ?: return
        SimBridgeLink.mirror(this) { it.onPosted(seen) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        val key = sbn.key
        if (sbn.packageName in MirrorSettings(this).apps) SimBridgeLink.mirror(this) { it.onRemoved(key) }
    }

    private fun report() {
        if (!MirrorSettings(this).on) return
        val all = try {
            activeNotifications.orEmpty().mapNotNull { seen(it, currentRanking) }
        } catch (_: RuntimeException) {
            return // not bound any more
        }
        SimBridgeLink.mirror(this) { it.onAll(all) }
    }

    /** Null: of an app that was not chosen; nothing of it is read. */
    private fun seen(sbn: StatusBarNotification, rankings: RankingMap?): Seen? {
        val settings = MirrorSettings(this)
        if (!settings.on || sbn.packageName !in settings.apps) return null
        val n = sbn.notification ?: return null
        val extras = n.extras
        fun text(name: String) = try {
            extras.getCharSequence(name)?.toString().orEmpty()
        } catch (_: RuntimeException) {
            ""
        }
        return Seen(
            key = sbn.key,
            app = sbn.packageName,
            appName = appName(this, sbn.packageName),
            title = text(Notification.EXTRA_TITLE_BIG).ifEmpty { text(Notification.EXTRA_TITLE) },
            text = text(Notification.EXTRA_BIG_TEXT).ifEmpty { text(Notification.EXTRA_TEXT) },
            postedMs = sbn.postTime,
            category = n.category.orEmpty(),
            secret = n.visibility == Notification.VISIBILITY_SECRET,
            ongoing = sbn.isOngoing,
            foregroundService = n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0,
            groupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            mine = sbn.user == Process.myUserHandle(),
            sensitive = sensitive(sbn, rankings),
        )
    }

    /** Android 15 marks what it hides from listeners like this one; the mark itself is not public everywhere. */
    private fun sensitive(sbn: StatusBarNotification, rankings: RankingMap?): Boolean {
        if (Build.VERSION.SDK_INT < 35 || rankings == null) return false
        return try {
            val ranking = Ranking()
            rankings.getRanking(sbn.key, ranking) && Ranking::class.java.getMethod("hasSensitiveContent").invoke(ranking) == true
        } catch (_: ReflectiveOperationException) {
            false // then the text is Android's own "hidden", or the app's: the look at its words remains
        }
    }

    companion object {
        @Volatile
        private var running: MirrorService? = null

        fun component(context: Context) = ComponentName(context, MirrorService::class.java)

        fun allowed(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 27) return context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component(context))
            // Android 8.0: the setting that the listener list writes.
            val enabled = android.provider.Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == component(context) }
        }

        /** The link was switched on, perhaps after Android bound this. */
        fun onLinkOn() {
            running?.report()
        }

        /** The user's choice changed. */
        fun onChoice(context: Context) {
            val service = running
            when {
                !MirrorSettings(context).on -> {
                    if (service != null) runCatching { service.requestUnbind() }
                    SimBridgeLink.mirror(context) { it.onAll(null) }
                }
                service != null -> service.report()
                allowed(context) -> runCatching { requestRebind(component(context)) }
                else -> SimBridgeLink.mirror(context) { it.onAll(null) }
            }
        }

        fun appName(context: Context, app: String): String = try {
            context.packageManager.getApplicationInfo(app, 0).loadLabel(context.packageManager).toString()
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            ""
        }

        fun icon(context: Context, app: String): ByteArray? = try {
            val drawable = context.packageManager.getApplicationIcon(app)
            intArrayOf(64, 48, 32).firstNotNullOf { side ->
                val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, side, side)
                drawable.draw(Canvas(bitmap))
                val out = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                bitmap.recycle()
                out.toByteArray().takeIf { it.size <= MirrorDesk.MAX_ICON }
            }
        } catch (_: Exception) {
            null
        }

        private fun <T> IntArray.firstNotNullOf(transform: (Int) -> T?): T? {
            for (element in this) transform(element)?.let { return it }
            return null
        }
    }
}

/** What the user chose, on this phone only. Off, and no app, until then. */
internal class MirrorSettings(context: Context) : MirrorChoice {
    private val prefs = context.getSharedPreferences("simbridge_mirror", Context.MODE_PRIVATE)

    override var on: Boolean
        get() = prefs.getBoolean("on", false)
        set(value) = prefs.edit().putBoolean("on", value).apply()

    override val apps: Set<String> get() = prefs.getStringSet("apps", null)?.toSet().orEmpty()
    override val codes: Set<String> get() = prefs.getStringSet("codes", null)?.toSet().orEmpty()

    fun choose(app: String, on: Boolean) {
        prefs.edit().putStringSet("apps", if (on) apps + app else apps - app).apply()
        if (!on) allowCodes(app, false)
    }

    fun allowCodes(app: String, on: Boolean) {
        prefs.edit().putStringSet("codes", if (on) codes + app else codes - app).apply()
    }
}
