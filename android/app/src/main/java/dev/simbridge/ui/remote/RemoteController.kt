package dev.simbridge.ui.remote

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.LruCache
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.simbridge.R
import dev.simbridge.remote.CallDoor
import dev.simbridge.remote.Remote
import dev.simbridge.remote.RemotePhone
import dev.simbridge.remote.ble.AndroidCentralPort
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.backup.BackupFile
import dev.simbridge.remote.sync.BlockList
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.FileTransfers
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.sync.SendOutcome
import dev.simbridge.remote.text.DialProblem
import dev.simbridge.remote.text.TextLink
import dev.simbridge.remote.view.Aside
import dev.simbridge.remote.view.ConversationWindow
import dev.simbridge.remote.view.Found
import dev.simbridge.remote.view.MessageSearch
import dev.simbridge.remote.view.SimRule
import dev.simbridge.role.RoleActivity
import dev.simbridge.ui.logFailure
import dev.simbridge.ui.remote.notify.NoticeSettings
import dev.simbridge.ui.remote.notify.RemoteNotifications
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.Locale

/** Joins the second phone's screens with what they show and do. One for each activity. */
@SuppressLint("StaticFieldLeak")
internal class RemoteController(private val activity: RemoteActivity) : PhoneActions, PhotoSource {
    private val problems = CoroutineExceptionHandler { _, e -> if (e is Exception) logFailure("second phone", e) }
    private val scope = MainScope() + problems
    private val remote = Remote.get(activity)
    private val notices = RemoteNotifications.get(activity)
    private val phone: RemotePhone? get() = remote.phone.value

    var facts by mutableStateOf(RemoteFacts(RemoteUi(remote.link.state.value, remote.link.phones.value, PhoneSnapshot(), allowed = true, on = true)))
        private set
    var say by mutableStateOf<Say?>(null)
    var asked by mutableStateOf<Question?>(null)

    private val faces = LruCache<String, ImageBitmap>(200)
    private val thumbnails = LruCache<String, ImageBitmap>(60)
    private var reading: Long? = null
    private var visible = false
    private var saving: Pair<MmsContent, MmsAttachment>? = null

    private val permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { answers ->
        look()
        remote.link.permissionsChanged()
        // Android does not ask any more.
        if (answers.isNotEmpty() && answers.filterKeys { it in AndroidCentralPort.permissions }.values.any { !it } && AndroidCentralPort.permissions.none(activity::shouldShowRequestPermissionRationale)) openAppInfo()
    }
    private val notifications = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        look()
        if (!granted && Build.VERSION.SDK_INT >= 33 && !activity.shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)) openNoticeSettings()
    }
    private val document = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> saving?.let { (content, part) -> if (uri != null) write(content, part, uri) } }
    private val picker = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> offer(uris) }

    /** In memory only, while the page waits for Android's file page. */
    private var passphrase: String? = null
    private val backupOut = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri -> writeBackup(uri) }
    private val backupIn = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> readBackup(uri) }

    fun begin() {
        scope.launch {
            combine(remote.link.state, remote.link.phones) { state, phones -> state to phones }.collect { (state, phones) -> facts = facts.copy(link = facts.link.copy(state = state, phones = phones)) }
        }
        scope.launch {
            remote.link.state.map { it.phase == RemoteState.Phase.CONNECTED }.collectLatest { connected ->
                if (connected) facts = facts.copy(away = false) else {
                    // A moment without a link is nothing to speak of.
                    delay(AWAY_MS)
                    facts = facts.copy(away = true)
                }
            }
        }
        scope.launch {
            remote.phone.collectLatest { phone ->
                faces.evictAll()
                thumbnails.evictAll()
                facts = RemoteFacts(facts.link.copy(info = PhoneSnapshot()), away = facts.away, notices = facts.notices, noticesAllowed = facts.noticesAllowed, exempt = facts.exempt, callNeeds = facts.callNeeds, hasTelecom = facts.hasTelecom, rejectTexts = facts.rejectTexts, region = facts.region, deleteThere = facts.deleteThere)
                if (phone != null) watch(phone)
            }
        }
        look()
    }

    private suspend fun watch(phone: RemotePhone) = coroutineScope {
        launch {
            combine(phone.messages.watchConversations(), phone.blocks.state) { all, blocks -> Aside.split(all, blocks.rules, phone.messages::hasOutgoing) }.flowOn(Dispatchers.IO)
                .collect { (shown, aside) -> facts = facts.copy(conversations = shown, aside = aside, loaded = true) }
        }
        phone.messageSync.reading = reading.takeIf { visible }
        if (visible) reading?.let(::seen)
        launch { phone.calls.watch().collect { facts = facts.copy(calls = it) } }
        launch {
            phone.directory.collect {
                faces.evictAll()
                facts = facts.copy(directory = it)
            }
        }
        launch { phone.messages.watchUnread().collect { facts = facts.copy(unread = it) } }
        launch { phone.calls.watchNewMissed().collect { facts = facts.copy(missed = it) } }
        launch { phone.info.state.collect { facts = facts.copy(link = facts.link.copy(info = it)) } }
        launch { phone.rows.state.collect { facts = facts.copy(rows = it) } }
        launch {
            phone.rows.deleting.collect { all ->
                val (calls, texts) = all.partition { it.kind == dev.simbridge.remote.store.RowKind.CALL }
                facts = facts.copy(deleting = Deleting(texts.flatMap { it.locals }.toSet(), calls.flatMap { it.locals }.toSet(), texts.mapNotNull { it.thread }.toSet()))
            }
        }
        launch { phone.scheduled.texts.collect { facts = facts.copy(scheduled = it) } }
        launch { phone.scheduled.inexact.collect { facts = facts.copy(inexact = it) } }
        launch { phone.scheduled.needsUpdate.collect { facts = facts.copy(cannotSchedule = it) } }
        launch { phone.drafts.state.collect { facts = facts.copy(drafts = it) } }
        launch { phone.simChoices.state.collect { facts = facts.copy(sims = it) } }
        launch { phone.blocks.state.collect { facts = facts.copy(blocks = it) } }
        launch { phone.contactOutbox.drafts.collect { facts = facts.copy(saving = it) } }
        launch { phone.people.callAccess.collect { facts = facts.copy(callAccess = it) } }
        launch { phone.people.contactAccess.collect { facts = facts.copy(contactAccess = it) } }
        launch { phone.media.state.collect { facts = facts.copy(fetches = it) } }
        launch { phone.controls.state.collect { facts = facts.copy(controls = it) } }
        launch { phone.sharing.state.collect { facts = facts.copy(sharing = it) } }
        launch { phone.ringer.state.collect { facts = facts.copy(ringer = it) } }
        launch { phone.checkup.state.collect { facts = facts.copy(checkup = it) } }
        launch { phone.files.state.collect { facts = facts.copy(files = it) } }
        launch { phone.mirror.state.collect { facts = facts.copy(mirror = it) } }
        launch { remote.calls.state.collect { facts = facts.copy(inCall = it.lines.isNotEmpty()) } }
    }

    /** What Android may have changed while this was not on the screen. */
    fun look() {
        val power = activity.getSystemService(PowerManager::class.java)
        val telephony = activity.getSystemService(TelephonyManager::class.java)
        facts = facts.copy(
            link = facts.link.copy(allowed = AndroidCentralPort.hasPermissions(activity), on = Remote.isOn(activity)),
            notices = notices.settings, noticesAllowed = activity.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled(),
            exempt = power.isIgnoringBatteryOptimizations(activity.packageName),
            callNeeds = CallSetup.needs(activity), hasTelecom = remote.calls.hasTelecom, rejectTexts = remote.calls.rejectTexts,
            region = telephony?.networkCountryIso?.ifEmpty { null } ?: Locale.getDefault().country,
            deleteThere = Remote.deletesThere(activity),
        )
    }

    fun shown(on: Boolean) {
        visible = on
        phone?.messageSync?.reading = if (on) reading else null
        // What came meanwhile is seen now.
        if (on) reading?.let(::seen)
    }

    fun end() = scope.cancel()

    private fun io(body: suspend (RemotePhone) -> Unit): Job? {
        val phone = phone ?: return null
        return scope.launch(Dispatchers.IO) { body(phone) }
    }

    private fun tell(text: Int, retry: (() -> Unit)? = null) {
        say = Say(text, retry)
    }

    // ------------------------------------------------------------ connection

    override fun allow() {
        val wanted = AndroidCentralPort.permissions + if (Build.VERSION.SDK_INT >= 33) listOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyList()
        permissions.launch(wanted.filter { activity.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }.toTypedArray())
    }

    override fun pair() = activity.startActivity(Intent(activity, RemotePairActivity::class.java))

    override fun turn(on: Boolean) {
        if (on) Remote.enable(activity) else Remote.disable(activity)
        look()
    }

    override fun unpair(id: String) {
        scope.launch { remote.link.unpair(id) }
    }

    override fun use(id: String) = remote.link.use(id)
    override fun tryNow() = remote.link.retryNow()
    override fun mode(mode: ConnectionMode) = remote.setMode(mode)
    override fun role() = activity.startActivity(Intent(activity, RoleActivity::class.java))

    // ------------------------------------------------------------ messages

    override fun window(scope: CoroutineScope, thread: Long, wanted: Long?): ConversationWindow? =
        phone?.let { p -> ConversationWindow(scope + problems, p.messages, thread, { p.messageSync.loadOlder(it) }, wanted) }

    override fun reading(thread: Long?) {
        reading = thread
        phone?.messageSync?.reading = thread.takeIf { visible }
        if (thread != null) seen(thread)
    }

    private fun seen(thread: Long) {
        io { phone ->
            phone.markRead(thread)
            notices.opened(thread)
        }
    }

    override fun send(text: String, thread: Long, subscription: Int) {
        io { it.messageSync.send(text, thread, subscription) }
    }

    override fun retry(message: Long) {
        io { if (it.messageSync.retry(message) == SendOutcome.NOT_SENT && !facts.connected) withContext(Dispatchers.Main) { tell(R.string.r_not_sent_away) } }
    }

    override fun wholeText(message: Message) {
        io { phone ->
            if (!phone.loadWholeText(message)) withContext(Dispatchers.Main) { tell(R.string.r_file_failed) }
        }
    }

    override fun save(content: MmsContent, part: MmsAttachment) {
        scope.launch {
            val phone = phone ?: return@launch
            if (withContext(Dispatchers.IO) { phone.media.original(content, part) } == null) return@launch tell(whyNot(phone.media.state.value[content.key(part)]))
            saving = content to part
            try {
                document.launch(fileName(part))
            } catch (_: android.content.ActivityNotFoundException) {
                tell(R.string.r_file_failed)
            }
        }
    }

    private fun whyNot(fetch: MmsMedia.Fetch?): Int = when (fetch) {
        MmsMedia.Fetch.NeedsWifi -> R.string.r_needs_wifi
        MmsMedia.Fetch.Gone -> R.string.r_file_gone
        MmsMedia.Fetch.TooLarge -> R.string.r_file_too_large
        else -> R.string.r_file_failed
    }

    private fun write(content: MmsContent, part: MmsAttachment, uri: Uri) {
        io { phone ->
            val data = phone.media.original(content, part)
            val written = try {
                data != null && activity.contentResolver.openOutputStream(uri)?.use { it.write(data) } != null
            } catch (_: IOException) {
                false
            }
            withContext(Dispatchers.Main) { tell(if (written) R.string.r_saved else R.string.r_file_failed) }
        }
    }

    override fun schedule(text: String, conversation: Conversation, subscription: Int, atMs: Long, done: (ScheduledTexts.Problem?) -> Unit) {
        val phone = phone ?: return done(ScheduledTexts.Problem.NOT_CONNECTED)
        scope.launch { done(phone.scheduled.add(text, conversation.address, conversation.id, subscription, atMs)) }
    }

    override fun cancelScheduled(text: ScheduledText, edit: Boolean) {
        val phone = phone ?: return
        scope.launch {
            val problem = phone.scheduled.cancel(text.id)
            if (problem != null) return@launch tell(RemoteWords.schedule(problem))
            // It is written again from where it was.
            if (edit) withContext(Dispatchers.IO) { phone.drafts.set(text.thread, text.text) }
        }
    }

    override fun draft(thread: Long, text: String) {
        io { it.drafts.set(thread, text) }
    }

    override fun setRead(threads: List<Long>, read: Boolean) {
        io { phone ->
            threads.forEach { if (read) phone.markRead(it) else phone.messages.markUnread(it) }
            notices.refresh()
        }
    }

    override fun pin(threads: List<Long>, on: Boolean) {
        io { phone -> threads.forEach { phone.messages.setPinned(it, on) } }
    }

    override fun mute(threads: List<Long>, on: Boolean) {
        io { phone ->
            threads.forEach {
                phone.messages.setMuted(it, on)
                if (on) notices.opened(it)
            }
        }
    }

    override fun delete(what: Deletion, here: Boolean) {
        io { phone ->
            if (here) deleteHere(phone, what) else {
                val outcomes = when (what) {
                    is Deletion.Messages -> listOf(phone.rows.deleteMessages(what.ids))
                    is Deletion.Conversations -> what.ids.map { phone.rows.deleteConversation(it) }
                    is Deletion.Calls -> listOf(phone.rows.deleteCalls(what.ids))
                }
                outcomes.firstNotNullOfOrNull(RemoteWords::deletion)?.let { withContext(Dispatchers.Main) { tell(it) } }
            }
            if (what is Deletion.Conversations) what.ids.filter { phone.messages.conversation(it)?.hasMessages != true }.forEach { phone.drafts.set(it, "") }
            notices.refresh()
        }
    }

    private fun deleteHere(phone: RemotePhone, what: Deletion) = when (what) {
        is Deletion.Messages -> phone.media.forget(phone.messages.remove(what.ids).files)
        is Deletion.Conversations -> what.ids.forEach { phone.media.forget(phone.messages.deleteConversation(it).files) }
        is Deletion.Calls -> phone.calls.remove(what.ids ?: phone.calls.list(Int.MAX_VALUE).map { it.id })
    }

    override fun openConversation(address: String, text: String?, done: (Long) -> Unit) {
        scope.launch {
            // Right after the start it is not open yet.
            val phone = withTimeoutOrNull(OPEN_MS) { remote.phone.filterNotNull().first() } ?: return@launch
            val id = withContext(Dispatchers.IO) { phone.messages.open(address).also { if (!text.isNullOrEmpty()) phone.drafts.set(it, text) } }
            done(id)
        }
    }

    override suspend fun search(query: String): List<Found> {
        val phone = phone ?: return emptyList()
        val shown = facts
        return withContext(Dispatchers.IO) { MessageSearch.run(query, shown.conversations + shown.aside, shown.directory) { text, matches -> phone.messages.search(text, matches = matches) } }
    }

    // ------------------------------------------------------------ calls

    override fun call(number: String, subscription: Int?) {
        when (DialProblem.of(number, facts.region)) {
            DialProblem.Kind.EMERGENCY -> asked = Question.Emergency
            DialProblem.Kind.SERVICE_CODE -> runCode(number, subscription ?: 0)
            DialProblem.Kind.INVALID -> tell(R.string.r_not_a_number)
            null -> {
                val door = CallDoor.calls ?: return run { asked = Question.CallsLater }
                door.place(activity, number, subscription ?: SimRule.choose(facts.info, null, facts.sims, number, 0, facts.info.defaultVoice))
            }
        }
    }

    override fun runCode(code: String, subscription: Int) {
        val door = CallDoor.codes
        if (door == null) asked = Question.CodesLater(code) else door.run(activity, code, subscription)
    }

    override fun callsSeen() {
        io { phone ->
            phone.people.markSeen()
            notices.refresh()
        }
    }

    // ------------------------------------------------------------ people

    override fun saveContact(wish: ContactDraft.Wish, done: (Boolean) -> Unit) {
        val phone = phone ?: return done(false)
        scope.launch { done(phone.contactOutbox.add(wish)) }
    }

    override fun retryContact(id: String) {
        io { it.contactOutbox.retry(id) }
    }

    override fun discardContact(id: String) {
        io { it.contactOutbox.discard(id) }
    }

    override fun chooseSim(addresses: List<String>, subscription: Int?) {
        io { it.simChoices.set(subscription, addresses) }
    }

    override fun block(addresses: List<String>, on: Boolean) {
        io { phone ->
            val problem = if (on) phone.blocks.add(addresses.map { Rule.of(it, calls = true, messages = true) }) else {
                // Every rule that hides them; one for many numbers is not taken away for one of them.
                phone.blocks.state.value.rules.filter { rule -> addresses.any { rule.value == it || (rule.kind != Rule.Kind.PREFIX && rule.matches(it)) } }.forEach { phone.blocks.remove(it) }
                null
            }
            withContext(Dispatchers.Main) {
                when (problem) {
                    BlockList.Problem.INVALID -> tell(R.string.r_block_invalid)
                    BlockList.Problem.TOO_MANY -> tell(R.string.r_block_too_many)
                    null -> tell(if (on) R.string.r_blocked_done else R.string.r_unblocked_done)
                }
            }
        }
    }

    override fun settleBlocks(keepMine: Boolean) {
        io { it.blocks.settle(keepMine) }
    }

    // ------------------------------------------------------------ this phone

    override fun copy(text: String, code: Boolean) {
        RemoteNotifications.copy(activity, text, code)
        // Android 13 shows it by itself.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(activity, R.string.r_copied, Toast.LENGTH_SHORT).show()
    }

    override fun open(link: TextLink) = when (link.kind) {
        TextLink.Kind.WEB -> open(Intent(Intent.ACTION_VIEW, Uri.parse(link.target)).addCategory(Intent.CATEGORY_BROWSABLE))
        TextLink.Kind.MAIL -> open(Intent(Intent.ACTION_VIEW, Uri.fromParts("mailto", link.target, null)))
        TextLink.Kind.NUMBER -> call(link.target)
    }

    private fun open(vararg intents: Intent) {
        for (intent in intents) try {
            return activity.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            continue
        } catch (_: SecurityException) {
            continue
        }
        tell(R.string.r_nothing_opens)
    }

    override fun setNotices(settings: NoticeSettings) {
        notices.set(settings)
        facts = facts.copy(notices = settings)
    }

    override fun openNoticeSettings(conversation: Conversation?) {
        val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        val id = phone?.id
        if (conversation == null || id == null || Build.VERSION.SDK_INT < 30) return open(app)
        open(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, dev.simbridge.ui.remote.notify.AndroidNotices.MESSAGES)
                .putExtra(Settings.EXTRA_CONVERSATION_ID, dev.simbridge.ui.remote.notify.AndroidNotices.shortcutId(id, conversation.id)),
            app,
        )
    }

    override fun allowNotices() = if (Build.VERSION.SDK_INT >= 33) notifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openNoticeSettings()

    private fun openAppInfo() = open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self()))
    private fun self() = Uri.fromParts("package", activity.packageName, null)

    @SuppressLint("BatteryLife") // reachable all day is what this app is for
    override fun exempt() = open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, self()), Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

    override fun openCallSetting(need: CallNeed?) = open(CallSetup.settings(activity, need))

    override fun setRejectTexts(texts: List<String>) {
        remote.calls.rejectTexts = texts.map(String::trim).filter(String::isNotEmpty)
        // As typed, so that a field being emptied stays where it is.
        facts = facts.copy(rejectTexts = texts)
    }

    override fun openLanguage() = if (Build.VERSION.SDK_INT >= 33) open(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, self()), Intent(Settings.ACTION_LOCALE_SETTINGS)) else open(Intent(Settings.ACTION_LOCALE_SETTINGS))

    // ------------------------------------------------------------ the SIM phone itself

    override fun looked(page: Looked, on: Boolean) {
        val phone = phone ?: return
        when (page) {
            Looked.CONTROLS -> if (on) scope.launch { phone.controls.ask() }
            Looked.SHARING -> if (on) phone.sharing.opened() else phone.sharing.closed()
            Looked.RING -> if (on) phone.ringer.opened() else phone.ringer.closed()
            Looked.CHECKUP -> if (on) scope.launch { phone.checkup.opened() } else phone.checkup.closed()
        }
    }

    override fun control(control: PhoneControls.Control, value: Int) {
        val phone = phone ?: return
        scope.launch { phone.controls.set(control, value) }
    }

    override fun askControls() {
        val phone = phone ?: return
        scope.launch { phone.controls.ask() }
    }

    override fun share(on: Boolean) {
        val phone = phone ?: return
        scope.launch { phone.sharing.set(on) }
    }

    override fun shareBluetooth(on: Boolean) {
        val phone = phone ?: return
        scope.launch { phone.sharing.setBluetooth(on) }
    }

    override fun ring(on: Boolean) {
        val phone = phone ?: return
        scope.launch { if (on) phone.ringer.start() else phone.ringer.stop() }
    }

    override fun askCheckup() {
        val phone = phone ?: return
        scope.launch { phone.checkup.opened() }
    }

    // ------------------------------------------------------------ files

    override fun pickFiles() = try {
        picker.launch(arrayOf("*/*"))
    } catch (_: android.content.ActivityNotFoundException) {
        tell(R.string.r_nothing_opens)
    }

    /** Copied at once: the right to read them ends with this activity. */
    private fun offer(uris: List<Uri>) {
        val phone = phone ?: return
        scope.launch {
            val problems = uris.mapNotNull { uri -> RemoteFiles.offer(activity, phone.files, uri) }
            problems.firstOrNull()?.let { tell(RemoteFiles.problem(it)) }
        }
    }

    override fun acceptFile(id: String) {
        io { it.files.accept(id) }
    }

    override fun refuseFile(id: String) {
        io { it.files.refuse(id) }
    }

    override fun cancelFile(id: String) {
        io { it.files.cancel(id) }
    }

    override fun forgetFile(id: String) {
        io { it.files.forget(id) }
    }

    override fun forgetFiles() {
        io { it.files.forgetAllOver() }
    }

    override fun openFile(transfer: FileTransfer) {
        val uri = transfer.savedName?.let(Uri::parse) ?: return tell(R.string.r_files_gone_here)
        open(Intent(Intent.ACTION_VIEW).setDataAndType(uri, transfer.type.ifEmpty { "*/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    // ------------------------------------------------------------ this phone

    override fun setMirror(on: Boolean) {
        phone?.mirror?.setEnabled(on)
    }

    override fun mirrorChoice(app: String, choice: MirroredNotifications.AppChoice) {
        phone?.mirror?.setChoice(app, choice)
    }

    override fun setDeleteThere(on: Boolean) {
        Remote.setDeletesThere(activity, on)
        facts = facts.copy(deleteThere = on)
    }

    override fun makeBackup(passphrase: String) {
        if (phone == null) return backup(BackupWork(problem = BackupProblem.NOT_NOW))
        this.passphrase = passphrase
        val day = android.icu.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(java.util.Date())
        try {
            backupOut.launch("SimBridge $day.${BackupFile.EXTENSION}")
        } catch (_: android.content.ActivityNotFoundException) {
            tell(R.string.r_nothing_opens)
        }
    }

    private fun backup(work: BackupWork) {
        facts = facts.copy(backup = work)
    }

    private fun writeBackup(uri: Uri?) {
        val phone = phone
        val secret = passphrase
        passphrase = null
        if (uri == null || phone == null || secret == null) return
        backup(BackupWork(working = true))
        scope.launch {
            val made = withContext(Dispatchers.IO) {
                try {
                    activity.contentResolver.openOutputStream(uri, "wt")?.use { phone.backup.make(it.buffered(), secret, System.currentTimeMillis()) } != null
                } catch (_: Exception) {
                    false
                }
            }
            backup(if (made) BackupWork(made = true) else BackupWork(problem = BackupProblem.NO_ROOM))
        }
    }

    override fun chooseBackup(passphrase: String) {
        if (phone == null) return backup(BackupWork(problem = BackupProblem.NOT_NOW))
        this.passphrase = passphrase
        try {
            backupIn.launch(arrayOf("*/*"))
        } catch (_: android.content.ActivityNotFoundException) {
            tell(R.string.r_nothing_opens)
        }
    }

    private val chosen get() = java.io.File(activity.cacheDir, "backup-import")

    private fun readBackup(uri: Uri?) {
        val phone = phone
        val secret = passphrase
        if (uri == null || phone == null || secret == null) return
        backup(BackupWork(working = true))
        scope.launch {
            val work = withContext(Dispatchers.IO) {
                try {
                    // The right to read it ends with this activity.
                    activity.contentResolver.openInputStream(uri)?.use { input -> chosen.outputStream().use { input.copyTo(it) } } ?: return@withContext BackupWork(problem = BackupProblem.NOT_OURS)
                    BackupWork(found = phone.backup.check({ chosen.inputStream().buffered() }, secret))
                } catch (e: BackupFile.Problem) {
                    chosen.delete()
                    BackupWork(problem = BackupProblem.valueOf(e.kind.name))
                } catch (_: Exception) {
                    chosen.delete()
                    BackupWork(problem = BackupProblem.NOT_OURS)
                }
            }
            backup(work)
        }
    }

    override fun restoreBackup() {
        val phone = phone
        val secret = passphrase
        val found = facts.backup.found
        if (phone == null || secret == null || found == null) return
        backup(facts.backup.copy(working = true))
        scope.launch {
            val work = withContext(Dispatchers.IO) {
                try {
                    BackupWork(restored = phone.backup.restore({ chosen.inputStream().buffered() }, secret, found.samePhone))
                } catch (_: Exception) {
                    BackupWork(problem = BackupProblem.NOT_NOW)
                } finally {
                    chosen.delete()
                }
            }
            passphrase = null
            backup(work)
        }
    }

    override fun endBackup() {
        passphrase = null
        chosen.delete()
        backup(BackupWork())
    }

    // ------------------------------------------------------------ pictures

    override suspend fun contact(key: String): ImageBitmap? = faces[key] ?: withContext(Dispatchers.IO) {
        phone?.contacts?.photo(key)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.asImageBitmap()
    }?.also { faces.put(key, it) }

    override suspend fun thumbnail(content: MmsContent, part: MmsAttachment): ImageBitmap? {
        val key = content.key(part)
        thumbnails[key]?.let { return it }
        return withContext(Dispatchers.IO) { phone?.media?.thumbnail(content, part)?.let { decode(it, THUMBNAIL) } }?.also { thumbnails.put(key, it) }
    }

    override suspend fun picture(content: MmsContent, part: MmsAttachment): ImageBitmap? = withContext(Dispatchers.IO) { phone?.media?.original(content, part)?.let { decode(it, SCREEN) } }

    /** Never larger than it should be, whatever the bytes say. */
    private fun decode(data: ByteArray, pixels: Int): ImageBitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, size)
        if (size.outWidth <= 0 || size.outHeight <= 0) return null
        var sample = 1
        while (maxOf(size.outWidth, size.outHeight) / sample > pixels) sample *= 2
        return try {
            BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    internal companion object {
        private const val AWAY_MS = 4_000L
        private const val OPEN_MS = 10_000L
        private const val THUMBNAIL = 720
        private const val SCREEN = 2_560

        /** The ending follows the type; the name's own ending could say something else. */
        fun fileName(part: MmsAttachment, ending: (String) -> String? = { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }): String {
            val safe = part.name.map { if (it.isLetterOrDigit() || it in " ._-()") it else '_' }.joinToString("").trim('.', ' ').take(80)
            val known = ending(part.type.lowercase()) ?: return safe.ifEmpty { "file" }
            val base = if ('.' in safe) safe.substringBeforeLast('.') else safe
            return base.ifEmpty { if (part.isPicture) "photo" else "file" } + "." + known
        }
    }
}
