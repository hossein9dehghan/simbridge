package dev.simbridge.ui.remote.notify

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.app.RemoteInput
import dev.simbridge.remote.Remote
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Notice
import dev.simbridge.remote.store.OutgoingJob
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.sync.Announcer
import dev.simbridge.remote.text.VerificationCode
import dev.simbridge.remote.view.SimRule
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the user is told on the second phone: notifications, the widget, the launcher's shortcuts. Begins with the role, also without a screen. */
internal class RemoteNotifications private constructor(private val context: Context) {
    private class Open(val phone: RemotePhone, val book: NoticeBook)

    @Volatile
    private var open: Open? = null
    private val prefs = context.getSharedPreferences("simbridge_remote_ui", Context.MODE_PRIVATE)
    private val problems = CoroutineExceptionHandler { _, _ -> } // may quote user data: not logged
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + problems)

    /** Read often; kept in memory. */
    @Volatile
    var settings: NoticeSettings = load()
        private set

    private fun load() = NoticeSettings(
        prefs.getBoolean(MESSAGES, true), prefs.getBoolean(MISSED, true), prefs.getBoolean(BATTERY, true),
        prefs.getString(CONTENT, null)?.let { name -> NoticeSettings.Content.entries.firstOrNull { it.name == name } } ?: NoticeSettings.Content.ALWAYS,
    )

    fun set(new: NoticeSettings) {
        settings = new
        prefs.edit().putBoolean(MESSAGES, new.messages).putBoolean(MISSED, new.missed).putBoolean(BATTERY, new.battery).putString(CONTENT, new.content.name).apply()
        // What is there now takes the new look; names leave the launcher.
        scope.launch {
            if (new.content == NoticeSettings.Content.NEVER) RemoteShortcuts.forget(context)
            refresh()
        }
    }

    private fun begin() {
        AndroidNotices.channels(context)
        val remote = Remote.get(context)
        val before = remote.onPhone
        remote.onPhone = { phone ->
            before(phone)
            attach(phone)
        }
        scope.launch {
            remote.phone.collectLatest { phone ->
                if (phone == null) {
                    if (remote.link.phones.value.isEmpty()) {
                        open = null
                        AndroidNotices.forget(context)
                    }
                    RemoteWidget.update(context, null)
                } else {
                    RemoteShortcuts.begin(context)
                    phone.badge.collect { RemoteWidget.update(context, phone) }
                }
            }
        }
    }

    private fun attach(phone: RemotePhone) {
        if (open?.phone?.id?.let { it != phone.id } == true) AndroidNotices.forget(context)
        val book = NoticeBook(PhoneNotices(phone), AndroidNotices(context, phone) { settings }) { settings }
        open = Open(phone, book)
        phone.announcer = Quiet(book)
    }

    /** Android may refuse a notification (too many, no permission): that must not stop what was received. */
    private class Quiet(private val book: NoticeBook) : Announcer {
        private suspend fun quietly(body: suspend () -> Unit) = try {
            body()
        } catch (e: RuntimeException) {
            if (e is kotlinx.coroutines.CancellationException) throw e else Unit
        }

        override suspend fun message(notice: Notice) = quietly { book.message(notice) }
        override suspend fun missed(calls: List<CallRow>) = quietly { book.missed(calls) }
        override suspend fun notSent(job: OutgoingJob, unconfirmed: Boolean) = quietly { book.notSent(job, unconfirmed) }
        override suspend fun clear(kind: RowKind, ids: List<Long>) = quietly { book.clear(kind, ids) }
        override suspend fun lowBattery(percent: Int) = quietly { book.lowBattery(percent) }
    }

    /** Something was read or deleted here. */
    fun refresh() = quietly { open?.book?.refresh() }
    fun opened(thread: Long) = quietly { open?.book?.opened(thread) }
    fun replied(phone: String, thread: Long, text: String) = quietly { open?.takeIf { it.phone.id == phone }?.book?.replied(thread, text, System.currentTimeMillis()) }

    private fun quietly(body: () -> Unit) = try {
        body()
    } catch (_: RuntimeException) {
        // The store was closed meanwhile.
    }

    companion object {
        private const val MESSAGES = "messages"
        private const val MISSED = "missed"
        private const val BATTERY = "battery"
        private const val CONTENT = "content"

        @android.annotation.SuppressLint("StaticFieldLeak") // holds the application context only
        private var instance: RemoteNotifications? = null

        @Synchronized
        fun get(context: Context): RemoteNotifications = instance ?: RemoteNotifications(context.applicationContext).also {
            instance = it
            it.begin()
        }

        fun copy(context: Context, text: String, code: Boolean) {
            val clip = ClipData.newPlainText(context.getString(dev.simbridge.R.string.r_app), text)
            if (code && Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        }
    }
}

/** The buttons of the notifications. Not exported: only Android has their PendingIntents. */
class NoticeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(PHONE) ?: return
        val thread = intent.getLongExtra(THREAD, 0)
        val message = intent.getLongExtra(MESSAGE, 0)
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TEXT)?.toString()?.trim().orEmpty()
        val action = intent.action ?: return
        val app = context.applicationContext
        val notices = RemoteNotifications.get(app)
        val remote = Remote.get(app)
        // Without a process there is no connection yet either.
        if (Remote.isOn(app)) remote.start()
        val pending = goAsync()
        val hold = remote.link.awake.begin()
        notices.scope.launch {
            try {
                // A broadcast may take 10 s; what was begun goes on without it.
                withTimeoutOrNull(WAIT_MS) {
                    val phone = remote.phone.first { it?.id == id } ?: return@withTimeoutOrNull
                    when (action) {
                        COPY -> phone.messages.message(message)?.let { VerificationCode.find(it.text) }?.let { RemoteNotifications.copy(app, it, code = true) }
                        READ -> phone.markRead(thread)
                        REPLY -> if (text.isNotEmpty()) reply(notices, phone, thread, text)
                    }
                }
            } finally {
                hold.close()
                pending.finish()
            }
        }
    }

    /** Into the outbox at once: from there it goes once, whatever happens to this process. */
    private suspend fun reply(notices: RemoteNotifications, phone: RemotePhone, thread: Long, text: String) {
        val conversation = phone.messages.conversation(thread) ?: return
        val info = phone.info.state.value
        val sim = SimRule.choose(info, null, phone.simChoices.state.value, conversation.address, conversation.lastSubscription, info.defaultSms)
        notices.replied(phone.id, thread, text)
        // Its own coroutine: the wait for the answer may be longer than the broadcast. It is in the queue before what follows.
        notices.scope.launch(start = CoroutineStart.UNDISPATCHED) { phone.messageSync.send(text, thread, sim) }
        phone.markRead(thread)
        notices.refresh()
    }

    companion object {
        const val REPLY = "dev.simbridge.remote.REPLY"
        const val READ = "dev.simbridge.remote.READ"
        const val COPY = "dev.simbridge.remote.COPY"
        const val PHONE = "phone"
        const val THREAD = "thread"
        const val MESSAGE = "message"
        const val TEXT = "text"
        private const val WAIT_MS = 8_000L
    }
}
