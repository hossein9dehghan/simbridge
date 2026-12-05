import CryptoKit
import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// Joins the link, the store and the notifications. One for the whole life of the app, also when iOS starts it in
/// the background for Bluetooth. The screens use it through `AppModel`.
///
/// Nothing here logs: not text, numbers, codes or keys.
final class LinkController {
    struct Timing: Sendable {
        /// How long a message without an answer is offered to the phone again after a reconnect.
        var resendWindow: TimeInterval = 600
        /// After this it is shown as not confirmed.
        var confirmation: Duration = .seconds(60)
        /// How long a reply from a notification waits for the connection.
        var replyWait: Duration = .seconds(20)
        /// A link that was lost a moment ago comes back by itself: what the user asks for waits that long for it.
        var gap: Duration = .seconds(5)
        /// First pause after a failed write.
        var storeRetry: Duration = .seconds(1)
        /// After a rejected call an older phone sends no text: then it is sent from here.
        var rejectText: Duration = .seconds(10)
    }

    enum Change: Equatable {
        case thread(UUID)
        case everything
        case calls
        case contacts
    }

    enum SendOutcome: Equatable {
        case accepted, notSent
        /// No answer: the phone may have it.
        case unknown
        /// Nothing to do.
        case none
    }

    private enum Key {
        static let lastOpen = "lastOpen"
        static let callsSeen = "callsSeen"
        static let phone = "phone"
        static let identity = "identity"
        static let syncedThrough = "syncedThrough"
    }

    /// History is asked for in small pages: a record over Bluetooth is limited to 64 KiB.
    static let historyPage = 16
    private static let firstSyncPages = 12
    /// A bound against a phone that never ends; 8000 messages while away.
    private static let catchUpPages = 500

    private let link: any LinkService
    private let notifier: any Notifier
    private let makeStore: @Sendable () async throws -> MessageStore
    private let settings: () -> NotificationSettings
    private let timing: Timing
    private let now: () -> Date
    let directory = ContactDirectory()
    private(set) var sync: PhoneSync!
    private(set) var outbox: ContactOutbox!
    private(set) var simChoices: SimChoices!
    let sharing: InternetSharing
    let ringer: PhoneRinger
    let serviceCodes: ServiceCodeRunner
    let checkup: Checkup
    let soundTest: SoundTest
    let reports: ReportMaker
    let controls: PhoneControls
    private(set) var rows: PhoneRows!
    let history: ConnectionHistory
    let gate: PullGate
    let files: FileTransfers
    private(set) var mms: MMSSync!
    let media: MMSMedia
    private(set) var scheduled: ScheduledTexts!
    let blocks: BlockList
    private(set) var mirror: MirroredNotifications!
    let leftBehind: LeftBehindWatch
    private(set) var backup: Backup!

    private(set) var status = LinkStatus()
    private(set) var phone = PhoneSnapshot()
    private(set) var store: MessageStore?
    /// The messages cannot be opened, although this iPhone is unlocked.
    private(set) var isStoreBroken = false { didSet { if oldValue != isStoreBroken { onStatus() } } }
    /// The saved pairing cannot be used (Keychain or Secure Enclave).
    private(set) var isPairingBroken = false { didSet { if oldValue != isPairingBroken { onStatus() } } }

    var onStatus: () -> Void = {}
    var onPhone: () -> Void = {}
    var onChange: (Change) -> Void = { _ in }
    /// Calls are handled there, before and without the store.
    weak var calls: CallCenter? {
        didSet {
            calls?.isBlocked = { [weak self] in self?.blocks.blocksCall(from: $0) ?? false }
            calls?.onLive = { [weak self] isLive in
                self?.files.callsChanged(isLive: isLive)
                if !isLive { self?.media.tryAgain() }
            }
        }
    }
    /// A message turned out not to be sent while the app is open.
    var onSendFailed: () -> Void = {}
    var contactName: (String) -> String? = { _ in nil }
    /// The conversation the user is looking at.
    var readingThread: UUID?
    var isForeground = false

    private var tasks: [Task<Void, Never>] = []
    private var openTask: Task<MessageStore, Never>?
    private let ingestQueue: AsyncStream<(Int, LinkMessage)>
    private let ingestContinuation: AsyncStream<(Int, LinkMessage)>.Continuation
    /// Grows when everything is erased; what was queued before is dropped.
    private var generation = 0
    /// Messages wait while it is not yet known whether the new phone is the old one.
    private var isPairing = false
    private var inFlight: Set<UUID> = []
    private var isCatchingUp = false
    private var loadingOlder: Set<UUID> = []
    private var battery = LowBatteryAlert()

    init(
        link: any LinkService, notifier: any Notifier, settings: @escaping () -> NotificationSettings,
        timing: Timing = Timing(), now: @escaping () -> Date = { .now }, history: ConnectionHistory = ConnectionHistory(file: nil),
        disk: FileDisk = .temporary, inbox: ShareInbox = ShareInbox(directory: nil), pictures: PictureStore = .temporary, blocksFile: URL? = nil, defaults: UserDefaults = .standard,
        familiar: any FamiliarNetwork = NoFamiliarNetwork(), leftBehindHold: Duration = .seconds(25),
        fileTiming: FileTransfers.Timing = .init(), pullTiming: PullGate.Timing = .init(), rowTiming: PhoneRows.Timing = .init(), makeStore: @escaping @Sendable () async throws -> MessageStore
    ) {
        self.link = link
        self.notifier = notifier
        self.settings = settings
        self.timing = timing
        self.now = now
        self.history = history
        self.makeStore = makeStore
        leftBehind = LeftBehindWatch(notifier: notifier, network: familiar, defaults: defaults, settings: { LeftBehindSettings(defaults) }, now: now, hold: leftBehindHold)
        sharing = InternetSharing(link: link)
        ringer = PhoneRinger(link: link, now: now)
        serviceCodes = ServiceCodeRunner(link: link)
        checkup = Checkup(link: link)
        soundTest = SoundTest(link: link)
        reports = ReportMaker(link: link)
        controls = PhoneControls(link: link)
        gate = PullGate(link: link, timing: pullTiming)
        files = FileTransfers(link: link, gate: gate, disk: disk, inbox: inbox, timing: fileTiming, now: now)
        blocks = BlockList(link: link, file: blocksFile, now: now)
        media = MMSMedia(gate: gate, pictures: pictures, pause: fileTiming.retry)
        (ingestQueue, ingestContinuation) = AsyncStream.makeStream()
        sync = PhoneSync(link: link, now: now) { [weak self] in await self?.openedStore() }
        mirror = MirroredNotifications(link: link, gate: gate, notifier: notifier, settings: settings, defaults: defaults) { [weak self] in await self?.openedStore() }
        mirror.isForeground = { [weak self] in self?.isForeground ?? false }
        scheduled = ScheduledTexts(link: link, now: now) { [weak self] in await self?.openedStore() }
        scheduled.onSent = { [weak self] in self?.changed($0) }
        scheduled.patience = { [weak self] in await self?.waitOutGap() }
        mms = MMSSync(link: link, store: { [weak self] in await self?.openedStore() }, apply: { [weak self] in await self?.applied($0) })
        mms.asides = { [weak self] in await self?.asides($0) ?? [] }
        rows = PhoneRows(link: link, timing: rowTiming) { [weak self] in await self?.openedStore() }
        rows.onRemoved = { [weak self] in await self?.removed($0, $1, $2) }
        rows.onRead = { [weak self] in await self?.readThere($0, $1) }
        rows.isConnected = { [weak self] in self?.status.transport != nil }
        sync.onCalls = { [weak self] in self?.callsChanged($0) }
        sync.onContacts = { [weak self] in Task { await self?.loadContacts() } }
        sync.onAccess = { [weak self] in self?.onStatus() }
        simChoices = SimChoices { [weak self] in await self?.openedStore() }
        backup = Backup(now: now) { [weak self] in await self?.openedStore() }
        backup.onRestored = { [weak self] in
            self?.onChange(.everything)
            self?.onChange(.calls)
            self?.updateBadge()
            await self?.catchUp()
        }
        outbox = ContactOutbox(link: link) { [weak self] in await self?.openedStore() }
        outbox.onConflict = { [weak self] in Task { await self?.sync.refreshContacts() } }
        outbox.isConnected = { [weak self] in self?.status.transport != nil }
        let patience: () async -> Void = { [weak self] in await self?.waitOutGap() }
        sharing.patience = patience
        ringer.patience = patience
        checkup.patience = patience
        controls.patience = patience
        rows.patience = patience
        files.onOffered = { [weak self] _ in self?.fileOffered() }
        files.onArrived = { [weak self] in self?.fileArrived($0) }
        files.onSettled = { [weak self] id in Task { await self?.notifier.clear(identifier: NotificationBuilder.fileIdentifier(id)) } }
        sync.seenUntil = { [weak self] in await self?.callsSeenUntil() ?? .distantPast }
    }

    // MARK: - Launch

    /// - Parameter isFreshInstall: Forget keys that an earlier installation left in the Keychain.
    ///   `installed` runs once that is done.
    func launch(isFreshInstall: Bool = false, installed: @escaping () -> Void = {}) {
        guard tasks.isEmpty else { return }
        tasks = [
            Task { [weak self, link] in
                for await status in await link.statusUpdates() { self?.statusChanged(status) }
            },
            Task { [weak self, link] in
                for await message in link.messages { self?.route(message) }
            },
            Task { [history, link] in
                for await event in link.history { await history.add(.init(event)) }
            },
            Task { [weak self, ingestQueue] in
                for await (generation, message) in ingestQueue {
                    await BackgroundTime.run("store") { await self?.ingest(message, generation) }
                }
            },
            Task { [weak self] in
                guard let store = await self?.openedStore() else { return }
                await self?.loadPhone(from: store)
                await self?.loadContacts()
                await self?.simChoices.load()
                await self?.outbox.load()
                await self?.files.load()
                await self?.scheduled.load()
                self?.onChange(.everything)
            },
            Task { [weak self] in
                if isFreshInstall, (try? await self?.link.unpair()) != nil { installed() }
                await self?.startLink()
            },
        ]
    }

    private func startLink() async {
        do {
            try await link.start()
            isPairingBroken = false
        } catch {
            isPairingBroken = true
        }
    }

    /// The store, as soon as it can be opened. Before the first unlock after a restart that has to wait.
    func openedStore() async -> MessageStore {
        if let store { return store }
        if openTask == nil {
            openTask = Task { [makeStore] in
                while true {
                    if let opened = try? await makeStore() {
                        store = opened
                        isStoreBroken = false
                        return opened
                    }
                    isStoreBroken = isForeground
                    try? await Task.sleep(for: .seconds(2))
                }
            }
        }
        return await openTask!.value
    }

    private func loadPhone(from store: MessageStore) async {
        guard phone.updatedAt == nil, let data = try? await store.value(Key.phone),
              let saved = try? JSONDecoder().decode(PhoneSnapshot.self, from: data), phone == PhoneSnapshot() else { return }
        phone = saved
        onPhone()
    }

    func setForeground(_ foreground: Bool) async {
        if foreground != isForeground { await history.add(foreground ? .foreground : .background) }
        if foreground != isForeground { await rememberOpen() }
        isForeground = foreground
        calls?.isForeground = foreground
        holdWhileConnecting()
        leftBehind.look()
        await link.setForeground(foreground)
        if foreground { await files.drainInbox() }
        if foreground, status.transport != nil { await catchUp() }
    }

    func setMode(_ mode: ConnectionMode) async {
        await history.add(.mode(mode.rawValue))
        await link.setMode(mode)
    }

    /// The app runs for some reason that is not Bluetooth: a session may have died without a word meanwhile.
    func verify() async {
        leftBehind.look()
        await BackgroundTime.run("verify") { await link.verify() }
    }

    /// iOS runs the app for a moment in the background.
    func backgroundRefresh() async {
        let isConnected = await link.refresh(within: BackgroundRefresh.time)
        leftBehind.look()
        await history.add(.refresh(connected: isConnected))
        await files.drainInbox()
        if isConnected { await catchUp() }
    }

    private var connectingTask: Task<Void, Never>?

    /// In the background iOS gives about 10 s for a Bluetooth event. A handshake that takes longer must not be left half done on
    /// an open connection, where no event would ever come again: its own limit of 10 s has to be reached.
    private func holdWhileConnecting() {
        guard !isForeground, status.phase == .connecting else {
            connectingTask?.cancel()
            connectingTask = nil
            return
        }
        guard connectingTask == nil else { return }
        connectingTask = Task { await BackgroundTime.run("connect") { try? await Task.sleep(for: .seconds(20)) } }
    }

    func reconnect() async {
        if isPairingBroken { await startLink() }
        await link.retryNow()
    }

    // MARK: - Status

    private func statusChanged(_ new: LinkStatus) {
        let old = status
        status = new
        if new.transport != nil || new.isPaired == false { lostAt = nil } else if old.transport != nil { lostAt = .now }
        calls?.linkChanged(new)
        leftBehind.changed(new)
        if new.transport == nil { gate.closed() }
        files.isPaired = new.isPaired ?? files.isPaired
        holdWhileConnecting()
        onStatus()
        if new.isPaired == false { forgetSynced() }
        startSync()
        if new.transport != nil, old.transport == nil, !new.isPairing {
            Task { await BackgroundTime.run("sync") { await self.connected() } }
        }
    }

    private var lostAt: ContinuousClock.Instant?

    /// Returns when the link is back, or is gone for longer than a gap.
    func waitOutGap() async {
        while let lostAt, ContinuousClock.now < lostAt + timing.gap { try? await Task.sleep(for: .milliseconds(50)) }
    }

    /// On every new active session, once it is known whose phone it is.
    private func startSync() {
        guard let session = status.activeSession, !status.isPairing, !isPairing, status.isPaired == true else { return }
        sync.opened(session)
        if let (session, transport) = status.fileSession, session != fileSession {
            fileSession = session
            gate.opened(session, transport)
            files.connected(session)
            media.tryAgain()
        }
        guard session != askedSession else { return }
        askedSession = session
        if session != fileSession { files.listen(on: session) }
        sharing.connected()
        ringer.connected()
        serviceCodes.connected()
        checkup.connected()
        controls.connected()
        rows.connected()
        mms.opened(session)
        scheduled.connected()
        blocks.connected()
        mirror.connected()
    }

    private var askedSession: UInt64?
    private var fileSession: UInt64?

    /// The pairing is over, whoever ended it: the phone's people and calls go. Messages stay until another phone is paired.
    private func forgetSynced() {
        sync.reset()
        sharing.reset()
        ringer.reset()
        serviceCodes.reset()
        checkup.reset()
        soundTest.reset()
        controls.reset()
        rows.reset()
        files.reset()
        mms.reset()
        scheduled.reset()
        blocks.reset()
        mirror.reset()
        outbox.unpaired()
        guard !isForgetting else { return }
        isForgetting = true
        Task {
            let store = await openedStore()
            // Meanwhile it may have been paired again.
            if status.isPaired == false { try? await store.eraseSynced() }
            isForgetting = false
            await loadContacts()
            onChange(.calls)
            updateBadge()
        }
    }

    private var isForgetting = false

    private func connected() async {
        await askElsewhere()
        await resendInterrupted()
        outbox.connected()
        await catchUp()
    }

    // MARK: - Messages from the phone

    private func route(_ message: LinkMessage) {
        switch message.envelope.payload {
        case .callState(let state):
            calls?.receive(state, session: message.session)
        case .callSnapshot(let snapshot):
            calls?.receive(snapshot, session: message.session)
        case .simList(let list):
            phone.apply(list)
            phoneChanged()
        case .deviceStatus(let status):
            phone.apply(status)
            phoneChanged()
            if battery.update(battery: phone.battery, isCharging: phone.isCharging), settings().alertsLowBattery, let percent = phone.battery {
                Task { await notifier.post(NotificationBuilder.lowBattery(percent)) }
            }
        case .sharingState(let state):
            sharing.receive(state, session: message.session)
        case .ringState(let state):
            ringer.receive(state, session: message.session)
        case .ussdState(let state):
            serviceCodes.receive(state)
        case .checkupReport(let report):
            checkup.receive(report, session: message.session)
        case .controlState(let state):
            controls.receive(state, session: message.session)
        case .phoneAccess(let access):
            rows.receive(access, session: message.session)
        case .rowsState(let state):
            rows.receive(state)
        case .fileOffer(let offer):
            files.receive(offer)
        case .fileState(let state):
            files.receive(state)
        case .mirrorChange(let change):
            mirror.receive(change, session: message.session)
        case .blockState(let state):
            blocks.receive(state, session: message.session)
        case .scheduledList(let list):
            scheduled.receive(list, session: message.session)
        case .filePull(let pull):
            Task { await files.answer(pull, message) }
        case .elsewhere(let news):
            let generation = generation
            Task { await elsewhere(news, generation) }
        case .smsReceived, .smsStatus, .callLogPage, .contactsPage, .mmsPage:
            ingestContinuation.yield((generation, message))
        default:
            // Nothing this version understands. Never left without an answer: the phone would end the session over it.
            if let refuse = message.refuse { Task { await refuse(.unsupported) } }
        }
    }

    private func phoneChanged() {
        phone.updatedAt = now()
        onPhone()
        onChange(.everything)
        let snapshot = phone, generation = generation
        Task {
            let store = await openedStore()
            guard generation == self.generation, !isPairing else { return }
            await save(snapshot, in: store)
        }
    }

    private func save(_ snapshot: PhoneSnapshot, in store: MessageStore) async {
        guard let data = try? JSONEncoder().encode(snapshot) else { return }
        try? await store.setValue(data, Key.phone)
    }

    /// Stores an event, then acknowledges it. A failed write is tried again for as long as it takes: without an
    /// acknowledgement the phone keeps the message too.
    private func ingest(_ message: LinkMessage, _ generation: Int) async {
        let store = await openedStore()
        while isPairing { try? await Task.sleep(for: .milliseconds(50)) }
        var pause = timing.storeRetry
        while generation == self.generation {
            do {
                switch message.envelope.payload {
                case .smsReceived(let received): try await ingest(received, in: store)
                case .smsStatus(let status): try await ingest(status, in: store)
                case .callLogPage(let page): try await sync.ingest(page)
                case .mmsPage(let page):
                    if !directory.isLoaded { await loadContacts() }
                    try await mms.ingest(page, reading: isForeground ? readingThread : nil)
                case .contactsPage(let page):
                    if try await !sync.ingest(page) {
                        await message.refuse?(.unsupported)
                        return
                    }
                default: break
                }
                await message.acknowledge?()
                if let kind = Self.rowKind(of: message.envelope.payload) { rows.arrived(kind) }
                return
            } catch {
                try? await Task.sleep(for: pause)
                pause = min(pause * 2, .seconds(30))
            }
        }
    }

    /// What a new row of the phone is, for reading and deleting on both phones.
    private static func rowKind(of payload: SBEnvelope.OneOf_Payload?) -> RowKind? {
        switch payload {
        case .smsReceived: .sms
        case .smsStatus(let status): status.messageID > 0 ? .sms : nil
        case .mmsPage: .mms
        case .callLogPage: .call
        default: nil
        }
    }

    private func ingest(_ received: SBSmsReceived, in store: MessageStore) async throws {
        // Started in the background a moment ago: the name belongs into the notification.
        if !directory.isLoaded { await loadContacts() }
        let sms = PhoneSMS(received.message)
        switch try await store.receive(sms, reading: isForeground ? readingThread : nil, isAside: await isAside(sms.address)) {
        case .announce(let notice):
            changed(notice.threadID)
            let isMuted = try await store.isMuted(notice.threadID)
            if !isMuted, let content = NotificationBuilder.incoming(notice, name: contactName(notice.address), settings: settings()) {
                await notifier.post(quieted(content, notice.subscriptionID))
            }
            try await store.markAnnounced(notice.messageID)
        case .known(let thread):
            if let thread { changed(thread) }
        }
        // The user is looking at it.
        if isForeground, let reading = readingThread, try await store.findThread(sms.address) == reading { await rows.seen(reading, through: try await store.readBound(reading)) }
    }

    // MARK: - Other devices of the same phone (several.md)

    /// From now on this session hears what the user does on the other devices.
    private func askElsewhere() async {
        var envelope = SBEnvelope()
        envelope.elsewhereRequest = SBElsewhereRequest()
        do {
            _ = try await link.request(envelope)
            rows.relays = true
        } catch LinkError.remote(.unsupported) {
            // An older phone: read here stays here unless it may mark it read there.
            rows.relays = false
        } catch {}
    }

    /// A text sent there is here at once; a conversation read there is read here, with its notifications. Needs no Ack.
    private func elsewhere(_ news: SBElsewhere, _ generation: Int) async {
        let store = await openedStore()
        guard generation == self.generation, !isPairing else { return }
        if news.hasSent, let result = try? await store.receive(PhoneSMS(news.sent), reading: nil), case .known(let thread) = result, let thread { changed(thread) }
        if news.hasRead {
            let read = news.read
            let sms = read.hasSms ? RowRef(id: Int(read.sms.id), dateMs: Int(read.sms.dateMs)) : nil
            let mms = read.hasMms ? RowRef(id: Int(read.mms.id), dateMs: Int(read.mms.dateMs)) : nil
            guard let ids = try? await store.unread(inPhoneThread: Int(read.threadID), sms: sms, mms: mms), !ids.isEmpty,
                  let threads = try? await store.markRead(messages: ids) else { return }
            await readThere(ids, threads)
        }
    }

    // MARK: - Blocking

    /// Whether its messages are put aside. A rule for many numbers hides no conversation in which the user has written.
    func isAside(_ address: String, thread: UUID? = nil) async -> Bool {
        guard let rule = blocks.messageRule(for: address) else { return false }
        guard rule.kind == .prefix else { return true }
        let store = await openedStore()
        guard let id = if let thread { thread } else { (try? await store.findThread(address)).flatMap({ $0 }) } else { return true }
        return ((try? await store.hasOutgoing(id)) ?? false) == false
    }

    private func asides(_ senders: Set<String>) async -> Set<String> {
        var asides: Set<String> = []
        for sender in senders where await isAside(sender) { asides.insert(sender) }
        return asides
    }

    private func applied(_ result: MessageStore.MMSResult) async {
        for thread in result.changed { onChange(.thread(thread)) }
        if !result.changed.isEmpty { updateBadge() }
        for notice in result.notices {
            let isMuted = (try? await openedStore().isMuted(notice.threadID)) ?? false
            if !isMuted, let content = NotificationBuilder.incoming(notice, name: contactName(notice.address), settings: settings()) {
                await notifier.post(quieted(content, notice.subscriptionID))
            }
            try? await openedStore().markAnnounced(notice.messageID)
        }
    }

    /// The text of an MMS that came cut.
    func loadWholeText(_ message: UUID, _ content: MMSContent) async {
        guard let part = content.parts.first(where: \.isText), let text = await media.text(part, content.key(part)) else { return }
        try? await openedStore().setText(text, ofMMS: message)
        onChange(.everything)
    }

    private func ingest(_ report: SBSmsStatus, in store: MessageStore) async throws {
        let status: MessageStatus
        switch report.state {
        case .queued: status = .sending
        case .sent: status = .sent
        case .delivered: status = .delivered
        case .failed: status = .failed
        default: return
        }
        // One that was scheduled becomes a message with its first report.
        if scheduled.texts.contains(where: { $0.id == report.clientMessageID }) { await scheduled.becomeMessage(report.clientMessageID) }
        guard let thread = try await store.applyStatus(clientID: report.clientMessageID, phoneID: Int(report.messageID), status: status) else { return }
        changed(thread)
        if status == .failed { await sendFailed(clientID: report.clientMessageID, isUnconfirmed: false) }
    }

    /// As a Focus wishes it.
    private func quieted(_ content: NotificationContent, _ subscriptionID: Int) -> NotificationContent {
        settings().focus.apply(content, sim: phone.slot(for: subscriptionID))
    }

    private func changed(_ thread: UUID) {
        onChange(.thread(thread))
        updateBadge()
    }

    func updateBadge() {
        guard let store else { return }
        Task {
            if let messages = try? await store.unreadCount(), let calls = try? await store.newMissedCount() { await notifier.setBadge(messages + calls) }
        }
    }

    // MARK: - Files

    private func fileOffered() {
        let waiting = files.waiting
        guard let newest = waiting.first else { return }
        Task { await notifier.post(NotificationBuilder.fileOffered(newest.id, count: waiting.count)) }
    }

    private func fileArrived(_ transfer: FileTransfer) {
        guard !isForeground else { return }
        Task { await notifier.post(NotificationBuilder.fileArrived(transfer, settings: settings())) }
    }

    // MARK: - Calls and contacts

    private func loadContacts() async {
        let store = await openedStore()
        guard let contacts = try? await store.contacts(), let photos = try? await store.photoKeys() else { return }
        directory.load(contacts, photos: photos)
        outbox.arrived { [directory] draft in
            let there = directory.contact(androidKey: draft.lookupKey)
            if let star = draft.star { return there?.isFavorite == star }
            if let edit = draft.edit { return there?.android.map { $0.version != edit.version } ?? true }
            return draft.numbers.allSatisfy { number in
                directory.contact(forNumber: number.number).map { $0.androidKey != nil && $0.phones.contains { AddressMatcher.same($0.number, number.number) } } == true
            }
        }
        onChange(.contacts)
    }

    /// The iPhone's contacts. They stay in memory.
    func load(book contacts: [BookContact]) {
        if directory.load(book: contacts) { onChange(.contacts) }
    }

    private func date(_ key: String) async -> Date {
        let data = try? await openedStore().value(key)
        return data.flatMap { $0 }.flatMap { Double(String(decoding: $0, as: UTF8.self)) }.map(Date.init(timeIntervalSince1970:)) ?? .distantPast
    }

    private func setDate(_ date: Date, _ key: String) async {
        try? await openedStore().setValue(Data(String(date.timeIntervalSince1970).utf8), key)
    }

    private func rememberOpen() async { await setDate(now(), Key.lastOpen) }
    private func callsSeenUntil() async -> Date { await date(Key.callsSeen) }

    /// The user looks at the list of calls.
    func markCallsSeen() async {
        await setDate(now(), Key.callsSeen)
        let store = await openedStore()
        if (try? await store.markCallsSeen()) == true { onChange(.calls) }
        updateBadge()
        await notifier.clear(thread: NotificationBuilder.callsThread)
    }

    private func callsChanged(_ result: MessageStore.CallResult) {
        onChange(.calls)
        updateBadge()
        let blocked = result.newMissed.filter { blocks.blocksCall(from: $0.address) }
        if !blocked.isEmpty {
            Task {
                try? await openedStore().markCallsSeen(blocked.map(\.id))
                onChange(.calls)
                updateBadge()
            }
        }
        let missed = result.newMissed.filter { call in !blocked.contains { $0.id == call.id } }
        guard !missed.isEmpty else { return }
        Task { await announce(missed) }
    }

    /// sync.md: newer than a day, and newer than the last time the app was open. Several at once are one notification.
    private func announce(_ missed: [CallSnapshot]) async {
        guard !isForeground else { return }
        let lastOpen = await date(Key.lastOpen)
        let due = missed.filter { $0.date > lastOpen && now().timeIntervalSince($0.date) < 24 * 3600 }
        if !directory.isLoaded { await loadContacts() }
        let names = due.map { directory.contact(forNumber: $0.address)?.name }
        // Those of a SIM that a Focus holds back are no reason for a sound, but they are counted.
        let allowed = due.filter { settings().focus.allows(phone.slot(for: $0.subscriptionID)) }
        if let content = NotificationBuilder.missed(Array(zip(due, names)), settings: settings()) {
            await notifier.post(allowed.isEmpty ? quieted(content, due.first?.subscriptionID ?? 0) : content)
        }
    }

    // MARK: - Reading and deleting on both phones

    private func readThere(_ messages: [UUID], _ threads: Set<UUID>) async {
        for thread in threads { onChange(.thread(thread)) }
        updateBadge()
        for message in messages { await notifier.clear(identifier: NotificationBuilder.identifier(message)) }
    }

    private func removed(_ kind: RowKind, _ ids: [UUID], _ removal: RowRemoval) async {
        if kind == .call {
            onChange(.calls)
        } else {
            media.forget(removal.pictures)
            for thread in removal.threads { onChange(.thread(thread)) }
        }
        updateBadge()
        for id in ids { await notifier.clear(identifier: kind == .call ? NotificationBuilder.missedIdentifier(id) : NotificationBuilder.identifier(id)) }
    }

    /// On both phones. The kind matters only for what the phone never had.
    func deleteThread(everywhere thread: UUID) async -> PhoneRows.Outcome {
        let store = await openedStore()
        guard let found = try? await store.deletions(ofThread: thread) else { return .failed }
        guard !found.there.isEmpty else {
            await deleteThread(thread)
            return .done
        }
        let outcome = await rows.delete(found.there, here: found.here, kind: .sms)
        if outcome == .done {
            try? await store.setMuted(false, thread)
            changed(thread)
            await notifier.clear(thread: thread.uuidString)
        }
        return outcome
    }

    func delete(messages ids: [UUID], everywhere: Bool) async -> PhoneRows.Outcome {
        let store = await openedStore()
        guard everywhere else {
            guard let removal = try? await store.remove(messages: ids) else { return .failed }
            await removed(.sms, ids, removal)
            return .done
        }
        guard let found = try? await store.deletions(of: ids) else { return .failed }
        return await rows.delete(found.there, here: found.here, kind: .sms)
    }

    /// Nil: all of them.
    func delete(calls ids: [UUID]?, everywhere: Bool) async -> PhoneRows.Outcome {
        let store = await openedStore()
        guard let found = if let ids { try? await store.deletions(ofCalls: ids) } else { try? await store.deletionOfAllCalls() } else { return .failed }
        guard everywhere else {
            await removeCalls(found.there.flatMap(\.locals) + found.here)
            return .done
        }
        return await rows.delete(found.there, here: found.here, kind: .call)
    }

    func setMuted(_ isMuted: Bool, _ thread: UUID) async {
        try? await openedStore().setMuted(isMuted, thread)
        changed(thread)
        if isMuted { await notifier.clear(thread: thread.uuidString) }
    }

    func removeCalls(_ ids: [UUID]) async {
        try? await openedStore().removeCalls(ids)
        onChange(.calls)
        updateBadge()
    }

    // MARK: - Sending

    /// Stores the message and hands it to the phone.
    @discardableResult
    func send(_ text: String, in thread: UUID, subscriptionID: Int) async -> SendOutcome {
        let store = await openedStore()
        guard let added = try? await store.addOutgoing(text, in: thread, subscriptionID: subscriptionID, now: now()) else { return .notSent }
        changed(thread)
        return await transmit(added)
    }

    @discardableResult
    func retry(_ id: UUID) async -> SendOutcome {
        let store = await openedStore()
        if let copy = try? await store.copyForRetry(id, now: now()) {
            onChange(.everything)
            return await transmit(copy)
        }
        return await transmit(id)
    }

    /// Rejects a ringing call and lets the phone send a text to its caller (calls.md). The text is in the conversation like any other.
    @discardableResult
    func reject(_ call: UUID, with text: String) async -> Bool {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, let calls, let ringing = calls.calls.first(where: { $0.id == call }), calls.canRejectWithText(ringing) else { return false }
        let store = await openedStore()
        guard let thread = try? await store.openThread(ringing.number),
              let id = try? await store.addOutgoing(text, in: thread, subscriptionID: ringing.subscriptionID, now: now()),
              inFlight.insert(id).inserted, let job = try? await store.beginAttempt(id, now: now()) else { return false }
        changed(thread)
        let isAsked = calls.reject(call, message: text, clientID: job.clientID) { [weak self] outcome in
            Task { await BackgroundTime.run("reject") { await self?.rejected(id, job, outcome) } }
        }
        if !isAsked { await rejected(id, job, .notRejected) }
        return isAsked
    }

    private func rejected(_ id: UUID, _ job: OutgoingJob, _ outcome: CallCenter.RejectOutcome) async {
        switch outcome {
        case .notRejected:
            inFlight.remove(id)
            await fail(id, clientID: job.clientID, isUnconfirmed: false)
        case .unknown:
            inFlight.remove(id)
            expectConfirmation(of: id, clientID: job.clientID)
        case .rejected:
            try? await Task.sleep(for: timing.rejectText)
            let isTold = (try? await openedStore().isAccepted(id)) ?? true
            inFlight.remove(id)
            // The phone knows nothing of texts with a rejection. It sends each id once, so this is safe.
            if !isTold { _ = await transmit(id) }
        }
    }

    private func transmit(_ id: UUID) async -> SendOutcome {
        guard inFlight.insert(id).inserted else { return .none }
        defer { inFlight.remove(id) }
        let store = await openedStore()
        guard let job = try? await store.beginAttempt(id, now: now()) else { return .none }
        changed(job.threadID)
        return await BackgroundTime.run("send") {
            var envelope = SBEnvelope()
            envelope.sendSms.address = job.address
            envelope.sendSms.body = job.text
            envelope.sendSms.subscriptionID = Int32(clamping: job.subscriptionID)
            envelope.sendSms.clientMessageID = job.clientID
            await waitOutGap()
            do {
                _ = try await link.request(envelope)
                try? await store.markAccepted(id, clientID: job.clientID)
                return .accepted
            } catch {
                switch Self.outcome(of: error) {
                case .unknown:
                    expectConfirmation(of: id, clientID: job.clientID)
                    return .unknown
                default:
                    await fail(id, clientID: job.clientID, isUnconfirmed: false)
                    return .notSent
                }
            }
        }
    }

    /// Whether the phone may have acted on a request that threw.
    static func outcome(of error: any Error) -> SendOutcome {
        switch error as? LinkError {
        case .connectionLost, .timedOut, nil: .unknown
        // Refused before anything was sent, or not handed over at all.
        default: .notSent
        }
    }

    private func expectConfirmation(of id: UUID, clientID: String) {
        Task { [timing] in
            try? await Task.sleep(for: timing.confirmation)
            guard !inFlight.contains(id) else { return }
            await fail(id, clientID: clientID, isUnconfirmed: true)
        }
    }

    private func fail(_ id: UUID, clientID: String, isUnconfirmed: Bool) async {
        let store = await openedStore()
        guard let thread = try? await store.markFailed(id, clientID: clientID, isUnconfirmed: isUnconfirmed) else { return }
        changed(thread)
        await sendFailed(clientID: clientID, isUnconfirmed: isUnconfirmed)
    }

    /// A vibration when the user is looking, otherwise a notification.
    private func sendFailed(clientID: String, isUnconfirmed: Bool) async {
        let store = await openedStore()
        guard let found = try? await store.outgoing(clientID: clientID) else { return }
        if isForeground, readingThread == found.threadID {
            onSendFailed()
        } else if settings().notifiesMessages {
            await notifier.post(NotificationBuilder.notSent(
                messageID: found.messageID, threadID: found.threadID, address: found.address,
                name: contactName(found.address), isUnconfirmed: isUnconfirmed, settings: settings()
            ))
        }
    }

    /// Offers messages without an answer again, with the same id: the phone sends each id at most once.
    private func resendInterrupted() async {
        let store = await openedStore()
        for message in (try? await store.interrupted()) ?? [] where !inFlight.contains(message.id) {
            if now().timeIntervalSince(message.attemptedAt) > timing.resendWindow {
                await fail(message.id, clientID: message.clientID, isUnconfirmed: true)
            } else {
                _ = await transmit(message.id)
            }
        }
    }

    /// An answer typed into a notification. The app may have been started for it just now.
    func reply(_ text: String, in thread: UUID) async {
        Task { await verify() }
        await markRead(thread)
        let deadline = ContinuousClock.now + timing.replyWait
        while status.transport == nil, ContinuousClock.now < deadline {
            try? await Task.sleep(for: .milliseconds(100))
        }
        let store = await openedStore()
        let snapshot = try? await store.thread(id: thread)
        await send(text, in: thread, subscriptionID: snapshot.flatMap { wantedSubscription(for: $0.address) } ?? snapshot?.lastSubscriptionID ?? 0)
    }

    /// The user's wish for this person, as long as that SIM is in the phone.
    func wantedSubscription(for address: String) -> Int? {
        simChoices.subscription(for: address).flatMap { phone.slot(for: $0) == nil ? nil : $0 }
    }

    // MARK: - History

    /// The newest messages, until what was synced before. The first time only a part; conversations load more.
    func catchUp() async {
        guard !isCatchingUp, status.transport != nil, !isPairing else { return }
        isCatchingUp = true
        defer { isCatchingUp = false }
        let store = await openedStore()
        let generation = generation
        let syncedThrough = (try? await store.value(Key.syncedThrough)).flatMap { $0 }.flatMap { Int(String(decoding: $0, as: UTF8.self)) }
        var before = 0, newest = 0
        do {
            for _ in 0..<(syncedThrough == nil ? Self.firstSyncPages : Self.catchUpPages) {
                let page = try await historyPage(thread: 0, beforeMs: before)
                guard generation == self.generation else { return }
                let messages = page.messages.map(PhoneSMS.init)
                let result = try await store.addHistory(messages)
                if !result.changedThreads.isEmpty { onChange(.everything) }
                if result.added > 0 { rows.arrived(.sms) }
                guard let oldest = messages.map(\.dateMs).min(), before == 0 || oldest < before else { break }
                newest = max(newest, messages.map(\.dateMs).max() ?? 0)
                before = oldest
                if !page.hasMore_p || oldest <= syncedThrough ?? 0 { break }
            }
            try await store.setValue(Data(String(max(newest, syncedThrough ?? 0)).utf8), Key.syncedThrough)
        } catch {
            // The next connection continues.
        }
    }

    /// Older messages of one conversation from the phone. True if there may be more.
    func loadOlder(_ thread: UUID) async -> Bool {
        guard status.transport != nil, loadingOlder.insert(thread).inserted else { return true }
        defer { loadingOlder.remove(thread) }
        let store = await openedStore()
        do {
            guard let position = try await store.historyPosition(thread) else { return false }
            let page = try await historyPage(thread: position.phoneThreadID, beforeMs: position.beforeMs)
            let result = try await store.addHistory(page.messages.map(PhoneSMS.init))
            let hasMore = page.hasMore_p && result.added > 0
            if !hasMore { try await store.markComplete(thread) }
            if !result.changedThreads.isEmpty { onChange(.thread(thread)) }
            return hasMore
        } catch {
            return true
        }
    }

    private func historyPage(thread: Int, beforeMs: Int) async throws -> SBSmsHistoryPage {
        var envelope = SBEnvelope()
        envelope.smsHistoryRequest.threadID = Int64(thread)
        envelope.smsHistoryRequest.beforeDateMs = UInt64(max(beforeMs, 0))
        envelope.smsHistoryRequest.limit = UInt32(Self.historyPage)
        guard case .smsHistoryPage(let page) = try await link.request(envelope).payload else { throw LinkError.remote(.unsupported) }
        return page
    }

    // MARK: - Conversations

    /// - Parameter isSeen: The user has looked at it or said so: then it is read on the Android phone too, where that is allowed.
    func markRead(_ thread: UUID, isSeen: Bool = true) async {
        let store = await openedStore()
        // Before: what comes meanwhile was not seen.
        let bound = isSeen ? (try? await store.readBound(thread)).flatMap { $0 } : nil
        if (try? await store.markRead(thread)) == true { changed(thread) }
        await notifier.clear(thread: thread.uuidString)
        await rows.seen(thread, through: bound)
    }

    func markUnread(_ thread: UUID) async {
        try? await openedStore().markUnread(thread, isWish: true)
        changed(thread)
    }

    func setPinned(_ isPinned: Bool, _ thread: UUID) async {
        try? await openedStore().setPinned(isPinned, thread)
        changed(thread)
    }

    func deleteThread(_ thread: UUID) async {
        if let pictures = try? await openedStore().deleteThread(thread) { media.forget(pictures) }
        changed(thread)
        await notifier.clear(thread: thread.uuidString)
    }

    // MARK: - Pairing

    func pair(with code: String) async throws(PairingProblem) {
        isPairing = true
        defer { isPairing = false }
        let offer = try? PairingOffer(url: code)
        // What an earlier phone told about itself.
        phone = PhoneSnapshot()
        do {
            try await link.start()
            try await link.pair(with: code)
            isPairingBroken = false
        } catch {
            let problem = PairingProblem(error, status: status)
            // Only the phone decides whether a code is too old, and it does not say why it refuses. This clock may be
            // wrong, so it explains a failure and never prevents an attempt.
            if problem == .noAnswer, let expiry = offer?.expiry, TimeInterval(expiry) <= now().timeIntervalSince1970 { throw .expired }
            throw problem
        }
        await adoptPhone(offer)
        // The connection was made while pairing; now its messages may be stored.
        isPairing = false
        onPhone()
        startSync()
        await save(phone, in: openedStore())
        Task { await connected() }
    }

    func cancelPairing() async { await link.cancelPairing() }

    /// Messages of another phone do not belong with the new one's.
    private func adoptPhone(_ offer: PairingOffer?) async {
        guard let offer else { return }
        let identity = Self.identity(of: offer)
        let store = await openedStore()
        for _ in 0..<5 {
            do {
                if try await store.value(Key.identity) != identity {
                    try await store.eraseAll()
                    media.reset()
                    await simChoices.load()
                    await outbox.keep()
                    await notifier.clearAll()
                    onChange(.everything)
                }
                return try await store.setValue(identity, Key.identity)
            } catch {
                try? await Task.sleep(for: timing.storeRetry)
            }
        }
    }

    /// A digest, so that neither the key nor the device id is stored again.
    private static func identity(of offer: PairingOffer) -> Data {
        Data(SHA256.hash(data: offer.responderStaticKey + offer.deviceID))
    }

    /// Forgets the phone and the messages here. The messages stay on the phone.
    func unpair() async throws {
        try await link.unpair()
        await history.clear()
        calls?.reset()
        sync.reset()
        rows.reset()
        files.reset()
        mms.reset()
        media.reset()
        scheduled.reset()
        blocks.reset()
        mirror.reset()
        generation += 1
        phone = PhoneSnapshot()
        battery = LowBatteryAlert()
        onPhone()
        let store = await openedStore()
        try await store.eraseAll()
        await simChoices.load()
        await outbox.keep()
        await loadContacts()
        onChange(.everything)
        await notifier.clearAll()
        await startLink()
    }
}
