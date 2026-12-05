package dev.simbridge.ui.screenshots

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.backup.Backup
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.sync.Checkup
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.FileTransfers
import dev.simbridge.remote.sync.InternetSharing
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.PhoneRinger
import dev.simbridge.remote.sync.ServiceCode
import dev.simbridge.remote.sync.ServiceCodeRunner
import dev.simbridge.ui.remote.BackupWork
import dev.simbridge.ui.remote.CodePage
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.store.CallKind
import dev.simbridge.remote.store.CallRow
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactEmail
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.store.Conversation
import dev.simbridge.remote.store.Directory
import dev.simbridge.remote.store.Message
import dev.simbridge.remote.store.MessageStatus
import dev.simbridge.remote.store.MmsAttachment
import dev.simbridge.remote.store.MmsContent
import dev.simbridge.remote.store.MmsKind
import dev.simbridge.remote.sync.Access
import dev.simbridge.remote.sync.BlockList
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.MmsMedia
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.ScheduledText
import dev.simbridge.remote.sync.ScheduledTexts
import dev.simbridge.remote.view.ConversationWindow
import dev.simbridge.remote.view.Found
import dev.simbridge.remote.call.CallsState
import dev.simbridge.ui.remote.CallBanner
import dev.simbridge.ui.remote.CallDetailScreen
import dev.simbridge.ui.remote.CallNeed
import dev.simbridge.ui.remote.Green
import dev.simbridge.ui.remote.CallWays
import dev.simbridge.ui.remote.CallsScreen
import dev.simbridge.ui.remote.ConnectionLine
import dev.simbridge.ui.remote.ContactEditorScreen
import dev.simbridge.ui.remote.ContactScreen
import dev.simbridge.ui.remote.ContactWays
import dev.simbridge.ui.remote.ContactsScreen
import dev.simbridge.ui.remote.ConversationScreen
import dev.simbridge.ui.remote.ConversationWays
import dev.simbridge.ui.remote.Deleting
import dev.simbridge.ui.remote.Deletion
import dev.simbridge.ui.remote.KeypadScreen
import dev.simbridge.ui.remote.LaterChoices
import dev.simbridge.ui.remote.LaterPicker
import dev.simbridge.ui.remote.LocalLine
import dev.simbridge.ui.remote.LocalPhotos
import dev.simbridge.ui.remote.MessagesScreen
import dev.simbridge.ui.remote.NewMessageScreen
import dev.simbridge.ui.remote.PhoneActions
import dev.simbridge.ui.remote.PhotoSource
import dev.simbridge.ui.remote.Place
import dev.simbridge.ui.remote.Question
import dev.simbridge.ui.remote.QuestionDialog
import dev.simbridge.ui.remote.RemoteApp
import dev.simbridge.ui.remote.RemoteFacts
import dev.simbridge.ui.remote.RemotePages
import dev.simbridge.ui.remote.RemoteSettings
import dev.simbridge.ui.remote.RemoteTheme
import dev.simbridge.ui.remote.RemoteUi
import dev.simbridge.ui.remote.SettingsScope
import dev.simbridge.ui.remote.SettingsScreen
import dev.simbridge.ui.remote.Tab
import dev.simbridge.ui.remote.notify.NoticeSettings
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.CoroutineScope
import java.time.ZoneId
import java.time.ZonedDateTime

/** The second phone with invented people. The numbers are of ranges for fiction, or nobody's. */
internal object RemoteSamples {
    private val NOW = ZonedDateTime.of(2026, 11, 26, 17, 40, 0, 0, ZoneId.systemDefault()).toInstant().toEpochMilli()
    private const val MINUTE = 60_000L
    private const val HOUR = 60 * MINUTE
    private const val DAY = 24 * HOUR

    private val phone = SimPhone(SoftwareKeyAgreement.generate().publicKey, ByteArray(16), "k", true, NOW - 40 * DAY, name = "My Android")
    private val info = PhoneSnapshot(
        sims = listOf(PhoneSnapshot.Sim(10, 0, "Nimbus", "Nimbus", "", 0), PhoneSnapshot.Sim(20, 1, "Aurora", "Aurora", "", 0)), defaultSms = 10, defaultVoice = 10, battery = 71,
        signals = mapOf(10 to PhoneSnapshot.Signal(3, "LTE"), 20 to PhoneSnapshot.Signal(4, "5G")), updatedAtMs = NOW,
    )

    private fun contact(key: String, name: String, vararg numbers: Pair<String, String>, starred: Boolean = false, photo: Boolean = false, mail: String? = null) = Contact(
        key, name, numbers.mapIndexed { i, (kind, number) -> ContactNumber(number, label = kind, row = i + 1L, kind = kind) }, listOfNotNull(mail?.let { ContactEmail(it, "work", 9, "work") }), starred, "v1", photo,
    )

    private val contacts = listOf(
        contact("maya", "Maya Chen", "mobile" to "+15550100123", "work" to "+15550100777", starred = true, photo = true, mail = "maya@example.com"),
        contact("maryam", "مریم احمدی", "mobile" to "+989125550132", starred = true),
        contact("daniel", "Daniel Okafor", "mobile" to "+447700900123"),
        contact("reza", "دکتر رضا کریمی", "work" to "+982155550146", "mobile" to "+989125550199"),
        contact("zoe", "Zoë Adams", "home" to "+447700900456"),
        contact("amir", "امیر", "mobile" to "+989125550111"),
        contact("pharmacy", "24h Pharmacy", "main" to "+15550100999"),
    )
    private val directory = Directory(contacts)

    private fun conversation(
        id: Long, address: String, text: String, agoMs: Long, unread: Int = 0, out: Boolean = false, status: MessageStatus = MessageStatus.DELIVERED, pinned: Boolean = false, muted: Boolean = false, sim: Int = 10,
        members: List<String> = emptyList(), mms: MmsKind? = null,
    ) = Conversation(id, address, id, NOW - agoMs, text, out, status, sim, true, unread, pinned, muted, complete = true, members = members, lastMms = mms)

    private val conversations = listOf(
        conversation(1, "+989125550132", "باشه، فردا ساعت هشت جلوی ایستگاه می‌بینمت.", 4 * MINUTE, unread = 2, pinned = true, sim = 20),
        conversation(2, "+15550100123", "On my way, ten minutes", 12 * MINUTE, out = true, pinned = true),
        conversation(3, "Harbor Bank", "482913 is your Harbor Bank verification code. It expires in 10 minutes.", 25 * MINUTE, unread = 1),
        conversation(4, "", "Who brings the tickets?", 2 * HOUR, members = listOf("+15550100123", "+447700900123", "+447700900456")),
        conversation(5, "+447700900123", "See you on Friday then!", 5 * HOUR, out = true, status = MessageStatus.FAILED),
        conversation(6, "+989125550111", "", DAY, mms = MmsKind.PICTURES, sim = 20),
        conversation(7, "+447700900789", "Your parcel is at the neighbour’s.", 3 * DAY, muted = true),
        conversation(8, "+982155550146", "نوبت شما ثبت شد.", 12 * DAY),
        conversation(9, "+447700900456", "", 13 * DAY, out = true),
    )

    private fun call(id: Long, address: String, kind: CallKind, agoMs: Long, seconds: Int = 0, sim: Int = 10, new: Boolean = false) = CallRow(id, address, NOW - agoMs, seconds, kind, sim, new)

    private val calls = listOf(
        call(1, "+989125550132", CallKind.MISSED, 20 * MINUTE, new = true, sim = 20), call(2, "+989125550132", CallKind.MISSED, 24 * MINUTE, new = true, sim = 20),
        call(3, "+15550100123", CallKind.OUTGOING, 3 * HOUR, 340), call(4, "+447700900789", CallKind.INCOMING, 5 * HOUR, 45), call(5, "", CallKind.REJECTED, DAY + HOUR),
        call(6, "+982155550146", CallKind.OUTGOING, 2 * DAY, 4000, sim = 20), call(7, "+447700900123", CallKind.INCOMING, 9 * DAY, 8),
    )

    private val scheduled = listOf(
        ScheduledText("a", 1, "+989125550132", "تولدت مبارک!", 20, NOW + 14 * HOUR, ScheduledText.State.WAITING),
        ScheduledText("b", 5, "+447700900123", "Happy new year!", 10, NOW + 35 * DAY, ScheduledText.State.WAITING),
        ScheduledText("c", 2, "+15550100123", "Good luck for the exam", 10, NOW - DAY, ScheduledText.State.MISSED),
    )

    val facts = RemoteFacts(
        RemoteUi(RemoteState(RemoteState.Phase.CONNECTED, phone.id, 1, TransportKind.TCP), listOf(phone), info, allowed = true, on = true),
        loaded = true, conversations = conversations, calls = calls, directory = directory, unread = 3, missed = 2, scheduled = scheduled, drafts = mapOf(9L to "Are you coming to"),
        rows = RowSync.State(RowSync.Allowed.ON, RowSync.Allowed.ON, contacts = true), callAccess = Access.ALLOWED, contactAccess = Access.ALLOWED, region = "GB", fixedNow = NOW,
        blocks = BlockList.State(listOf(Rule(Rule.Kind.NUMBER, "+447700900555", calls = true, messages = true), Rule(Rule.Kind.PREFIX, "+3906", calls = true, messages = false), Rule(Rule.Kind.SENDER, "PROMO", calls = false, messages = true), Rule(Rule.Kind.WITHHELD, "", calls = true, messages = false))),
    )
    private val away = facts.copy(away = true, link = facts.link.copy(state = RemoteState(RemoteState.Phase.SEARCHING, phone.id)))
    private val bluetoothOff = facts.copy(away = true, link = facts.link.copy(state = RemoteState(RemoteState.Phase.SEARCHING, phone.id, bluetooth = BlePower.OFF)))
    private val empty = RemoteFacts(facts.link.copy(info = PhoneSnapshot()), loaded = true, fixedNow = NOW, exempt = false, noticesAllowed = false)

    // ------------------------------------------------------------ the SIM phone itself (N-53.9)

    private val controls = PhoneControls.State(
        PhoneControls.Access.ALLOWED,
        mapOf(
            PhoneControls.Control.AIRPLANE_MODE to PhoneControls.Item(value = 0), PhoneControls.Control.MOBILE_DATA to PhoneControls.Item(value = 1),
            PhoneControls.Control.DATA_ROAMING to PhoneControls.Item(value = 0), PhoneControls.Control.WIFI to PhoneControls.Item(PhoneControls.Reason.NEEDS_BLUETOOTH, value = 1),
            PhoneControls.Control.REFRESH_NETWORK to PhoneControls.Item(), PhoneControls.Control.DATA_SIM to PhoneControls.Item(value = 10),
            PhoneControls.Control.NETWORK_MODE_1 to PhoneControls.Item(value = 4, options = listOf(5, 4, 3, 2)), PhoneControls.Control.DO_NOT_DISTURB to PhoneControls.Item(value = 0),
            PhoneControls.Control.SOUND_MODE to PhoneControls.Item(value = 2), PhoneControls.Control.RING_VOLUME to PhoneControls.Item(value = 5, most = 7),
            PhoneControls.Control.FLASHLIGHT to PhoneControls.Item(value = 0), PhoneControls.Control.BATTERY_SAVER to PhoneControls.Item(PhoneControls.Reason.CHARGING, value = 0),
            PhoneControls.Control.SCREEN to PhoneControls.Item(), PhoneControls.Control.MEDIA to PhoneControls.Item(value = 1), PhoneControls.Control.RESTART to PhoneControls.Item(),
        ),
        wishes = mapOf(PhoneControls.Control.MOBILE_DATA to 0),
    )
    private val airplane = controls.copy(items = controls.items + (PhoneControls.Control.AIRPLANE_MODE to PhoneControls.Item(value = 1, undoInS = 45)), wishes = emptyMap())
    private val sharing = InternetSharing.State(
        InternetSharing.Hotspot(
            InternetSharing.Phase.ON, name = "My Android", password = "river-stone-42", devices = 1, internet = InternetSharing.Internet.MOBILE, endsInS = 3600,
            bluetooth = InternetSharing.Bluetooth(InternetSharing.Phase.OFF, name = "My Android"), vpn = InternetSharing.Vpn(InternetSharing.Vpn.Phase.NO_VPN, "http://192.168.43.1:8080/proxy.pac", null),
        ),
    )
    private val checkup = Checkup.State(
        Checkup.Report(
            listOf(
                Checkup.Item(dev.simbridge.protocol.v1.CheckupItem.Check.LINK, Checkup.Severity.OK, dev.simbridge.protocol.v1.CheckupItem.Reason.REASON_UNSPECIFIED, 0),
                Checkup.Item(dev.simbridge.protocol.v1.CheckupItem.Check.BATTERY, Checkup.Severity.WARNING, dev.simbridge.protocol.v1.CheckupItem.Reason.MAY_SLEEP, 0),
                Checkup.Item(dev.simbridge.protocol.v1.CheckupItem.Check.HELPER_KEY, Checkup.Severity.WARNING, dev.simbridge.protocol.v1.CheckupItem.Reason.EXPIRES_SOON, 6),
                Checkup.Item(dev.simbridge.protocol.v1.CheckupItem.Check.PERMISSION_SMS, Checkup.Severity.OK, dev.simbridge.protocol.v1.CheckupItem.Reason.REASON_UNSPECIFIED, 0),
                Checkup.Item(dev.simbridge.protocol.v1.CheckupItem.Check.CHECK_UNSPECIFIED, Checkup.Severity.NOTE, dev.simbridge.protocol.v1.CheckupItem.Reason.REASON_UNSPECIFIED, 0),
            ),
            "samsung SM-S921B", "15", "1.0 (12)",
        ),
    )
    private fun transfer(id: String, incoming: Boolean, name: String, size: Long, state: FileTransfer.State, received: Long = 0, failure: FileTransfer.Failure? = null) =
        FileTransfer(id, incoming, name, "image/jpeg", size, "", state, failure, received, NOW - HOUR, NOW - MINUTE)
    private val files = FileTransfers.State(
        listOf(
            transfer("1", true, "Scan of the contract.pdf", 2_400_000, FileTransfer.State.ASKING),
            transfer("2", false, "IMG_2041.jpg", 3_100_000, FileTransfer.State.RUNNING, 1_200_000),
            transfer("3", true, "عکس تولد.jpg", 900_000, FileTransfer.State.DONE, 900_000),
            transfer("4", false, "Video.mp4", 80_000_000, FileTransfer.State.REFUSED),
        ),
    )
    private val mirror = MirroredNotifications.State(
        true, MirroredNotifications.PhoneState.ON, 2,
        listOf(
            MirroredNotifications.Item("a", "x", "Harbor Bank", "Payment", "You paid £12.40 at the bakery", NOW - 5 * MINUTE, false),
            MirroredNotifications.Item("b", "y", "Chat", "", "", NOW - 20 * MINUTE, true),
        ),
        mapOf("Chat" to MirroredNotifications.AppChoice.LIST_ONLY),
    )
    private val phoneFacts get() = facts.copy(controls = controls, sharing = sharing, checkup = checkup, files = files, mirror = mirror, ringer = PhoneRinger.State(ringing = true, endsAtMs = NOW + 42_000))

    private var ids = 0L
    private fun message(text: String, agoMs: Long, out: Boolean = false, status: MessageStatus = MessageStatus.DELIVERED, sim: Int = 10, unconfirmed: Boolean = false, mms: MmsContent? = null) =
        (++ids).let { Message(it, 1, NOW - agoMs, it, text, out, status, unconfirmed, sim, false, mms) }

    private val english = listOf(
        message("Hi! Are we still on for tomorrow?", DAY + 3 * HOUR),
        message("Yes! The address is on example.com/place, or call +44 7700 900123 when you are there.", DAY + 3 * HOUR - MINUTE, out = true),
        message("Perfect", DAY + 3 * HOUR - 2 * MINUTE),
        message("I bring the cake", DAY + 3 * HOUR - 2 * MINUTE + 10),
        message("Your code: 482913", 2 * HOUR, sim = 20),
        message("", HOUR, mms = MmsContent(1, 1, "+15550100123", "The view", false, false, listOf(MmsAttachment(1, "image/jpeg", 900_000, "view.jpg", true), MmsAttachment(2, "application/pdf", 120_000, "Tickets for the evening.pdf", false)))),
        message("", 50 * MINUTE, mms = MmsContent(2, 1, "+15550100123", "", false, true, emptyList())),
        message("Wow", 40 * MINUTE, out = true),
        message("On my way, ten minutes", 12 * MINUTE, out = true, status = MessageStatus.SENT),
        message("Nearly there", 5 * MINUTE, out = true, status = MessageStatus.FAILED),
        message("Really", 4 * MINUTE, out = true, status = MessageStatus.FAILED, unconfirmed = true),
        message("Two minutes!", MINUTE, out = true, status = MessageStatus.SENDING),
    )
    private val persian = listOf(
        message("سلام، فردا میای؟", DAY + HOUR, sim = 20),
        message("آره، ساعت چند؟ شماره‌ی من ۰۹۱۲۵۵۵۰۱۹۹ است.", DAY + HOUR - MINUTE, out = true, sim = 20),
        message("رمز پویا: ۴۸۲۹۱۳\nمبلغ: ۱٬۲۵۰٬۰۰۰ ریال\nاین رمز را به هیچ‌کس ندهید.", 2 * HOUR, sim = 20),
        message("ok, see you at 8", HOUR, out = true, sim = 20),
        message("باشه، فردا ساعت هشت جلوی ایستگاه می‌بینمت. اگر دیر رسیدم خودت برو داخل و صندلی کنار پنجره را بگیر.", 4 * MINUTE, sim = 20),
    )
    private val group = listOf("+15550100123" to "Who brings the tickets?", "+447700900123" to "I have them", "+447700900456" to "Great, see you all").mapIndexed { i, (from, text) ->
        message(text, (3L - i) * HOUR / 2, mms = MmsContent(10L + i, 1, from, "", false, false, emptyList()))
    }

    private fun window(id: Long, messages: List<Message>) = ConversationWindow.State(true, conversations.first { it.id == id }, messages)

    private val actions = object : PhoneActions {
        override suspend fun search(query: String): List<Found> = listOf(Found(conversations[1]), Found(conversations[0], persian.last()), Found(conversations[6], message("Your parcel is at the neighbour’s.", 3 * DAY)))
        override fun window(scope: CoroutineScope, thread: Long, wanted: Long?): ConversationWindow? = null
    }
    private val talk = object : ConversationWays {}
    private val callWays = object : CallWays {}
    private val contactWays = object : ContactWays {}

    private val photos = object : PhotoSource {
        override suspend fun contact(key: String) = picture(Color(0xFF8A8A8A))
        override suspend fun thumbnail(content: MmsContent, part: MmsAttachment) = picture(Color(0xFFB0B0B0))
    }

    private fun picture(color: Color): ImageBitmap = ImageBitmap(240, 180).also { image ->
        Canvas(image).apply {
            drawRect(0f, 0f, 240f, 180f, Paint().apply { this.color = color })
            drawCircle(androidx.compose.ui.geometry.Offset(170f, 60f), 26f, Paint().apply { this.color = Color.White })
            drawRect(0f, 120f, 240f, 180f, Paint().apply { this.color = Color(0xFF444444) })
        }
    }

    private fun themed(facts: RemoteFacts = this.facts, content: @Composable () -> Unit): @Composable () -> Unit = {
        RemoteTheme(Sim.colors.dark, moreContrast = false, still = true) {
            androidx.compose.runtime.CompositionLocalProvider(LocalPhotos provides photos, LocalLine provides { ConnectionLine(facts) {} }) { Box(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) { content() } }
        }
    }

    private fun app(facts: RemoteFacts = this.facts, tab: Tab = Tab.MESSAGES, vararg places: Place): @Composable () -> Unit = {
        RemoteTheme(Sim.colors.dark, moreContrast = false, still = true) { RemoteApp(facts, actions, photos, start = RemotePages(tab, mapOf(tab to places.toList()))) }
    }

    private fun setting(route: String, facts: RemoteFacts = this.facts) = themed(facts) { RemoteSettings.entries.first { it.route == route }.page(SettingsScope(facts, actions, {}, {}, {})) }
    private fun question(question: Question, facts: RemoteFacts = this.facts): @Composable () -> Unit = themed(facts) { QuestionDialog(question, facts, actions) {} }

    /** As RemoteActivity puts the call bar above the app while a call is here. */
    private fun withCall(calls: CallsState, content: @Composable () -> Unit): @Composable () -> Unit = {
        RemoteTheme(Sim.colors.dark, moreContrast = false, still = true) {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.background(Green).windowInsetsPadding(WindowInsets.statusBars)) { CallBanner(calls, CallSamples.BAR_NOW) {} }
                Box(Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars)) { content() }
            }
        }
    }

    private val rejectTexts = listOf("Can’t talk now. I’ll call you back.", "در جلسه هستم، بعداً زنگ می‌زنم.")
    private val callSetup = facts.copy(callNeeds = listOf(CallNeed.MICROPHONE, CallNeed.FULL_SCREEN), rejectTexts = rejectTexts)

    /** In every language, mode and size. */
    val main: Map<String, @Composable () -> Unit> = linkedMapOf(
        "r-callbar-messages" to withCall(CallSamples.barTalking) { RemoteApp(facts, actions, photos, start = RemotePages(Tab.MESSAGES, emptyMap())) },
        "r-callbar-ringing" to withCall(CallSamples.barRinging) { RemoteApp(facts, actions, photos, start = RemotePages(Tab.CONTACTS, emptyMap())) },
        "r-callbar-conversation" to withCall(CallSamples.barTalking) { themed { ConversationScreen(facts, window(1, persian), actions, talk) }() },
        "r-calls-settings" to setting(RemoteSettings.CALLS, callSetup),
        "r-messages" to app(),
        "r-conversation" to themed { ConversationScreen(facts, window(2, english), actions, talk) },
        "r-conversation-fa" to themed { ConversationScreen(facts, window(1, persian), actions, talk) },
        "r-new" to themed { NewMessageScreen(facts, false, {}, startQuery = "") {} },
        "r-calls" to app(tab = Tab.CALLS),
        "r-call" to themed { CallDetailScreen(1, facts, actions, callWays) {} },
        "r-contacts" to app(tab = Tab.CONTACTS),
        "r-contact" to themed { ContactScreen(contacts[0], contacts[0].numbers[0].number, facts, actions, contactWays) {} },
        "r-contact-edit" to themed { ContactEditorScreen(contacts[0], null, facts, actions) {} },
        "r-keypad" to app(tab = Tab.KEYPAD),
        "r-keypad-matches" to themed { KeypadScreen(facts, actions, "0912", {}, {}) },
        "r-settings" to app(tab = Tab.SETTINGS),
        "r-connection" to setting(RemoteSettings.CONNECTION),
        "r-notices" to setting(RemoteSettings.NOTICES),
        "r-privacy" to setting("privacy"),
        "r-scheduled" to setting("scheduled"),
        "r-blocked" to setting("blocked"),
    )

    /** In one mode of each language. */
    val states: Map<String, @Composable () -> Unit> = linkedMapOf(
        "r-messages-away" to app(away),
        "r-messages-bluetooth" to app(bluetoothOff),
        "r-messages-empty" to app(empty),
        "r-messages-loading" to app(empty.copy(loaded = false)),
        "r-messages-search" to themed { MessagesScreen(facts, actions, null, { _, _ -> }, {}, {}, {}, startQuery = "ma") },
        "r-messages-chosen" to themed { MessagesScreen(facts, actions, null, { _, _ -> }, {}, {}, {}, startChosen = setOf(1, 3)) },
        "r-conversation-chosen" to themed { ConversationScreen(facts, window(2, english), actions, talk, startChosen = english.takeLast(3).map { it.id }.toSet()) },
        "r-conversation-group" to themed { ConversationScreen(facts, window(4, group), actions, talk) },
        "r-conversation-bank" to themed { ConversationScreen(facts, window(3, listOf(message("482913 is your Harbor Bank verification code. It expires in 10 minutes.", 25 * MINUTE))), actions, talk) },
        "r-conversation-first" to themed { ConversationScreen(facts, ConversationWindow.State(true, conversations[4].copy(hasMessages = false), emptyList()), actions, talk) },
        "r-conversation-typing" to themed { ConversationScreen(facts, window(5, english.take(3)), actions, talk, startText = "A long text. ".repeat(16)) },
        "r-conversation-away" to themed(away) {
            ConversationScreen(away.copy(deleting = Deleting(messages = setOf(english[3].id)), fetches = mapOf("1-1-2" to MmsMedia.Fetch.NeedsWifi)), window(2, english), actions, talk)
        },
        "r-later" to themed { LaterChoices(facts, null, {}) {} },
        "r-later-problem" to themed { LaterChoices(facts.copy(inexact = true), ScheduledTexts.Problem.NOT_CONNECTED, {}) {} },
        "r-later-day" to themed { LaterPicker(NOW, {}) {} },
        "r-new-typed" to themed { NewMessageScreen(facts, false, {}, startQuery = "0770090") {} },
        "r-forward" to themed { NewMessageScreen(facts, true, {}, startQuery = "ma") {} },
        "r-calls-missed" to themed { CallsScreen(facts, actions, callWays, startMissed = true) },
        "r-calls-chosen" to themed { CallsScreen(facts, actions, callWays, startChosen = setOf(1, 4)) },
        "r-calls-denied" to app(empty.copy(callAccess = Access.DENIED), Tab.CALLS),
        "r-contacts-search" to themed { ContactsScreen(facts, actions, contactWays, startQuery = "ma") },
        "r-contacts-saving" to themed {
            ContactsScreen(
                facts.copy(saving = listOf(ContactDraft("a", ContactDraft.New("Nina", listOf(ContactNumber("+15550100555")))), ContactDraft("b", ContactDraft.Edit("maya", "v1", "Maya C.", listOf(ContactNumber("+15550100123")), emptyList()), ContactDraft.State.CONFLICT))),
                actions, contactWays,
            )
        },
        "r-contact-number" to themed { ContactScreen(null, "+447700900789", facts, actions, contactWays) {} },
        "r-contact-new" to themed { ContactEditorScreen(null, "+447700900789", away, actions) {} },
        "r-keypad-typed" to themed { KeypadScreen(facts, actions, "07700900789", {}, {}) },
        "r-keypad-code" to themed { KeypadScreen(facts, actions, "*100#", {}, {}) },
        "r-keypad-emergency" to question(Question.Emergency),
        "r-calls-later" to question(Question.CallsLater),
        "r-delete-both" to question(Question.Delete(Deletion.Messages(listOf(1, 2))), facts.copy(deleteThere = true)),
        "r-delete-here" to question(Question.Delete(Deletion.Conversations(listOf(1))), facts.copy(rows = RowSync.State(RowSync.Allowed.OFF, RowSync.Allowed.OFF))),
        "r-block" to question(Question.Block(listOf("+447700900789"))),
        "r-notices-denied" to setting(RemoteSettings.NOTICES, empty.copy(notices = NoticeSettings(content = NoticeSettings.Content.NEVER))),
        "r-sleep" to setting("sleep", empty),
        "r-both" to setting("both", facts.copy(rows = RowSync.State(RowSync.Allowed.ON, RowSync.Allowed.NOT_YET, contacts = false))),
        "r-about" to setting("about"),
        "r-phone-controls" to setting(RemoteSettings.CONTROLS, phoneFacts),
        "r-phone-controls-undo" to setting(RemoteSettings.CONTROLS, phoneFacts.copy(controls = airplane)),
        "r-phone-controls-off" to setting(RemoteSettings.CONTROLS, phoneFacts.copy(controls = PhoneControls.State(PhoneControls.Access.SWITCHED_OFF))),
        "r-phone-airplane" to app(phoneFacts.copy(controls = airplane)),
        "r-phone-sharing" to setting(RemoteSettings.SHARING, phoneFacts),
        "r-phone-files" to setting(RemoteSettings.FILES, phoneFacts),
        "r-phone-ring" to setting(RemoteSettings.RING, phoneFacts),
        "r-phone-checkup" to setting(RemoteSettings.CHECKUP, phoneFacts),
        "r-phone-mirror" to setting(RemoteSettings.MIRROR, phoneFacts),
        "r-phone-backup" to setting(RemoteSettings.BACKUP, phoneFacts.copy(backup = BackupWork(found = Backup.Found(NOW - 3 * DAY, Backup.Counts(12, 1204, 340), samePhone = false)))),
        "r-phone-code" to themed { CodePage("*140#", ServiceCode.kind("*140#"), null, true, {}, {}) },
        "r-phone-code-forward" to themed { CodePage("**21*09125550132#", ServiceCode.kind("**21*09125550132#"), null, true, {}, {}) },
        "r-phone-code-answer" to themed {
            CodePage("*140#", ServiceCode.Kind.Ask, ServiceCodeRunner.Run("r", "*140#", 0, ServiceCodeRunner.Phase.Answered("Your balance is 12,500 Toman.\n1. Packages\n2. Charge")), true, {}, {})
        },
        "r-phone-delete-here" to question(Question.Delete(Deletion.Messages(listOf(1, 2))), facts.copy(deleteThere = false)),
        "r-calls-settings-ready" to setting(RemoteSettings.CALLS, facts.copy(rejectTexts = rejectTexts + "I’m driving. A text is better.")),
        "r-calls-settings-no-telecom" to setting(RemoteSettings.CALLS, facts.copy(callNeeds = listOf(CallNeed.NOTIFICATIONS), hasTelecom = false)),
        "r-blocked-conflict" to setting("blocked", facts.copy(aside = listOf(conversation(20, "PROMO", "50% off today only", 2 * DAY)), blocks = facts.blocks.copy(onPhone = false))),
    )

    /** Beside each other. */
    val wide: Map<String, @Composable () -> Unit> = linkedMapOf(
        "r-wide-messages" to app(),
        "r-wide-calls" to app(facts, Tab.CALLS, Place(Place.CALL, "1")),
        "r-wide-contacts" to app(facts, Tab.CONTACTS, Place(Place.CONTACT, "maya")),
        "r-wide-settings" to app(facts, Tab.SETTINGS, Place(Place.SETTING, RemoteSettings.NOTICES)),
        "r-wide-keypad" to app(facts, Tab.KEYPAD),
    )
}
