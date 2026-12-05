package dev.simbridge.ui.remote

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.sync.Access
import dev.simbridge.remote.sync.BlockList
import dev.simbridge.remote.sync.Checkup
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.FileTransfers
import dev.simbridge.remote.sync.InternetSharing
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.PhoneRinger
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.text.TextLink
import dev.simbridge.remote.view.ConversationWindow
import dev.simbridge.remote.view.Found
import dev.simbridge.ui.remote.notify.NoticeSettings
import kotlinx.coroutines.CoroutineScope

/** Everything that the second phone's screens show, without Android and without the phone: the samples of the pictures are made of it too. */
@Immutable
internal data class RemoteFacts(
    val link: RemoteUi,
    /** Not connected for longer than a moment: the line at the top says so. */
    val away: Boolean = false,
    /** The lists were read. */
    val loaded: Boolean = false,
    val conversations: List<Conversation> = emptyList(),
    /** Of blocked senders. */
    val aside: List<Conversation> = emptyList(),
    val calls: List<CallRow> = emptyList(),
    val directory: Directory = Directory(emptyList()),
    val unread: Int = 0,
    val missed: Int = 0,
    val rows: RowSync.State = RowSync.State(),
    val deleting: Deleting = Deleting(),
    val scheduled: List<ScheduledText> = emptyList(),
    /** Android gives no exact times on the SIM phone. */
    val inexact: Boolean = false,
    val cannotSchedule: Boolean = false,
    val drafts: Map<Long, String> = emptyMap(),
    val sims: Map<String, Int> = emptyMap(),
    val blocks: BlockList.State = BlockList.State(),
    /** Contacts on their way to the SIM phone. */
    val saving: List<ContactDraft> = emptyList(),
    val callAccess: Access = Access.UNKNOWN,
    val contactAccess: Access = Access.UNKNOWN,
    val fetches: Map<String, MmsMedia.Fetch> = emptyMap(),
    val notices: NoticeSettings = NoticeSettings(),
    val noticesAllowed: Boolean = true,
    /** Android lets the connection go on while this phone sleeps. */
    val exempt: Boolean = true,
    /** What calls on this phone still need from Android; whether it has calls at all; the words sent to a caller instead of answering. */
    val callNeeds: List<CallNeed> = emptyList(),
    val hasTelecom: Boolean = true,
    val rejectTexts: List<String> = emptyList(),
    /** Of the numbers that are emergency calls. */
    val region: String = "",
    /** For pictures; null: the clock. */
    val fixedNow: Long? = null,
    val controls: PhoneControls.State = PhoneControls.State(),
    val sharing: InternetSharing.State = InternetSharing.State(),
    val ringer: PhoneRinger.State = PhoneRinger.State(),
    val checkup: Checkup.State = Checkup.State(),
    val files: FileTransfers.State = FileTransfers.State(),
    val mirror: MirroredNotifications.State = MirroredNotifications.State(),
    val backup: BackupWork = BackupWork(),
    /** Deleting here may delete on the SIM phone too; off until the user wants it. */
    val deleteThere: Boolean = false,
    /** A call lives here or there. */
    val inCall: Boolean = false,
) {
    val info: PhoneSnapshot get() = link.info
    val connected get() = link.state.phase == RemoteState.Phase.CONNECTED
    val now get() = fixedNow ?: System.currentTimeMillis()

    /** Which SIM is only worth a sign where there is a choice. */
    val showsSims get() = info.sims.size > 1

    fun slot(subscription: Int): Int? = if (showsSims) info.slot(subscription) else null
    fun conversation(id: Long): Conversation? = conversations.firstOrNull { it.id == id } ?: aside.firstOrNull { it.id == id }
}

/** A backup that is being made or read. [file]: made, ready to be saved. [found]: what a chosen file holds. */
@Immutable
internal data class BackupWork(
    val working: Boolean = false,
    val made: Boolean = false,
    val found: dev.simbridge.remote.backup.Backup.Found? = null,
    val restored: dev.simbridge.remote.backup.Backup.Counts? = null,
    val problem: BackupProblem? = null,
)

internal enum class BackupProblem { NOT_OURS, TOO_NEW, CANNOT_OPEN, DAMAGED, TOO_LARGE, NO_ROOM, NOT_NOW }

/** Pages that ask the SIM phone while they are looked at. */
internal enum class Looked { CONTROLS, SHARING, RING, CHECKUP }

/** What waits for the SIM phone's word. */
@Immutable
internal data class Deleting(val messages: Set<Long> = emptySet(), val calls: Set<Long> = emptySet(), val threads: Set<Long> = emptySet())

/** What the user wants to be gone. */
@Immutable
internal sealed interface Deletion {
    data class Messages(val ids: List<Long>) : Deletion
    data class Conversations(val ids: List<Long>) : Deletion

    /** [ids] null: the whole list. */
    data class Calls(val ids: List<Long>?) : Deletion
}

/** Pictures, which come later than everything else. */
internal interface PhotoSource {
    suspend fun contact(key: String): ImageBitmap? = null
    suspend fun thumbnail(content: MmsContent, part: MmsAttachment): ImageBitmap? = null

    /** The whole picture, as large as a screen. */
    suspend fun picture(content: MmsContent, part: MmsAttachment): ImageBitmap? = null

    object None : PhotoSource
}

/** What the second phone's screens can do. */
internal interface PhoneActions : RemoteActions {
    /** Null: no phone is open. */
    fun window(scope: CoroutineScope, thread: Long, wanted: Long?): ConversationWindow? = null

    /** The conversation on the screen: what comes is read. Null: none. */
    fun reading(thread: Long?) = Unit
    fun send(text: String, thread: Long, subscription: Int) = Unit
    fun retry(message: Long) = Unit
    fun wholeText(message: Message) = Unit
    fun save(content: MmsContent, part: MmsAttachment) = Unit
    fun schedule(text: String, conversation: Conversation, subscription: Int, atMs: Long, done: (ScheduledTexts.Problem?) -> Unit) = Unit
    fun cancelScheduled(text: ScheduledText, edit: Boolean = false) = Unit
    fun draft(thread: Long, text: String) = Unit
    fun setRead(threads: List<Long>, read: Boolean) = Unit
    fun pin(threads: List<Long>, on: Boolean) = Unit
    fun mute(threads: List<Long>, on: Boolean) = Unit

    /** [here]: not on the SIM phone. */
    fun delete(what: Deletion, here: Boolean) = Unit
    fun openConversation(address: String, text: String? = null, done: (Long) -> Unit) = Unit
    suspend fun search(query: String): List<Found> = emptyList()

    /** [subscription] null: the wish for this person, or the phone's own choice. */
    fun call(number: String, subscription: Int? = null) = Unit
    fun runCode(code: String, subscription: Int) = Unit
    fun callsSeen() = Unit

    /** True: kept, and on its way to the SIM phone. */
    fun saveContact(wish: ContactDraft.Wish, done: (Boolean) -> Unit = {}) = Unit
    fun retryContact(id: String) = Unit
    fun discardContact(id: String) = Unit
    fun chooseSim(addresses: List<String>, subscription: Int?) = Unit
    fun block(addresses: List<String>, on: Boolean) = Unit
    fun settleBlocks(keepMine: Boolean) = Unit

    /** [code]: it is not shown while it is copied. */
    fun copy(text: String, code: Boolean = false) = Unit
    fun open(link: TextLink) = Unit
    fun setNotices(settings: NoticeSettings) = Unit

    /** Android's page; for one conversation where Android has that. */
    fun openNoticeSettings(conversation: Conversation? = null) = Unit
    fun allowNotices() = Unit
    fun exempt() = Unit
    fun openLanguage() = Unit
    /** Android's page for what calls need; null: the ringtone. */
    fun openCallSetting(need: CallNeed?) = Unit
    fun setRejectTexts(texts: List<String>) = Unit

    // The SIM phone itself.
    fun looked(page: Looked, on: Boolean) = Unit
    fun control(control: PhoneControls.Control, value: Int) = Unit
    fun askControls() = Unit
    fun share(on: Boolean) = Unit
    fun shareBluetooth(on: Boolean) = Unit
    fun ring(on: Boolean) = Unit
    fun askCheckup() = Unit

    // Files.
    fun pickFiles() = Unit
    fun acceptFile(id: String) = Unit
    fun refuseFile(id: String) = Unit
    fun cancelFile(id: String) = Unit
    fun forgetFile(id: String) = Unit
    fun forgetFiles() = Unit
    fun openFile(transfer: FileTransfer) = Unit

    // This phone.
    fun setMirror(on: Boolean) = Unit
    fun mirrorChoice(app: String, choice: MirroredNotifications.AppChoice) = Unit
    fun openNoticeAccess() = Unit
    fun makeBackup(passphrase: String) = Unit
    fun chooseBackup(passphrase: String) = Unit
    fun restoreBackup() = Unit
    fun endBackup() = Unit
    fun setDeleteThere(on: Boolean) = Unit
}
