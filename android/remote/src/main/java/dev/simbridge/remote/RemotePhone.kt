package dev.simbridge.remote

import dev.simbridge.protocol.link.KeepAwake
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.remote.backup.Backup
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.store.CallStore
import dev.simbridge.remote.store.ContactStore
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStore
import dev.simbridge.remote.store.PhoneDb
import dev.simbridge.remote.store.RowKind
import dev.simbridge.remote.store.Table
import dev.simbridge.remote.sync.Announcer
import dev.simbridge.remote.sync.BlockList
import dev.simbridge.remote.sync.Checkup
import dev.simbridge.remote.sync.ContactOutbox
import dev.simbridge.remote.sync.Drafts
import dev.simbridge.remote.sync.FileDisk
import dev.simbridge.remote.sync.FileTransfers
import dev.simbridge.remote.sync.InternetSharing
import dev.simbridge.remote.sync.MessageSync
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.remote.sync.OtherDevices
import dev.simbridge.remote.sync.PeopleSync
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.PhoneInfo
import dev.simbridge.remote.sync.PhoneRinger
import dev.simbridge.remote.sync.Pictures
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.sync.ServiceCodeRunner
import dev.simbridge.remote.sync.SimChoices
import dev.simbridge.remote.sync.here
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Everything that this phone knows of one SIM phone: its stores, and the engines that keep them in step. One for the phone that is used
 * ([Remote.phone]). [scope] has a single thread and a SupervisorJob, and ends with it.
 */
class RemotePhone(
    /** [dev.simbridge.remote.pairing.SimPhone.id]. */
    val id: String,
    private val scope: CoroutineScope,
    private val link: PhoneLink,
    val db: PhoneDb,
    private val awake: KeepAwake = KeepAwake.NONE,
    timing: Timing = Timing(),
    now: () -> Long = System::currentTimeMillis,
    /** Only for durations. */
    elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Where pictures of MMS are kept. Null: nowhere. */
    pictures: File? = null,
    /** Where files on their way are kept. Null: nowhere. */
    fileFolder: File? = null,
) {
    class Timing(
        val messages: MessageSync.Timing = MessageSync.Timing(),
        val rows: RowSync.Timing = RowSync.Timing(),
        val contacts: ContactOutbox.Timing = ContactOutbox.Timing(),
        val controls: PhoneControls.Timing = PhoneControls.Timing(),
        val sharing: InternetSharing.Timing = InternetSharing.Timing(),
        val files: FileTransfers.Timing = FileTransfers.Timing(),
        val codes: ServiceCodeRunner.Timing = ServiceCodeRunner.Timing(),
        /** A link that was lost a moment ago comes back by itself: what the user asks for waits that long for it. */
        val gapMs: Long = 5_000,
        /** First pause after a failed write. */
        val storeRetryMs: Long = 1_000,
    )

    private val timings = timing

    val messages = MessageStore(db)
    val calls = CallStore(db)
    val contacts = ContactStore(db)

    val messageSync = MessageSync(scope, link, db, messages, timing.messages, now)
    val people = PeopleSync(scope, link, db, calls, contacts, now)
    val rows = RowSync(scope, link, db, messages, calls, timing.rows, elapsedMs)
    val contactOutbox = ContactOutbox(scope, link, db, timing.contacts)
    val blocks = BlockList(scope, link, db, now)
    val scheduled = ScheduledTexts(scope, link, db, messages, now)
    val info = PhoneInfo(scope, db, now)
    val checkup = Checkup(scope, link)
    val media = MmsMedia(link, Pictures(pictures, db.seal))
    val simChoices = SimChoices(db)
    val drafts = Drafts(db)

    /** The SIM phone's settings (controls.md). */
    val controls = PhoneControls(scope, link, timing.controls)

    /** Its hotspot, the same over Bluetooth, and its VPN for them (sharing.md). */
    val sharing = InternetSharing(scope, link, timing.sharing)

    /** Makes it heard (device.md). */
    val ringer = PhoneRinger(scope, link, now)

    /** USSD codes (device.md). */
    val codes = ServiceCodeRunner(scope, link, timing.codes)

    /** What chosen apps there show (notifications.md). */
    val mirror = MirroredNotifications(scope, link, db)

    /** Photos and files in both directions (files.md). */
    val files = FileTransfers(scope, link, db, FileDisk(fileFolder), timing.files, now)

    /** Messages and calls in an encrypted file (docs/backup-format.md). Blocking. */
    val backup = Backup(messages, calls, id)

    /** What the user does on other devices paired with the same SIM phone (several.md). */
    val elsewhere = OtherDevices(scope, link, messages, messageSync, rows)

    /** Contacts, and whose name is shown for a number. */
    val directory: StateFlow<Directory> = contacts.watch().map { Directory(it) }.stateIn(scope, SharingStarted.Eagerly, Directory(emptyList()))

    /** Unread messages and new missed calls. */
    val badge: Flow<Int> = db.watch(Table.MESSAGES, Table.CALLS) { messages.unreadCount() + calls.newMissedCount() }

    /** Set by the app before the first message: notifications. */
    var announcer: Announcer = Announcer.None
        set(value) {
            field = value
            messageSync.announcer = value
            people.announcer = value
            rows.announcer = value
            info.announcer = value
            elsewhere.announcer = value
        }

    /** What the later parts understand (calls, files, sharing, controls, …): true, it was taken. Asked in this order, before anything is refused. */
    private val more = ArrayList<(Incoming) -> Boolean>()

    /** Called with every new active session, after the engines here. */
    private val onSession = ArrayList<(Long) -> Unit>()

    private val connected = MutableStateFlow(false)
    private var session: Long? = null
    private var lost = false

    init {
        messageSync.patience = ::patience
        rows.patience = ::patience
        scheduled.patience = ::patience
        controls.patience = ::patience
        sharing.patience = ::patience
        ringer.patience = ::patience
        messageSync.isAside = { address -> isAside(address) }
        messageSync.onReport = { id -> scheduled.becomeMessage(id) }
        messageSync.onSeen = { thread -> scope.launch { rows.seen(thread, messages.readBound(thread)) } }
        people.isBlocked = blocks::blocksCall
        rows.onFilesGone = media::forget
        contactOutbox.onConflict = { scope.launch { people.refreshContacts() } }
        scope.launch { directory.collect { contactOutbox.arrived(it) } }
    }

    /** For the later parts: take messages, and hear of sessions. */
    fun extend(onMessage: (Incoming) -> Boolean, onSession: (Long) -> Unit = {}) {
        scope.launch {
            more += onMessage
            this@RemotePhone.onSession += onSession
            session?.let(onSession)
        }
    }

    /** A rule for many numbers hides no conversation in which the user has written. */
    private fun isAside(address: String): Boolean {
        val rule = blocks.messageRule(address) ?: return false
        return rule.kind != Rule.Kind.PREFIX || messages.find(address)?.let { !messages.hasOutgoing(it) } ?: true
    }

    /** Returns when the link is back, or has been gone for longer than a gap. */
    private suspend fun patience() {
        if (!lost) return
        var left = timings.gapMs
        while (!connected.value && left > 0) {
            delay(50)
            left -= 50
        }
    }

    /** The active session, or null: there is none. On [scope]'s thread. */
    fun sessionChanged(new: Long?) {
        connected.value = new != null
        if (new == null) {
            if (session != null) {
                lost = true
                scope.launch {
                    delay(timings.gapMs)
                    if (!connected.value) lost = false
                }
            }
            session = null
            return
        }
        lost = false
        if (new == session) return
        session = new
        val hold = awake.begin() // the first moments of a session have the most to do
        scope.launch {
            delay(HOLD_MS)
            hold.close()
        }
        people.connected(new)
        messageSync.connected(new)
        elsewhere.connected()
        rows.connected()
        contactOutbox.connected()
        scheduled.connected()
        blocks.connected()
        checkup.connected()
        media.connected()
        controls.connected()
        sharing.connected()
        ringer.connected()
        codes.connected()
        mirror.connected()
        files.connected(new)
        onSession.forEach { it(new) }
    }

    /** One after the other, in their order. Stored first, acknowledged then: a failed write is tried again, and without an Ack the phone keeps the message too. */
    suspend fun receive(message: Incoming) {
        val hold = awake.begin()
        try {
            val e = message.envelope
            when (e.payloadCase) {
                Envelope.PayloadCase.SMS_RECEIVED -> stored(message) { messageSync.ingest(e.smsReceived) }.also { rows.arrived(RowKind.SMS) }
                Envelope.PayloadCase.SMS_STATUS -> stored(message) { messageSync.ingest(e.smsStatus) }
                Envelope.PayloadCase.CALL_LOG_PAGE -> stored(message) { people.ingest(e.callLogPage) }.also { rows.arrived(RowKind.CALL) }
                Envelope.PayloadCase.MMS_PAGE -> stored(message) { messageSync.ingest(e.mmsPage) }.also { rows.arrived(RowKind.MMS) }
                Envelope.PayloadCase.CONTACTS_PAGE -> {
                    var used = true
                    stored(message, acknowledge = false) { used = people.ingest(e.contactsPage) }
                    if (used) message.acknowledge?.invoke() else message.refuse(ProtoError.Code.UNSUPPORTED)
                }
                Envelope.PayloadCase.SIM_LIST -> info.receive(e.simList)
                Envelope.PayloadCase.DEVICE_STATUS -> info.receive(e.deviceStatus)
                Envelope.PayloadCase.PHONE_ACCESS -> rows.receive(e.phoneAccess, message.session)
                Envelope.PayloadCase.ROWS_STATE -> rows.receive(e.rowsState)
                Envelope.PayloadCase.SCHEDULED_LIST -> scheduled.receive(e.scheduledList, message.session)
                Envelope.PayloadCase.BLOCK_STATE -> blocks.receive(e.blockState, message.session)
                Envelope.PayloadCase.CHECKUP_REPORT -> checkup.receive(e.checkupReport, message.session)
                Envelope.PayloadCase.CONTROL_STATE -> controls.receive(e.controlState, message.session)
                Envelope.PayloadCase.SHARING_STATE -> sharing.receive(e.sharingState, message.session)
                Envelope.PayloadCase.RING_STATE -> ringer.receive(e.ringState, message.session)
                Envelope.PayloadCase.USSD_STATE -> codes.receive(e.ussdState)
                Envelope.PayloadCase.MIRROR_CHANGE -> mirror.receive(e.mirrorChange, message.session)
                Envelope.PayloadCase.FILE_OFFER -> files.receive(e.fileOffer)
                Envelope.PayloadCase.FILE_STATE -> files.receive(e.fileState)
                Envelope.PayloadCase.FILE_PULL -> files.answer(e.filePull, message)
                Envelope.PayloadCase.ELSEWHERE -> stored(message, acknowledge = false) { elsewhere.receive(e.elsewhere) }
                else -> if (more.none { it(message) }) message.refuse(ProtoError.Code.UNSUPPORTED)
            }
        } finally {
            hold.close()
        }
    }

    private suspend fun stored(message: Incoming, acknowledge: Boolean = true, store: suspend () -> Unit) {
        var pause = timings.storeRetryMs
        while (true) {
            try {
                store()
                if (acknowledge) message.acknowledge?.invoke()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                delay(pause)
                pause = minOf(pause * 2, 30_000)
            }
        }
    }

    /** The user looks at a conversation, or said that it is read: it is read on the SIM phone too, where that is allowed. */
    suspend fun markRead(thread: Long) = scope.here {
        // Before: what comes meanwhile was not seen.
        val bound = messages.readBound(thread)
        val ids = messages.unreadIds(thread)
        messages.markRead(thread)
        if (ids.isNotEmpty()) announcer.clear(RowKind.SMS, ids)
        rows.seen(thread, bound)
    }

    /** The whole of a text that came cut. False: not now. */
    suspend fun loadWholeText(message: Message): Boolean {
        val text = message.mms?.let { media.text(it) } ?: return false
        messages.setText(message.id, text)
        return true
    }

    /** Ends everything that runs. [erase]: nothing of it stays. Not from [scope]. */
    suspend fun close(erase: Boolean) {
        scope.coroutineContext.job.cancelAndJoin()
        if (erase) {
            db.eraseAll()
            media.eraseAll()
            files.reset()
        }
        db.close()
    }

    private companion object {
        const val HOLD_MS = 15_000L
    }
}
