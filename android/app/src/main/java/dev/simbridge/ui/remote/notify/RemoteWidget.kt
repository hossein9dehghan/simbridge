package dev.simbridge.ui.remote.notify

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import dev.simbridge.R
import dev.simbridge.remote.Remote
import dev.simbridge.remote.RemotePhone
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.remote.RemoteActivity
import kotlinx.coroutines.launch
import java.text.NumberFormat

/** How many messages are unread and calls were missed. Counts only: nothing of who or what stands on the home screen. */
class RemoteWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val notices = RemoteNotifications.get(context)
        notices.scope.launch { update(context, Remote.get(context).phone.value) }
    }

    companion object {
        /** [phone] null: none is open. */
        fun update(context: Context, phone: RemotePhone?) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(context, RemoteWidget::class.java))
            if (ids.isEmpty()) return
            val (unread, missed) = try {
                (phone?.messages?.unreadCount() ?: 0) to (phone?.calls?.newMissedCount() ?: 0)
            } catch (_: RuntimeException) {
                return // the store was closed meanwhile
            }
            val numbers = NumberFormat.getIntegerInstance(context.resources.configuration.locales[0])
            val views = RemoteViews(context.packageName, R.layout.remote_widget)
            views.setTextViewText(R.id.remote_widget_unread, numbers.format(unread))
            views.setTextViewText(R.id.remote_widget_unread_label, context.resources.getQuantityString(R.plurals.r_widget_unread, unread))
            views.setTextViewText(R.id.remote_widget_missed, context.resources.getQuantityString(R.plurals.r_missed_calls, missed, missed))
            views.setViewVisibility(R.id.remote_widget_missed, if (missed > 0) View.VISIBLE else View.GONE)
            views.setOnClickPendingIntent(R.id.remote_widget, PendingIntent.getActivity(context, 0, Intent(context, RemoteActivity::class.java).setAction(Intent.ACTION_VIEW).setData(Uri.parse("simbridge:widget")), PendingIntent.FLAG_IMMUTABLE))
            manager.updateAppWidget(ids, views)
        }
    }
}

/** The launcher's shortcuts of the second phone: made by the app, so that the SIM phone has none. */
internal object RemoteShortcuts {
    private const val NEW = "new"
    private const val KEYPAD = "keypad"

    fun begin(context: Context) {
        fun make(id: String, label: Int, tab: String) = ShortcutInfo.Builder(context, id)
            .setActivity(ComponentName(context, LinkActivity::class.java))
            .setShortLabel(context.getString(label)).setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher)).setRank(if (id == NEW) 0 else 1)
            .setIntent(Intent(context, RemoteActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(RemoteActivity.TAB, tab)).build()
        try {
            val shortcuts = context.getSystemService(ShortcutManager::class.java)
            val conversations = shortcuts.dynamicShortcuts.filter { it.id.startsWith("c-") }.take(maxOf(0, shortcuts.maxShortcutCountPerActivity - 2))
            shortcuts.dynamicShortcuts = listOf(make(NEW, R.string.r_new_message, RemoteActivity.TAB_NEW), make(KEYPAD, R.string.r_keypad, RemoteActivity.TAB_KEYPAD)) + conversations
        } catch (_: RuntimeException) {
            // The user is locked, or it was too often.
        }
    }

    /** The conversations go; what has no name stays. */
    fun forget(context: Context) = try {
        val shortcuts = context.getSystemService(ShortcutManager::class.java)
        val ids = shortcuts.dynamicShortcuts.map { it.id }.filter { it.startsWith("c-") }
        if (android.os.Build.VERSION.SDK_INT >= 30) shortcuts.removeLongLivedShortcuts(ids)
        shortcuts.removeDynamicShortcuts(ids)
    } catch (_: RuntimeException) {
    }
}
