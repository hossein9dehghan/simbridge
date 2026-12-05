package dev.simbridge.ui.remote.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.LocusId
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import dev.simbridge.R
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.text.Bidi
import dev.simbridge.remote.text.Initials
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.remote.RemoteActivity
import dev.simbridge.ui.remote.RemoteWords
import java.text.NumberFormat

/** The stores of an open phone. */
internal class PhoneNotices(private val phone: RemotePhone) : NoticeSource {
    override val reading: Long? get() = phone.messageSync.reading
    override fun conversation(thread: Long): Conversation? = phone.messages.conversation(thread)
    override fun unread(thread: Long): List<Message> =
        phone.messages.unreadIds(thread).sorted().takeLast(MOST).mapNotNull(phone.messages::message).filterNot { it.outgoing }.sortedWith(compareBy({ it.dateMs }, { it.order }))

    override fun newMissed() = phone.calls.list(MOST * 5).filter { it.isNew }

    private companion object {
        const val MOST = 20
    }
}

/** Draws notices as Android's notifications: conversations with their faces, a reply, and what may be seen on a locked screen. */
internal class AndroidNotices(private val context: Context, private val phone: RemotePhone, private val settings: () -> NoticeSettings) : NoticePort {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val directory: Directory get() = phone.directory.value

    override fun post(shown: Shown) {
        val content = settings().content
        val builder = when (shown) {
            is Shown.Thread -> thread(shown, content)
            is Shown.Missed -> missed(shown, content)
            is Shown.NotSent -> notSent(shown, content)
            is Shown.Battery -> battery(shown)
        }
        val notification = builder.build()
        manager.notify(shown.key, ID, notification)
        if (shown is Shown.Thread) manager.notify(SUMMARY, ID, summary())
    }

    override fun cancel(key: String) {
        manager.cancel(key, ID)
        if (Shown.thread(key) != null && posted().none { Shown.thread(it) != null && it != key }) manager.cancel(SUMMARY, ID)
    }

    override fun posted(): Set<String> = manager.activeNotifications.filter { it.id == ID }.mapNotNull { it.tag }.filterTo(HashSet()) { it != SUMMARY }

    // ------------------------------------------------------------ messages

    private fun thread(shown: Shown.Thread, content: NoticeSettings.Content): Notification.Builder {
        val conversation = shown.conversation
        val hidden = content == NoticeSettings.Content.NEVER
        val builder = Notification.Builder(context, MESSAGES)
            .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setGroup(GROUP)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(!shown.alert)
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(shown.lines.maxOf { it.dateMs })
            .setNumber(shown.lines.count { !it.mine })
            .setContentIntent(open(THREAD) { putExtra(RemoteActivity.THREAD, conversation.id) })
        if (hidden) {
            builder.setContentTitle(context.getString(R.string.r_app)).setContentText(context.resources.getQuantityString(R.plurals.r_new_messages, shown.lines.size, shown.lines.size))
        } else {
            val title = title(conversation)
            val style = if (Build.VERSION.SDK_INT >= 28) {
                val me = Person.Builder().setName(context.getString(R.string.r_you)).build()
                Notification.MessagingStyle(me).setGroupConversation(conversation.members.isNotEmpty())
            } else {
                @Suppress("DEPRECATION") // Android 8 has no Person yet
                Notification.MessagingStyle(context.getString(R.string.r_you))
            }
            if (conversation.members.isNotEmpty()) style.conversationTitle = title
            for (line in shown.lines) {
                val text = line.text.ifEmpty { line.mms?.let { context.getString(RemoteWords.mms(it)) }.orEmpty() }
                style.addMessage(
                    if (Build.VERSION.SDK_INT >= 28) {
                        Notification.MessagingStyle.Message(text, line.dateMs, if (line.mine) null else person(line.sender))
                    } else {
                        @Suppress("DEPRECATION")
                        Notification.MessagingStyle.Message(text, line.dateMs, if (line.mine) null else name(line.sender))
                    },
                )
            }
            builder.setStyle(style)
            shortcut(conversation, title)?.let {
                builder.setShortcutId(it.id)
                if (Build.VERSION.SDK_INT >= 29) builder.setLocusId(LocusId(it.id))
            }
        }
        if (content == NoticeSettings.Content.UNLOCKED) {
            builder.setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(
                Notification.Builder(context, MESSAGES).setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification).setContentTitle(context.getString(R.string.r_app))
                    .setContentText(context.resources.getQuantityString(R.plurals.r_new_messages, shown.lines.size, shown.lines.size)).build(),
            )
        } else {
            builder.setVisibility(Notification.VISIBILITY_PUBLIC)
        }
        // A code has the first place: that is what the text is for.
        if (shown.hasCode && !hidden) builder.addAction(action(R.string.r_copy_code, NoticeReceiver.COPY, conversation.id, shown.lines.last { !it.mine }.id, locked = true).build())
        if (shown.canReply && !hidden) {
            builder.addAction(
                action(R.string.r_reply, NoticeReceiver.REPLY, conversation.id, mutable = true, locked = true)
                    .addRemoteInput(RemoteInput.Builder(NoticeReceiver.TEXT).setLabel(context.getString(R.string.r_text_message)).build())
                    .apply { if (Build.VERSION.SDK_INT >= 28) setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY) }.setAllowGeneratedReplies(false).build(),
            )
        }
        builder.addAction(action(R.string.r_mark_read, NoticeReceiver.READ, conversation.id).apply { if (Build.VERSION.SDK_INT >= 28) setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ) }.build())
        return builder
    }

    /** [locked]: only after the phone was unlocked. */
    private fun action(title: Int, what: String, thread: Long, message: Long = 0, mutable: Boolean = false, locked: Boolean = false): Notification.Action.Builder {
        val intent = Intent(context, NoticeReceiver::class.java).setAction(what).setData(Uri.fromParts("simbridge", "$thread-$message", null))
            .putExtra(NoticeReceiver.PHONE, phone.id).putExtra(NoticeReceiver.THREAD, thread).putExtra(NoticeReceiver.MESSAGE, message)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (mutable && Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else if (mutable) 0 else PendingIntent.FLAG_IMMUTABLE
        return Notification.Action.Builder(null as Icon?, context.getString(title), PendingIntent.getBroadcast(context, 0, intent, flags)).apply {
            if (locked && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true)
        }
    }

    private fun summary(): Notification = Notification.Builder(context, MESSAGES)
        .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
        .setContentTitle(context.getString(R.string.r_app))
        .setContentText(context.getString(R.string.r_notice_summary))
        .setGroup(GROUP).setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
        .setAutoCancel(true).setOnlyAlertOnce(true).setContentIntent(open("messages") {})
        .build()

    // ------------------------------------------------------------ the rest

    private fun missed(shown: Shown.Missed, content: NoticeSettings.Content): Notification.Builder {
        val callers = NoticeBook.callers(shown.calls)
        val hidden = content == NoticeSettings.Content.NEVER
        val builder = Notification.Builder(context, MISSED)
            .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            .setContentTitle(context.resources.getQuantityString(R.plurals.r_missed_calls, shown.calls.size, shown.calls.size))
            .setAutoCancel(true).setOnlyAlertOnce(!shown.alert).setShowWhen(true).setWhen(shown.calls.maxOfOrNull { it.dateMs } ?: System.currentTimeMillis())
            .setContentIntent(open("calls") { putExtra(RemoteActivity.TAB, RemoteActivity.TAB_CALLS) })
        if (!hidden) builder.setContentText(callers.take(3).joinToString(context.getString(R.string.r_list_separator)) { name(it) })
        if (content == NoticeSettings.Content.UNLOCKED) builder.setVisibility(Notification.VISIBILITY_PRIVATE)
        val one = callers.singleOrNull()?.takeIf { it.isNotEmpty() && !hidden } ?: return builder
        builder.setLargeIcon(face(one))
        builder.addAction(Notification.Action.Builder(null as Icon?, context.getString(R.string.r_call_back), open("call") { putExtra(RemoteActivity.CALL, one) }).build())
        builder.addAction(Notification.Action.Builder(null as Icon?, context.getString(R.string.r_message), open("write") { putExtra(RemoteActivity.WRITE, one) }).build())
        return builder
    }

    private fun notSent(shown: Shown.NotSent, content: NoticeSettings.Content): Notification.Builder = Notification.Builder(context, PROBLEMS)
        .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
        .setCategory(Notification.CATEGORY_ERROR)
        .setContentTitle(context.getString(if (shown.unconfirmed) R.string.r_not_confirmed else R.string.r_not_sent))
        .setContentText(
            if (content == NoticeSettings.Content.NEVER) context.getString(R.string.r_not_sent_hidden)
            else context.getString(if (shown.unconfirmed) R.string.r_not_confirmed_to else R.string.r_not_sent_to, name(shown.address)),
        )
        .setVisibility(if (content == NoticeSettings.Content.UNLOCKED) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_PUBLIC)
        .setAutoCancel(true).setContentIntent(open(THREAD) { putExtra(RemoteActivity.THREAD, shown.thread) })

    private fun battery(shown: Shown.Battery): Notification.Builder = Notification.Builder(context, PROBLEMS)
        .setSmallIcon(dev.simbridge.link.R.drawable.simbridge_link_notification)
        .setCategory(Notification.CATEGORY_STATUS)
        .setContentTitle(context.getString(R.string.r_battery_low))
        .setContentText(context.getString(R.string.r_battery_low_text, NumberFormat.getPercentInstance(context.resources.configuration.locales[0]).format(shown.percent / 100.0)))
        .setAutoCancel(true).setContentIntent(open("messages") {})

    private fun open(name: String, extras: Intent.() -> Unit): PendingIntent {
        val intent = Intent(context, RemoteActivity::class.java).setAction(Intent.ACTION_VIEW).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).apply(extras)
        // What makes one different from another.
        intent.data = Uri.fromParts("simbridge", listOf(name, intent.getLongExtra(RemoteActivity.THREAD, 0), intent.getStringExtra(RemoteActivity.CALL).orEmpty(), intent.getStringExtra(RemoteActivity.WRITE).orEmpty()).joinToString("-").hashCode().toString(), null)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    // ------------------------------------------------------------ who

    private fun name(address: String): String = RemoteWords.name(context, directory, address)

    private fun title(c: Conversation): String =
        if (c.members.isEmpty()) name(c.address) else c.members.joinToString(context.getString(R.string.r_list_separator)) { directory.of(it)?.name?.substringBefore(' ') ?: name(it) }

    @android.annotation.TargetApi(28) // only called where Android is 9 or later
    private fun person(address: String): Person {
        val contact = directory.of(address)
        return Person.Builder().setName(name(address)).setKey(contact?.key ?: address).setImportant(contact?.starred == true).setIcon(face(address)).build()
    }

    private fun face(address: String): Icon = directory.of(address).let { contact -> face(contact?.key?.takeIf { contact.hasPhoto }, contact?.name.orEmpty()) }

    private fun face(key: String?, name: String): Icon = Icon.createWithBitmap(key?.let { phone.contacts.photo(it) }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.let(::round) ?: letters(name))

    private fun round(photo: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(FACE, FACE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawCircle(FACE / 2f, FACE / 2f, FACE / 2f, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(photo, null, android.graphics.Rect(0, 0, FACE, FACE), paint)
        return result
    }

    private fun letters(name: String): Bitmap {
        val result = Bitmap.createBitmap(FACE, FACE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = 0xFF6E6E6E.toInt()
        canvas.drawCircle(FACE / 2f, FACE / 2f, FACE / 2f, paint)
        paint.color = 0xFFFFFFFF.toInt()
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = FACE * 0.4f
        paint.typeface = Typeface.DEFAULT_BOLD
        val text = Initials.of(name).ifEmpty { "#" }
        canvas.drawText(text, FACE / 2f, FACE / 2f - (paint.ascent() + paint.descent()) / 2, paint)
        return result
    }

    /** A conversation in the launcher and in Android's list of conversations. Its id is ours and says nothing. */
    private fun shortcut(c: Conversation, title: String): ShortcutInfo? {
        if (c.members.isNotEmpty() || c.address.isEmpty()) return null
        val intent = Intent(context, RemoteActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(RemoteActivity.THREAD, c.id).putExtra(RemoteActivity.PHONE, phone.id)
        val info = ShortcutInfo.Builder(context, shortcutId(phone.id, c.id))
            .setActivity(ComponentName(context, LinkActivity::class.java))
            .setShortLabel(title.ifBlank { context.getString(R.string.r_message) }).setIntent(intent)
            .setCategories(setOf("dev.simbridge.conversation")).setIcon(face(c.address))
            // Conversations of Android 11 and later; Android 8 and 9 show a plain shortcut.
            .apply { if (Build.VERSION.SDK_INT >= 29) setPerson(person(c.address)).setLongLived(true).setLocusId(LocusId(shortcutId(phone.id, c.id))) }
            .build()
        return try {
            val shortcuts = context.getSystemService(ShortcutManager::class.java)
            if (Build.VERSION.SDK_INT >= 30) shortcuts.pushDynamicShortcut(info) else {
                val others = shortcuts.dynamicShortcuts.filter { it.id != info.id }
                shortcuts.dynamicShortcuts = others.take(maxOf(0, shortcuts.maxShortcutCountPerActivity - 1)) + info
            }
            info
        } catch (_: RuntimeException) {
            null // too often in the background, or the user is locked
        }
    }

    companion object {
        const val MESSAGES = "simbridge_remote_messages"
        const val MISSED = "simbridge_remote_missed"
        const val PROBLEMS = "simbridge_remote_problems"
        private const val GROUP = "messages"
        private const val SUMMARY = "summary"
        private const val THREAD = "thread"
        private const val ID = 0x5B40
        private const val FACE = 128

        fun shortcutId(phone: String, thread: Long) = "c-${phone.hashCode()}-$thread"

        /** Before the first notice; the names follow the language. */
        fun channels(context: Context) = context.getSystemService(NotificationManager::class.java).createNotificationChannels(
            listOf(
                NotificationChannel(MESSAGES, context.getString(R.string.r_channel_messages), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(MISSED, context.getString(R.string.r_channel_missed), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(PROBLEMS, context.getString(R.string.r_channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )

        /** Nothing of a phone that is gone stays. */
        fun forget(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.id == ID }.forEach { manager.cancel(it.tag, ID) }
            RemoteShortcuts.forget(context)
        }
    }
}
