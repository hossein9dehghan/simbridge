import SimBridgeLink
import SimBridgeProtocol
import SwiftUI

enum AppTab: Hashable {
    case messages, calls, contacts, keypad, settings
}

/// A call on the Android phone. Ringing is presented by CallKit.
struct ActiveCall: Identifiable, Hashable {
    enum Phase: Hashable { case ringing, dialing, connected, held, ending }

    var id = UUID()
    var contact: Contact?
    /// Empty when withheld.
    var number: String
    var sim: SimSlot?
    var phase = Phase.dialing
    var connectedAt: Date?
    var isMuted = false
    var isLinkLost = false
    var audio = CallAudioState.none
    /// Where the sound of this iPhone goes while there is some.
    var soundRoute: Transport?
    /// How good that way is, and why the sound is there.
    var soundWay: SoundWay?
    /// The user lets Wi-Fi be used.
    var isWifiAllowed = true
    var outputs = SoundOutputs.none
    var isSpeaker: Bool { outputs.current == .speaker }
    /// The microphone was refused, not just not asked for.
    var isMicrophoneDenied = false
    var endFailed = false
    /// The user goes on with it on the Android phone.
    var isOnPhone = false
    /// Another paired device has it (several.md).
    var isElsewhere = false
    var isMoving = false
    /// It may be taken to this iPhone.
    var canTake = false
    var hold = CallCenter.Hold.unknown
    /// It can be put on hold, or taken back, now.
    var canHold = false
    /// Asked for, and the phone has not done it yet.
    var isSwitching = false
    /// Of one that waits: the other one can be put on hold for it.
    var canAnswerHolding = false

    var displayName: String { contact?.name ?? (number.isEmpty ? String(localized: "Unknown") : number) }
}

/// What the screens show and do. The data comes from `LinkController`; the views only talk to this type.
@Observable
final class AppModel {
    /// As the screens show it: a gap shorter than `gapTime` is not shown. The logic goes by `controller.status`.
    private(set) var connection: ConnectionState = .connecting
    /// The app was opened, or the link was lost, only a moment ago: nobody is told yet that there is no connection.
    private(set) var isSettling = false
    private var toldSoundProblem: SoundProblem?
    /// Why calls have no sound here, as far as the connected phone says.
    var soundProblem: SoundProblem? { connection.isUsable ? toldSoundProblem : nil }
    private(set) var transport: Transport = .bluetooth
    private(set) var device: DeviceStatus = .unknown
    /// The conversations that are loaded; `loadMoreThreads()` adds to them.
    private(set) var threads: [MessageThread] = []
    /// Conversations with blocked senders, put aside.
    private(set) var asideThreads: [MessageThread] = []
    private(set) var hasMoreThreads = false
    private(set) var unreadCount = 0
    /// The list has not been read yet.
    private(set) var isLoading = true
    private(set) var isStoreBroken = false
    /// Local Network access for this app.
    private(set) var isWifiDenied = false
    private(set) var isBluetoothDenied = false
    /// What can be seen of why Wi-Fi does not work.
    private(set) var wifiProblem: WifiProblem?
    private(set) var isVPNOn = false
    /// The user's choice, kept.
    private(set) var connectionMode = ConnectionMode.automatic
    private(set) var notificationAccess = NotificationAccess.notAsked

    /// Onboarding covers the app until a phone is paired and the user went on.
    private(set) var showsOnboarding: Bool
    /// The phone removed the pairing, or the keys are gone: said once on the welcome screen.
    private(set) var lostPairing = false

    /// Newest first, repeats folded.
    private(set) var calls: [CallRecord] = []
    private(set) var missedCallCount = 0
    private(set) var contacts: [Contact] = [] { didSet { dialIndex = nil } }
    /// What iOS lets this app see of the iPhone's contacts.
    private(set) var bookAccess = BookAccess.notAsked
    /// Contacts that the Android phone does not have yet.
    private(set) var drafts: [ContactDraft] = []
    private(set) var sendingDraft: ContactDraft.ID?
    private(set) var callAccess = PhoneSync.Access.unknown
    private(set) var contactAccess = PhoneSync.Access.unknown
    /// What did not work as asked.
    var deleteProblem: DeleteProblem?

    var selectedTab: AppTab = .messages
    var messagesPath: [MessageThread.ID] = []
    var contactsPath: [Contact.ID] = []
    var callsPath: [CallRecord.ID] = []
    var settingsPath: [SettingsPage] = []
    /// Typed and not sent, of conversations that another one took the place of in a wide window. In memory only.
    @ObservationIgnored var unsentTexts: [MessageThread.ID: String] = [:]
    /// From the menu of a conversation, shown on its list.
    var exportRequest: MessageThread?
    /// From the menu of a conversation, asked on its list.
    var blockRequest: [String]?
    /// The call of this iPhone (CallKit shows it too).
    var activeCall: ActiveCall?
    /// The other call of this iPhone, on hold.
    private(set) var heldCall: ActiveCall?
    /// A call that rings while there is one.
    private(set) var waitingCall: ActiveCall?
    private(set) var canSwapCalls = false
    /// Rings here without CallKit.
    private(set) var ringingInApp: ActiveCall?
    /// Calls that only the Android phone handles: answered there, placed there, or given up here.
    private(set) var phoneCalls: [ActiveCall] = []
    /// The call goes on while the rest of the app is used.
    var isCallHidden = false
    var callProblem: CallCenter.Problem?
    /// A link or a shared text asks for a call.
    var dialQuestion: DialQuestion?
    var isShowingConnection = false
    /// The sheet for a new message.
    var isComposing = false
    /// The list whose search field the user wants to type in.
    var searchRequest: AppTab?

    /// The SIM used when a conversation or number has no history.
    var defaultSim: SimSlot {
        get { chosenSim ?? controller.phone.defaultSlot ?? .one }
        set {
            chosenSim = newValue
            defaults.set(newValue.rawValue, forKey: "defaultSim")
        }
    }

    /// Grows with every wish, for the screens.
    private var simWishes = 0

    /// The SIM the user wants for this person; nil: automatic.
    func wantedSim(for number: String) -> SimSlot? {
        _ = simWishes
        return controller.wantedSubscription(for: number).flatMap(controller.phone.slot(for:))
    }

    func setWantedSim(_ slot: SimSlot?, for contact: Contact) {
        controller.simChoices.set(slot.flatMap(controller.phone.subscriptionID(for:)), for: contact.phones.map(\.number))
        simWishes += 1
    }

    @ObservationIgnored let controller: LinkController
    @ObservationIgnored let callCenter: CallCenter
    @ObservationIgnored private let notifier: any Notifier
    @ObservationIgnored private let book: any ContactBook
    @ObservationIgnored private var bookTask: Task<Void, Never>?
    @ObservationIgnored private var bookWatch: Task<Void, Never>?
    @ObservationIgnored private var needsBook = false
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let graceBeforeDisconnected: Duration
    @ObservationIgnored private let gapTime: Duration
    @ObservationIgnored private var gapTask: Task<Void, Never>?
    @ObservationIgnored private var wasLinked = false
    @ObservationIgnored private var searchTask: Task<Void, Never>?
    @ObservationIgnored private var searchedInVain = false
    @ObservationIgnored private var wasPaired: Bool
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    @ObservationIgnored private var needsRefresh = false
    @ObservationIgnored private var threadLimit = AppModel.threadPage
    /// What the list was read with last.
    @ObservationIgnored private var loadedLimit = 0
    @ObservationIgnored private var conversations: [UUID: [WeakConversation]] = [:]
    @ObservationIgnored private var isSceneActive = false
    @ObservationIgnored private var visibleThread: UUID?
    private var chosenSim: SimSlot?

    static let threadPage = 60
    private static let pairedKey = "wasPaired"

    private struct WeakConversation { weak var model: ConversationModel? }

    init(controller: LinkController, calls: CallCenter, notifier: any Notifier, book: any ContactBook = NoContactBook(), defaults: UserDefaults = .standard, graceBeforeDisconnected: Duration = .seconds(15), gapTime: Duration = .seconds(5)) {
        self.controller = controller
        photos = PhotoCache { [controller, book] key in
            if key.hasPrefix(Contact.bookPrefix) { return await book.photo(String(key.dropFirst(Contact.bookPrefix.count))) }
            return try? await controller.openedStore().photo(key)
        }
        callCenter = calls
        traffic = TrafficLog(defaults: defaults)
        self.notifier = notifier
        self.book = book
        self.defaults = defaults
        self.graceBeforeDisconnected = graceBeforeDisconnected
        self.gapTime = gapTime
        // Only so that the right screen is there at once; the link corrects it.
        wasPaired = defaults.bool(forKey: Self.pairedKey)
        showsOnboarding = !wasPaired
        chosenSim = SimSlot(rawValue: defaults.integer(forKey: "defaultSim"))
        rejectTexts = RejectTexts.load(defaults)
        connectionMode = ConnectionSetting.load(defaults)
        controller.onStatus = { [weak self] in self?.statusChanged() }
        controller.onPhone = { [weak self] in self?.phoneChanged() }
        controller.onChange = { [weak self] in self?.dataChanged($0) }
        controller.onSendFailed = { Haptics.play(.error) }
        controller.contactName = { [weak self] in self?.contact(forNumber: $0)?.name }
        calls.contactName = { [weak self] in self?.contact(forNumber: $0)?.name }
        calls.onChange = { [weak self] in self?.callsChanged() }
        calls.onHandedOver = { [weak self] callID in
            self?.followed = callID
            self?.callsChanged()
        }
        calls.onProblem = { [weak self] in self?.callProblem = $0 }
        controller.files.onMoving = { [weak self] _ in self?.updateIdleTimer() }
        controller.blocks.onChange = { [weak self] in self?.refresh() }
        controller.outbox.onChange = { [weak self] in self?.draftsChanged() }
        bookAccess = book.access()
        bookWatch = Task { [weak self, changes = book.changes] in
            for await _ in changes { self?.refreshBook() }
        }
        refreshBook()
        callsChanged()
    }

    var sharing: InternetSharing { controller.sharing }
    var ringer: PhoneRinger { controller.ringer }
    var serviceCodes: ServiceCodeRunner { controller.serviceCodes }
    var checkup: Checkup { controller.checkup }
    var soundTest: SoundTest { controller.soundTest }
    var reports: ReportMaker { controller.reports }

    /// States and numbers only (`ReportFacts`).
    func makeReport() async {
        if checkup.report == nil, connection.isUsable { await checkup.ask() }
        var facts = ReportFacts()
        facts.app = AppBrand.version
        facts.build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
        facts.system = UIDevice.current.systemVersion
        (facts.systemBuild, facts.device) = SystemNames.now
        facts.phase = switch controller.status.phase {
        case .stopped: .stopped
        case .locked: .locked
        case .unpaired: .unpaired
        case .searching: .searching
        case .connecting: .connecting
        case .connected(let transport): transport == .wifi ? .wifi : .bluetooth
        }
        facts.mode = connectionMode
        facts.settings = [.notifications: notificationAccess == .allowed, .microphone: callCenter.audio.microphone == .allowed]
        facts.checkup = checkup.report?.items ?? []
        facts.test = soundTest.state
        facts.sound = SoundNumbers.shared.lines
        facts.history = await history.all()
        await reports.make(facts)
    }
    var controls: PhoneControls { controller.controls }
    /// With the numbers that the phone has for them.
    var dataSims: [(card: SimCard, subscription: Int)] {
        device.sims.compactMap { card in controller.phone.subscriptionID(for: card.slot).map { (card, $0) } }
    }
    var rows: PhoneRows { controller.rows }
    var files: FileTransfers { controller.files }
    var media: MMSMedia { controller.media }
    var scheduled: ScheduledTexts { controller.scheduled }
    var blocks: BlockList { controller.blocks }
    var mirror: MirroredNotifications { controller.mirror }
    var backup: Backup { controller.backup }
    let traffic: TrafficLog

    /// After the user's yes to this very code.
    func runServiceCode(_ code: String, sim: SimSlot, changesService: Bool) {
        let subscription = controller.phone.subscriptionID(for: sim) ?? 0
        Task { await serviceCodes.start(code, subscriptionID: subscription, changesService: changesService) }
    }
    var history: ConnectionHistory { controller.history }

    // MARK: Derived

    var pinnedThreads: [MessageThread] { threads.filter(\.isPinned) }

    func thread(_ id: MessageThread.ID) -> MessageThread? { threads.first { $0.id == id } ?? asideThreads.first { $0.id == id } }
    func contact(_ id: Contact.ID) -> Contact? {
        _ = contacts // a page about one person follows its changes
        return sampleContacts?.first { $0.id == id } ?? controller.directory.contact(id)
    }
    func call(_ id: CallRecord.ID) -> CallRecord? { calls.first { $0.id == id || $0.members.contains { $0.id == id } } }
    func sim(_ slot: SimSlot?) -> SimCard? { device.sims.first { $0.slot == slot } }

    func contact(forNumber number: String) -> Contact? {
        if let sampleContacts {
            let digits = String(Self.digits(number).drop { $0 == "0" })
            return digits.count < 5 ? nil : sampleContacts.first { $0.phones.contains { Self.digits($0.number).hasSuffix(digits) } }
        }
        return controller.directory.contact(forNumber: number)
    }

    /// Nil outside the sample mode.
    @ObservationIgnored private var sampleContacts: [Contact]?
    @ObservationIgnored let photos: PhotoCache

    @ObservationIgnored private var dialIndex: DialIndex?

    /// Whom the digits typed so far may mean.
    func dialMatches(_ typed: String) -> [DialIndex.Match] {
        let index = dialIndex ?? DialIndex(contacts)
        dialIndex = index
        return index.matches(typed)
    }

    /// The number called last, for the call button of an empty keypad.
    var lastDialed: String? { calls.first { $0.kind == .outgoing && $0.canCall }?.number }

    func recentCalls(for contact: Contact) -> [CallRecord] { calls.filter { $0.contact?.id == contact.id } }

    static func digits(_ text: String) -> String { AddressMatcher.digits(text) }

    func makeThread(_ snapshot: ThreadSnapshot) -> MessageThread {
        let sim = controller.phone.slot(for: snapshot.lastSubscriptionID)
        var last = Message(
            id: snapshot.id, text: snapshot.lastText, date: snapshot.lastDate,
            direction: snapshot.lastIsOutgoing ? .outgoing : .incoming,
            status: DeliveryStatus(snapshot.lastStatus, isUnconfirmed: false), sim: sim
        )
        last.kind = snapshot.lastKind
        var thread = MessageThread(
            id: snapshot.id, contact: snapshot.members.isEmpty ? contact(forNumber: snapshot.address) : nil, address: snapshot.address,
            lastMessage: snapshot.hasMessages ? last : nil, unreadCount: snapshot.unreadCount,
            isPinned: snapshot.isPinned, sim: sim
        )
        thread.isMuted = snapshot.isMuted
        thread.members = snapshot.members
        thread.memberNames = snapshot.members.map(personName)
        return thread
    }

    /// The contact, or the number, which stays left to right inside of other text.
    func personName(_ address: String) -> String {
        contact(forNumber: address)?.name ?? (address.contains(where: \.isLetter) ? address : BidiText.isolatedLTR(address))
    }

    func makeMessage(_ snapshot: MessageSnapshot, isInGroup: Bool = false) -> Message {
        var message = Message(
            id: snapshot.id, text: snapshot.text, date: snapshot.date,
            direction: snapshot.isOutgoing ? .outgoing : .incoming,
            status: DeliveryStatus(snapshot.status, isUnconfirmed: snapshot.isUnconfirmed),
            sim: controller.phone.slot(for: snapshot.subscriptionID), cursor: snapshot.cursor
        )
        message.mms = snapshot.mms
        if isInGroup, let sender = snapshot.mms?.sender, !sender.isEmpty { message.sender = personName(sender) }
        return message
    }

    // MARK: Updates

    private func statusChanged() {
        let status = controller.status
        if let transport = status.transport { self.transport = transport }
        isWifiDenied = status.wifi == .denied
        isBluetoothDenied = status.bluetooth == .unauthorized
        wifiProblem = status.wifiProblem
        isVPNOn = status.hasTunnel
        isStoreBroken = controller.isStoreBroken
        callAccess = controller.sync.calls
        contactAccess = controller.sync.contacts
        updatePairing(status)
        if status.transport == nil, status.phase == .searching || status.phase == .connecting {
            if searchTask == nil, !searchedInVain {
                searchTask = Task { [weak self, graceBeforeDisconnected] in
                    try? await Task.sleep(for: graceBeforeDisconnected)
                    guard !Task.isCancelled else { return }
                    self?.searchTask = nil
                    self?.searchedInVain = true
                    self?.updateConnection()
                }
            }
        } else {
            searchTask?.cancel()
            searchTask = nil
            searchedInVain = false
        }
        noteLink()
        updateConnection()
    }

    private func noteLink() {
        let isLinked = controller.status.transport != nil
        if wasLinked, !isLinked { settle() }
        wasLinked = isLinked
    }

    /// Bluetooth links drop for a second or two and come back by themselves. Also held in the background: the widgets wait too.
    private func settle() {
        guard gapTime > .zero else { return }
        gapTask?.cancel()
        if !isSettling { isSettling = true }
        gapTask = Task { [weak self, gapTime] in
            await BackgroundTime.run("gap") { try? await Task.sleep(for: gapTime) }
            guard !Task.isCancelled, let self else { return }
            isSettling = false
            updateConnection()
            callsChanged()
        }
    }

    /// Whether there is something to say about the connection.
    var needsConnectionNotice: Bool { !connection.isUsable && !(isSettling && connection.isGap) }

    private func updateConnection() {
        #if DEBUG
        if let forced = LaunchOptions.current.connection {
            connection = forced
            return
        }
        #endif
        let new = Self.connection(controller.status, mode: connectionMode, isPairingBroken: controller.isPairingBroken, searchedInVain: searchedInVain)
        if isSettling, connection.isUsable, new.isGap { return }
        if new != connection { withMotion { connection = new } }
    }

    static func connection(_ status: LinkStatus, mode: ConnectionMode, isPairingBroken: Bool, searchedInVain: Bool) -> ConnectionState {
        if status.transport != nil { return .connected }
        if isPairingBroken { return .pairingBroken }
        if !mode.allows(.ble) {
            if status.wifi == .denied { return .wifiDenied }
            if status.wifiProblem == .notOnWifi { return .notOnWifi }
            return searchedInVain ? .disconnected : .connecting
        }
        switch status.bluetooth {
        case .poweredOff: return .bluetoothOff
        case .unauthorized: return .bluetoothDenied
        default: return searchedInVain ? .disconnected : .connecting
        }
    }

    private func updatePairing(_ status: LinkStatus) {
        guard let isPaired = status.isPaired else { return }
        if wasPaired != isPaired {
            let before = wasPaired
            wasPaired = isPaired
            defaults.set(isPaired, forKey: Self.pairedKey)
            if before, !isPaired {
                lostPairing = !isUnpairing
                messagesPath = []
                unsentTexts = [:]
                isShowingConnection = false
                withMotion { showsOnboarding = true }
            } else if isPaired, !isInPairingFlow {
                // Paired before, but the hint was lost.
                showsOnboarding = false
            }
        }
    }

    private func phoneChanged() {
        device = DeviceStatus(controller.phone)
        toldSoundProblem = controller.phone.soundProblem
        #if DEBUG
        if let sample = SampleLink.device {
            device = sample
            toldSoundProblem = LaunchOptions.current.soundProblem
        }
        #endif
        announceSound()
    }

    private func dataChanged(_ change: LinkController.Change) {
        refresh()
        switch change {
        case .thread(let id):
            for conversation in conversations[id] ?? [] { conversation.model?.refresh() }
        case .everything:
            refreshCalls()
            for conversation in conversations.values.joined() { conversation.model?.refresh() }
        case .calls:
            refreshCalls()
        case .contacts:
            photos.forget()
            contacts = sampleContacts ?? controller.directory.contacts
            refreshCalls()
            callCenter.namesChanged()
            callsChanged()
            for conversation in conversations.values.joined() { conversation.model?.refresh() }
        }
    }

    private static let callLimit = 500
    @ObservationIgnored private var callTask: Task<Void, Never>?
    @ObservationIgnored private var needsCalls = false

    // MARK: The iPhone's contacts

    /// Read here, shown here, never sent. Changes during a read lead to one more read.
    func refreshBook() {
        let access = book.access()
        if access != bookAccess { bookAccess = access }
        guard bookTask == nil else { return needsBook = true }
        bookTask = Task { [weak self, book] in
            if access.isReadable {
                // Fails before the first unlock; it is read again when the app is opened or the contacts change.
                if let found = try? await book.all() { self?.controller.load(book: found) }
            } else {
                self?.controller.load(book: [])
            }
            self?.bookTask = nil
            if self?.needsBook == true {
                self?.needsBook = false
                self?.refreshBook()
            }
        }
    }

    /// iOS asks once, when the user wants it.
    func askForBook() async {
        _ = await book.request()
        refreshBook()
    }

    private static let bookOfferKey = "bookOfferRead"
    private var bookOffersRead = 0
    var showsBookOffer: Bool {
        _ = bookOffersRead
        return bookAccess == .notAsked && !defaults.bool(forKey: Self.bookOfferKey)
    }
    func dismissBookOffer() {
        defaults.set(true, forKey: Self.bookOfferKey)
        bookOffersRead += 1
    }

    // MARK: Adding contacts

    enum ContactProblem: Error, Equatable {
        /// iOS does not let this app write.
        case bookDenied
        case bookFailed
        /// Not stored here, so nothing was sent.
        case notKept
    }

    /// Nil when everything that can be done now is done. What goes to the Android phone is kept until it has it.
    func add(_ contact: NewContact, to places: Set<ContactPlace>) async -> ContactProblem? {
        var contact = contact
        contact.numbers = contact.numbers.filter { !AddressMatcher.digits($0.number).isEmpty }
        if places.contains(.iPhone) {
            if book.access() == .notAsked { _ = await book.request() }
            guard book.access().isReadable else {
                refreshBook()
                return .bookDenied
            }
            do { try await book.add(contact) } catch { return .bookFailed }
            refreshBook()
        }
        if places.contains(.android) {
            let name = contact.displayName
            let draft = ContactDraft(
                id: UUID().uuidString, name: String((name.isEmpty ? contact.numbers.first?.number ?? "" : name).prefix(ContactOutbox.maximumName)),
                numbers: contact.numbers.prefix(ContactOutbox.maximumNumbers).map(Self.clean)
            )
            guard await controller.outbox.add(draft) else { return .notKept }
        }
        return nil
    }

    /// One more number for somebody who is known.
    func add(_ number: ContactNumber, to contact: Contact, in places: Set<ContactPlace>) async -> ContactProblem? {
        if places.contains(.iPhone), let id = contact.bookID {
            guard book.access().isReadable else { return .bookDenied }
            do { try await book.add([number], to: id) } catch { return .bookFailed }
            refreshBook()
        }
        if places.contains(.android), let key = contact.androidKey {
            let draft = ContactDraft(id: UUID().uuidString, lookupKey: key, name: contact.otherName ?? contact.name, numbers: [Self.clean(number)])
            guard await controller.outbox.add(draft) else { return .notKept }
        }
        return nil
    }

    /// What the phone accepts.
    private static func clean(_ number: ContactNumber) -> ContactNumber {
        ContactNumber(
            number: String(AddressMatcher.cleaned(number.number).prefix(ContactOutbox.maximumNumber)), normalized: "",
            label: String(number.label.filter { !$0.isNewline }.prefix(ContactOutbox.maximumNumber))
        )
    }

    /// How a contact of the Android phone should be. Kept until the phone has it.
    func edit(_ key: String, version: String, name: String, numbers: [ContactNumber], emails: [ContactEmail]) async -> ContactProblem? {
        let draft = ContactDraft(id: UUID().uuidString, lookupKey: key, name: name, numbers: numbers, edit: .init(version: version, emails: emails))
        return await controller.outbox.add(draft) ? nil : .notKept
    }

    /// The user's wish, also before the phone has it.
    func isFavorite(_ contact: Contact) -> Bool {
        drafts.last { $0.star != nil && $0.lookupKey == contact.androidKey }?.star ?? contact.isFavorite
    }

    /// The Android phone knows favourites.
    var hasFavorites: Bool { sampleContacts != nil || controller.directory.hasExtras }
    var favorites: [Contact] { contacts.filter(isFavorite) }

    func setFavorite(_ isFavorite: Bool, _ contact: Contact) {
        guard let key = contact.androidKey else { return }
        Haptics.play(.selection)
        #if DEBUG
        if sampleContacts != nil { return setSampleFavorite(isFavorite, contact.id) }
        #endif
        Task { _ = await controller.outbox.add(ContactDraft(id: UUID().uuidString, lookupKey: key, name: contact.otherName ?? contact.name, numbers: [], star: isFavorite)) }
    }

    func androidContact(_ key: String) -> ContactSnapshot? { contacts.first { $0.androidKey == key }?.android }
    func refreshContacts() async { await controller.sync.refreshContacts() }

    /// Changed on both phones: one of them counts.
    func resolve(_ draft: ContactDraft, useMine: Bool) async {
        if useMine, let there = androidContact(draft.lookupKey), let edit = draft.edit {
            _ = await self.edit(draft.lookupKey, version: there.version, name: draft.name, numbers: draft.numbers, emails: edit.emails)
        }
        discardDraft(draft.id)
    }

    func retryDraft(_ id: ContactDraft.ID) { controller.outbox.retry(id) }
    func discardDraft(_ id: ContactDraft.ID) { controller.outbox.discard(id) }

    private func draftsChanged() {
        withMotion(Motion.snappy) { drafts = controller.outbox.drafts }
        sendingDraft = controller.outbox.sending
    }

    /// Reads the list of calls again; changes meanwhile lead to one more read.
    private func refreshCalls() {
        guard callTask == nil else { return needsCalls = true }
        callTask = Task { [weak self] in
            await self?.reloadCalls()
            self?.callTask = nil
            if self?.needsCalls == true {
                self?.needsCalls = false
                self?.refreshCalls()
            }
        }
    }

    private func reloadCalls() async {
        guard sampleContacts == nil, let store = controller.store,
              let snapshots = try? await store.calls(limit: Self.callLimit), let missed = try? await store.newMissedCount() else { return }
        let new = CallRecord.grouped(snapshots, contact: contact(forNumber:), sim: controller.phone.slot(for:))
        if new != calls { withMotion(Motion.snappy) { calls = new } }
        missedCallCount = missed
        if isCallsVisible, isSceneActive, missed > 0 { markCallsSeen() }
    }

    /// The list of calls is on the screen.
    @ObservationIgnored private var isCallsVisible = false
    func callsAppeared() {
        isCallsVisible = true
        if isSceneActive { markCallsSeen() }
    }
    func callsDisappeared() { isCallsVisible = false }

    private func markCallsSeen() {
        guard sampleContacts == nil else { return missedCallCount = 0 }
        Task { await controller.markCallsSeen() }
    }

    /// Why a list is empty or old is said until the user has read it.
    func dismissAccessNotice(_ list: AppTab) { defaults.set(true, forKey: Self.noticeKey(list)); noticesRead += 1 }
    private var noticesRead = 0
    private static func noticeKey(_ list: AppTab) -> String { "accessNoticeRead.\(list)" }
    func showsAccessNotice(_ list: AppTab) -> Bool {
        _ = noticesRead
        let access = list == .calls ? callAccess : contactAccess
        // Allowed again: the next refusal is news.
        if access == .allowed, defaults.bool(forKey: Self.noticeKey(list)) { defaults.removeObject(forKey: Self.noticeKey(list)) }
        return access == .denied && !defaults.bool(forKey: Self.noticeKey(list))
    }

    /// Reads the list again; changes during a read lead to one more read, not to many.
    func refresh() {
        guard refreshTask == nil else {
            needsRefresh = true
            return
        }
        refreshTask = Task { [weak self] in
            await self?.reloadThreads()
            self?.refreshTask = nil
            if self?.needsRefresh == true {
                self?.needsRefresh = false
                self?.refresh()
            }
        }
    }

    private func reloadThreads() async {
        guard let store = controller.store else { return }
        let limit = threadLimit
        guard let snapshots = try? await store.threads(limit: limit), let unread = try? await store.unreadCount() else { return }
        var new: [MessageThread] = [], aside: [MessageThread] = []
        for snapshot in snapshots {
            let thread = makeThread(snapshot)
            if !blocks.rules.isEmpty, !thread.isGroup, await controller.isAside(snapshot.address, thread: snapshot.id) { aside.append(thread) } else { new.append(thread) }
        }
        if aside != asideThreads { asideThreads = aside }
        if new != threads {
            if isLoading { threads = new } else { withMotion(Motion.snappy) { threads = new } }
        }
        loadedLimit = limit
        hasMoreThreads = snapshots.count(where: { !$0.isPinned }) >= limit
        unreadCount = unread
        isLoading = LaunchOptions.current.isLoading
    }

    func loadMoreThreads() {
        // One page at a time. A read that runs now is followed by one with the new limit: the end of the list asks only once.
        guard hasMoreThreads, loadedLimit == threadLimit else { return }
        threadLimit += Self.threadPage
        refresh()
    }

    func search(_ text: String) async -> [MessageThread] {
        guard let store = controller.store, let found = try? await store.search(text) else { return [] }
        var result = found.map(makeThread)
        // Names are not in the store.
        let known = Set(result.map(\.id))
        result += threads.filter { !known.contains($0.id) && (SearchText.contains($0.displayName, text) || $0.contact?.matches(text) == true) }
        return result
    }

    // MARK: Scene

    /// Wi-Fi ends with the app: while a file moves, the screen stays on.
    private func updateIdleTimer() { UIApplication.shared.isIdleTimerDisabled = isSceneActive && files.isMoving }

    func sceneChanged(isActive: Bool, isBackground: Bool) {
        isSceneActive = isActive
        updateIdleTimer()
        updateReading()
        if isActive {
            // Looking again: what happened in the background says nothing.
            if !controller.isForeground {
                settle()
                lookAgain()
                // Access may have been changed in Settings.
                refreshBook()
            }
            Task {
                await controller.setForeground(true)
                notificationAccess = await notifier.access()
            }
            if let visibleThread { markRead(visibleThread) }
            if isCallsVisible { markCallsSeen() }
        } else if isBackground {
            traffic.update()
            if connectionMode.allows(.ble) { BackgroundRefresh.schedule() }
            Task { await BackgroundTime.run("background") { await controller.setForeground(false) } }
        }
    }

    private func updateReading() { controller.readingThread = isSceneActive ? visibleThread : nil }

    func conversationAppeared(_ conversation: ConversationModel) {
        conversations[conversation.threadID, default: []].removeAll { $0.model == nil || $0.model === conversation }
        conversations[conversation.threadID, default: []].append(WeakConversation(model: conversation))
        visibleThread = conversation.threadID
        updateReading()
        if isSceneActive { markRead(conversation.threadID) }
    }

    func conversationDisappeared(_ conversation: ConversationModel) {
        conversations[conversation.threadID]?.removeAll { $0.model == nil || $0.model === conversation }
        if visibleThread == conversation.threadID { visibleThread = nil }
        updateReading()
    }

    // MARK: Messages

    func markRead(_ id: MessageThread.ID) { Task { await controller.markRead(id) } }

    func toggleRead(_ thread: MessageThread) {
        Task {
            if thread.unreadCount > 0 { await controller.markRead(thread.id) } else { await controller.markUnread(thread.id) }
        }
    }

    func toggleMuted(_ thread: MessageThread) { setMuted(!thread.isMuted, thread.id) }
    func setMuted(_ isMuted: Bool, _ id: MessageThread.ID) { Task { await controller.setMuted(isMuted, id) } }

    func togglePinned(_ thread: MessageThread) { Task { await controller.setPinned(!thread.isPinned, thread.id) } }

    /// After the user's yes. Here at once; on both phones when the Android phone has answered.
    func delete(_ request: DeleteRequest, everywhere: Bool) {
        if sampleContacts != nil, everywhere || request.isCalls { return deleteSample(request) }
        if !everywhere, case .thread(let thread) = request { return delete(thread.id) }
        Haptics.play(.warning)
        Task {
            let outcome = switch request {
            case .thread(let thread): await controller.deleteThread(everywhere: thread.id)
            case .messages(let ids): await controller.delete(messages: ids, everywhere: everywhere)
            case .calls(let records): await controller.delete(calls: records.flatMap { $0.members.map(\.id) }, everywhere: everywhere)
            case .allCalls: await controller.delete(calls: nil, everywhere: everywhere)
            }
            if outcome != .done { deleteProblem = DeleteProblem(outcome: outcome) }
        }
    }

    private func deleteSample(_ request: DeleteRequest) {
        switch request {
        case .thread(let thread): delete(thread.id)
        case .messages(let ids): Task { _ = await controller.delete(messages: ids, everywhere: false) }
        case .calls(let records): calls.removeAll { call in records.contains { $0.id == call.id } }
        case .allCalls: calls = []
        }
    }

    func delete(_ id: MessageThread.ID) {
        withMotion { threads.removeAll { $0.id == id } }
        Task { await controller.deleteThread(id) }
    }

    /// Opens the conversation with this number, which is made if needed.
    func showThread(withNumber number: String) {
        Task {
            guard let id = try? await controller.openedStore().openThread(number) else { return }
            showThread(id)
        }
    }

    func showThread(with contact: Contact) { showThread(withNumber: contact.primaryNumber) }

    func showThread(_ id: MessageThread.ID) {
        guard !showsOnboarding else { return }
        selectedTab = .messages
        isShowingConnection = false
        if messagesPath != [id] { messagesPath = [id] }
    }

    func send(_ text: String, in id: MessageThread.ID, sim: SimSlot) {
        Haptics.play(.send)
        // 0 lets the phone choose its default SIM.
        let subscription = controller.phone.subscriptionID(for: sim) ?? 0
        Task { await controller.send(text, in: id, subscriptionID: subscription) }
    }

    /// The Android phone sends it at that time.
    func schedule(_ text: String, in thread: MessageThread, sim: SimSlot, at date: Date) async -> ScheduledTexts.Problem? {
        let problem = await scheduled.add(text, to: thread.address, in: thread.id, subscriptionID: controller.phone.subscriptionID(for: sim) ?? 0, at: date)
        if problem == nil { Haptics.play(.success) }
        return problem
    }

    /// Instead of at its time.
    func sendNow(_ text: ScheduledText) async -> ScheduledTexts.Problem? {
        if let problem = await scheduled.cancel(text.id) { return problem }
        Haptics.play(.send)
        Task { await controller.send(text.text, in: text.threadID, subscriptionID: text.subscriptionID) }
        return nil
    }

    // MARK: Blocking

    func isBlocked(_ addresses: [String]) -> Bool { !addresses.isEmpty && addresses.contains { blocks.rule(for: $0) != nil } }

    /// What is put aside is read. The conversation goes out of the list with `messages`.
    func block(_ addresses: [String], calls: Bool, messages: Bool) -> BlockList.Problem? {
        let problem = blocks.add(addresses.map { BlockRule.of($0, calls: calls, messages: messages) })
        guard problem == nil else { return problem }
        Haptics.play(.warning)
        if messages {
            messagesPath = []
            for thread in threads where !thread.isGroup && addresses.contains(where: { AddressMatcher.same($0, thread.address) }) { Task { await controller.markRead(thread.id, isSeen: false) } }
        }
        return nil
    }

    func unblock(_ addresses: [String]) { addresses.forEach(blocks.unblock) }

    /// Whether the user has written there: then it is asked before the conversation goes out of sight.
    func hasWritten(to addresses: [String]) async -> Bool {
        guard let store = controller.store else { return false }
        for address in addresses {
            if let thread = (try? await store.findThread(address)).flatMap({ $0 }), (try? await store.hasOutgoing(thread)) == true { return true }
        }
        return false
    }

    func retry(_ messageID: Message.ID) { Task { await controller.retry(messageID) } }

    // MARK: Calls

    private func callsChanged() {
        #if DEBUG
        if isPreviewingCall { return }
        #endif
        noteLink()
        func make(_ call: CallCenter.Call) -> ActiveCall {
            let phase: ActiveCall.Phase = if call.isEnding { .ending } else {
                switch call.state {
                case .ringing: .ringing
                case .dialing: .dialing
                case .active: .connected
                case .holding: .held
                }
            }
            return ActiveCall(
                id: call.id, contact: contact(forNumber: call.number), number: call.number,
                sim: controller.phone.slot(for: call.subscriptionID), phase: phase, connectedAt: call.connectedAt, isMuted: call.isMuted,
                isLinkLost: callCenter.isLinkLost, audio: callCenter.audio.state,
                soundRoute: callCenter.audio.route, soundWay: callCenter.audio.way, isWifiAllowed: connectionMode.allows(.tcp), outputs: callCenter.audio.outputs,
                isMicrophoneDenied: callCenter.audio.microphone == .denied, endFailed: call.endFailed,
                isOnPhone: call.isOnPhone && !call.isInCallKit, isElsewhere: call.isElsewhere && !call.isInCallKit, isMoving: call.isMoving, canTake: callCenter.canTake(call),
                hold: call.hold, canHold: callCenter.canHold(call), isSwitching: callCenter.isSwitching(call), canAnswerHolding: callCenter.canAnswerHolding(call)
            )
        }
        // A ringing call is CallKit's alone until it is answered.
        let carried = callCenter.talking
        let other = callCenter.calls.first { $0.isCarried && $0.id != carried?.id }.map(make)
        let waiting = callCenter.waiting.map(make)
        if carried != nil || !callCenter.calls.contains(where: { $0.callID == followed }) { followed = nil }
        // One that went to the Android phone stays on the screen, to be taken back.
        let current = (carried ?? callCenter.calls.first { $0.callID != nil && $0.callID == followed && !$0.isEnding }).map { call in
            var shown = make(call)
            shown.isOnPhone = !call.isInCallKit
            return shown
        }
        // One that the user hung up before the phone knew it is nobody's call.
        let there = callCenter.calls.filter { !$0.isInCallKit && $0.callID != nil && !$0.isBlocked }.map(make).map { held($0, as: shown($0.id)) }
        let here = current.map { held($0, as: shown($0.id)) }
        // The other one of two is no new call.
        if here?.id != activeCall?.id, here?.id != heldCall?.id || here == nil { isCallHidden = here?.isOnPhone == true && !isSceneActive }
        if other != heldCall { withMotion { heldCall = other } }
        if waiting != waitingCall { withMotion { waitingCall = waiting } }
        canSwapCalls = callCenter.canSwap
        if here != activeCall { withMotion { activeCall = here } }
        if there != phoneCalls { withMotion { phoneCalls = there } }
        ringInApp(callCenter.ringingInApp.map(make))
        offerReject()
        announceSound()
    }

    /// Without CallKit: a notification with a sound, for as long as it rings.
    private func ringInApp(_ call: ActiveCall?) {
        #if DEBUG
        if LaunchOptions.current.ringsInApp { return }
        #endif
        if call != ringingInApp { withMotion { ringingInApp = call } }
        guard rungInApp != ringingInApp?.id else { return }
        rungInApp = ringingInApp?.id
        let content = ringingInApp.map { NotificationBuilder.call($0.id, number: $0.number, name: $0.contact?.name, settings: NotificationSettings(defaults)) }
        Task { [notifier] in
            await notifier.clear(thread: NotificationBuilder.inAppThread)
            guard let content else { return }
            await notifier.post(content)
            // Over before it was shown.
            if rungInApp.map(NotificationBuilder.callIdentifier) != content.identifier { await notifier.clear(thread: NotificationBuilder.inAppThread) }
        }
    }

    @ObservationIgnored private var rungInApp: UUID?

    /// With another call of this iPhone, that one is ended for it.
    func answerInApp(_ id: ActiveCall.ID) {
        Haptics.play(.call)
        callCenter.answer(id, holding: false)
    }

    // MARK: Rejecting with a text

    /// The user's own, or the ones that the app brings.
    private(set) var rejectTexts: [String] = []

    func setRejectTexts(_ texts: [String]) {
        RejectTexts.save(texts, defaults)
        rejectTexts = RejectTexts.load(defaults)
        notifier.offer(rejectTexts: rejectTexts)
    }

    func resetRejectTexts() {
        defaults.removeObject(forKey: RejectTexts.key)
        rejectTexts = RejectTexts.load(defaults)
        notifier.offer(rejectTexts: rejectTexts)
    }

    /// Rings here and can be rejected with a text. iOS has no place for that on its own screen of a call.
    private(set) var ringing: ActiveCall?

    func reject(_ id: ActiveCall.ID, with text: String) {
        Haptics.play(.tap)
        Task { await controller.reject(id, with: text) }
    }

    @ObservationIgnored private var offeredRing: UUID?

    private func offerReject() {
        #if DEBUG
        if LaunchOptions.current.screen == .ringing { return }
        #endif
        let call = callCenter.calls.first { $0.isInCallKit && callCenter.canRejectWithText($0) }
        let new = call.map { ActiveCall(id: $0.id, contact: contact(forNumber: $0.number), number: $0.number, phase: .ringing) }
        if new != ringing { withMotion { ringing = new } }
        guard offeredRing != new?.id else { return }
        let old = offeredRing
        offeredRing = new?.id
        let content = new.flatMap { call in
            defaults.object(forKey: NotificationSettings.ringingKey) as? Bool ?? true
                ? NotificationBuilder.ringing(call.id, number: call.number, name: call.contact?.name, settings: NotificationSettings(defaults)) : nil
        }
        Task { [notifier] in
            if old != nil { await notifier.clear(thread: NotificationBuilder.ringingThread) }
            guard let content else { return }
            await notifier.post(content)
            // Over before it was shown.
            if offeredRing?.uuidString != content.identifier.replacingOccurrences(of: "ringing-", with: "") { await notifier.clear(thread: NotificationBuilder.ringingThread) }
        }
    }

    /// CallKit's screen has no place for it: a call that rings here without sound is said in a notification, as long as it rings.
    private func announceSound() {
        let ringing = callCenter.calls.first { $0.isInCallKit && $0.isIncoming && $0.state == .ringing }?.id
        guard let ringing, let problem = controller.phone.soundProblem, !problem.isPassing else {
            if announcedRing != nil {
                announcedRing = nil
                Task { [notifier] in await notifier.clear(thread: NotificationBuilder.soundThread) }
            }
            return
        }
        guard announcedRing != ringing else { return }
        announcedRing = ringing
        Task { [notifier] in
            await notifier.post(NotificationBuilder.noSound(problem))
            // Over before it was shown.
            if announcedRing != ringing { await notifier.clear(thread: NotificationBuilder.soundThread) }
        }
    }

    @ObservationIgnored private var announcedRing: UUID?

    private func shown(_ id: ActiveCall.ID) -> ActiveCall? { activeCall?.id == id ? activeCall : phoneCalls.first { $0.id == id } }

    /// During a short gap of the link a call stays as it was shown.
    private func held(_ call: ActiveCall, as shown: ActiveCall?) -> ActiveCall {
        guard isSettling, let shown, !shown.isLinkLost, shown.phase == call.phase, shown.isOnPhone == call.isOnPhone else { return call }
        var call = call
        call.isLinkLost = false
        call.canTake = call.canTake || (shown.canTake && !call.isMoving)
        if shown.audio.isActive, !call.audio.isActive {
            call.audio = shown.audio
            call.soundRoute = shown.soundRoute
        }
        return call
    }

    func placeCall(to number: String, sim: SimSlot? = nil) {
        Haptics.play(.call)
        // 0 lets the phone choose its default SIM.
        let subscription = (sim ?? wantedSim(for: number) ?? chosenSim).flatMap(controller.phone.subscriptionID(for:)) ?? 0
        Task { await callCenter.place(number, subscriptionID: subscription) }
    }

    /// A call from the Phone app's Recents. The number is nil if the entry has none (withheld).
    func placeCallFromRecents(_ number: String?) {
        Task { await controller.verify() }
        guard let number else {
            callProblem = .invalidNumber
            return
        }
        placeCall(to: number)
    }

    func endCall(_ id: ActiveCall.ID) {
        Haptics.play(.tap)
        callCenter.end(id)
    }

    /// The call that went from here to the Android phone, by the phone's id.
    @ObservationIgnored private var followed: String?

    func giveToPhone() {
        Haptics.play(.tap)
        guard let id = activeCall?.id else { return }
        Task {
            await controller.waitOutGap()
            callCenter.giveToPhone(id)
        }
    }

    func takeHere(_ id: ActiveCall.ID) {
        Haptics.play(.call)
        Task {
            await controller.waitOutGap()
            callCenter.takeHere(id)
        }
    }

    func setMuted(_ isMuted: Bool) {
        if let activeCall { callCenter.setMuted(activeCall.id, isMuted) }
    }

    func setSpeaker(_ isOn: Bool) { callCenter.audio.setSpeaker(isOn) }
    func select(_ output: SoundOutput) { callCenter.audio.select(output) }

    /// Also says why it cannot be done.
    func setHeld(_ isHeld: Bool) {
        if let activeCall { callCenter.setHeld(activeCall.id, isHeld) }
    }

    func swapCalls() { callCenter.swap() }

    /// The call that waits; the other one is put on hold or ended for it.
    func answerWaiting(holding: Bool) {
        Haptics.play(.call)
        if let waitingCall { callCenter.answer(waitingCall.id, holding: holding) }
    }

    func playTone(_ digit: String) {
        if let activeCall { callCenter.playTones(activeCall.id, digit) }
    }

    func deleteCall(_ record: CallRecord) {
        calls.removeAll { $0.id == record.id }
        guard sampleContacts == nil else { return }
        Task { await controller.removeCalls(record.members.map(\.id)) }
    }

    // MARK: Connection and pairing

    @ObservationIgnored private var isUnpairing = false
    @ObservationIgnored private var isInPairingFlow = false

    private func lookAgain() {
        searchedInVain = false
        searchTask?.cancel()
        searchTask = nil
        statusChanged()
    }

    /// At once, also during a call.
    func setConnectionMode(_ mode: ConnectionMode) {
        guard mode != connectionMode else { return }
        connectionMode = mode
        ConnectionSetting.save(mode, defaults)
        lookAgain()
        callsChanged()
        Task { await controller.setMode(mode) }
    }

    func reconnect() {
        lookAgain()
        Task {
            await controller.reconnect()
            statusChanged()
        }
    }

    func pair(with code: String) async throws(PairingProblem) {
        isInPairingFlow = true
        lostPairing = false
        try await controller.pair(with: code)
        // The status stream may still be on its way; the result decides.
        wasPaired = true
        defaults.set(true, forKey: Self.pairedKey)
    }

    func cancelPairing() { Task { await controller.cancelPairing() } }

    func finishOnboarding() {
        isInPairingFlow = false
        selectedTab = .messages
        withMotion { showsOnboarding = false }
        #if DEBUG
        if LaunchOptions.current.isSample { return }
        #endif
        Task { notificationAccess = await notifier.requestAccess() }
    }

    /// False when the keys could not be deleted.
    func unpair() async -> Bool {
        isUnpairing = true
        defer { isUnpairing = false }
        do {
            try await controller.unpair()
        } catch {
            return false
        }
        chosenSim = nil
        defaults.removeObject(forKey: "defaultSim")
        wasPaired = false
        defaults.set(false, forKey: Self.pairedKey)
        messagesPath = []
        unsentTexts = [:]
        isShowingConnection = false
        withMotion { showsOnboarding = true }
        return true
    }

    func askForNotifications() { Task { notificationAccess = await notifier.requestAccess() } }

    // MARK: Notifications

    func handle(_ response: NotificationResponse) async {
        switch response {
        case .open(let thread): showThread(thread)
        case .markRead(let thread):
            Task { await controller.verify() }
            await controller.markRead(thread)
        case .reply(let thread, let text): await controller.reply(text, in: thread)
        case .copyCode(let message):
            guard let text = try? await controller.openedStore().text(of: message), let code = VerificationCode.find(in: text) else { return }
            Pasteboard.copy(code, for: 600)
        case .openCalls: showCalls()
        case .callBack(let id):
            showCalls()
            Task { await controller.verify() }
            if let call = try? await controller.openedStore().call(id) { placeCall(to: call.address, sim: wantedSim(for: call.address) ?? controller.phone.slot(for: call.subscriptionID)) }
        case .messageCaller(let id):
            if let call = try? await controller.openedStore().call(id) { showThread(withNumber: call.address) }
        case .answer(let id):
            Task { await controller.verify() }
            answerInApp(id)
        case .decline(let id): endCall(id)
        case .openFiles: showSettings(.files)
        case .openMirror: showSettings(.mirror)
        case .rejectCall(let id, let index):
            guard rejectTexts.indices.contains(index) else { return }
            await controller.reject(id, with: rejectTexts[index])
        case .rejectCallTyped(let id, let text): await controller.reject(id, with: text)
        case .acceptFile(let id):
            Task { await controller.verify() }
            await files.accept(id)
        case .declineFile(let id): await files.refuse(id)
        }
    }

    func showSettings(_ page: SettingsPage) {
        guard !showsOnboarding else { return }
        selectedTab = .settings
        isShowingConnection = false
        settingsPath = [page]
    }

    /// A notification for the conversation on the screen is not shown.
    func isReading(_ thread: String) -> Bool {
        controller.readingThread.map { $0.uuidString == thread } ?? false
    }

    // MARK: Keyboard and menu bar

    /// Behind the welcome screens or a call, nothing of it can be seen.
    var isCovered: Bool { showsOnboarding || (activeCall != nil && !isCallHidden) }

    func show(_ tab: AppTab) {
        guard !isCovered else { return }
        selectedTab = tab
    }

    func compose() {
        guard !isCovered else { return }
        selectedTab = .messages
        isShowingConnection = false
        isComposing = true
    }

    /// In the list on the screen if it has a search field, otherwise in the messages.
    func find() {
        guard !isCovered else { return }
        let tab: AppTab = [.calls, .contacts].contains(selectedTab) ? selectedTab : .messages
        selectedTab = tab
        searchRequest = tab
    }

    private func showCalls() {
        guard !showsOnboarding else { return }
        selectedTab = .calls
        callsPath = []
        isShowingConnection = false
    }

    #if DEBUG
    /// Sample content for the screens that have no backend yet.
    func useSample(_ data: MockData, isEmpty: Bool) {
        calls = isEmpty ? [] : data.calls.map { record in
            var record = record
            let kind: CallLogKind = switch record.kind {
            case .incoming: .incoming
            case .outgoing: .outgoing
            case .missed: .missed
            case .declined: .rejected
            case .other: .unknown
            }
            record.members = (0..<record.count).map {
                CallSnapshot(id: UUID(), address: record.number, date: record.date - Double($0) * 740, duration: Int(record.duration), kind: kind, subscriptionID: record.sim?.rawValue ?? 0)
            }
            return record
        }
        sampleContacts = isEmpty ? [] : data.contacts
        drafts = LaunchOptions.current.isEmpty ? [] : data.drafts
        if !isEmpty {
            files.useSample(data.files)
            Task {
                while isLoading { try? await Task.sleep(for: .milliseconds(50)) }
                let ids = data.threads.prefix(2).compactMap { sample in threads.first { $0.address == sample.address }?.id }
                if ids.count == 2 { scheduled.useSample(data.scheduled(ids[0], ids[1])) }
            }
            mirror.useSample(data.mirrored)
            blocks.useSample([
                BlockRule(kind: .number, value: "+16465550173", calls: true, messages: true), BlockRule(kind: .prefix, value: "+4470", calls: true, messages: false),
                BlockRule(kind: .sender, value: "PROMO", calls: false, messages: true), BlockRule(kind: .withheld, value: "", calls: true, messages: false),
            ], screening: .notAllowed)
            if LaunchOptions.current.screen == .ringing, let contact = data.contacts.first {
                ringing = ActiveCall(contact: contact, number: contact.primaryNumber, phase: .ringing)
                if LaunchOptions.current.ringsInApp { ringingInApp = ringing }
            }
            Task {
                for picture in data.pictures { await media.pictures.keep(picture.jpeg, picture.key) }
                media.tryAgain()
            }
        }
        contacts = sampleContacts ?? []
        missedCallCount = calls.count { $0.kind == .missed && Calendar.current.isDateInToday($0.date) }
        showsOnboarding = LaunchOptions.current.opensOnboarding
        phoneChanged()
        updateConnection()
    }

    private func setSampleFavorite(_ isFavorite: Bool, _ id: Contact.ID) {
        guard let index = sampleContacts?.firstIndex(where: { $0.id == id }) else { return }
        sampleContacts?[index].android?.isStarred = isFavorite
        withMotion { contacts = sampleContacts ?? [] }
    }

    @ObservationIgnored private var isPreviewingCall = false

    /// An outgoing call already placed, for `-SBScreen inCall`.
    func startPreviewCall() {
        guard let contact = contacts.first else { return }
        isPreviewingCall = true
        let isDialing = LaunchOptions.current.isDialing
        activeCall = ActiveCall(
            contact: contact, number: contact.primaryNumber, sim: .one, phase: isDialing ? .dialing : .connected,
            connectedAt: isDialing ? nil : .now.addingTimeInterval(-83), audio: isDialing ? .connecting : .active(isHeard: true),
            soundRoute: isDialing ? nil : LaunchOptions.current.transport ?? .bluetooth
        )
        if LaunchOptions.current.soundProblem != nil {
            activeCall?.audio = .connecting
            activeCall?.soundRoute = nil
        }
        activeCall?.hold = .ready
        activeCall?.canHold = !isDialing
        let plain = SoundOutputs(
            inputs: [], outputs: [.init(type: ThisDevice.hasEarpiece ? .builtInReceiver : .builtInSpeaker, uid: "r", name: "")], plugged: nil, hasEarpiece: ThisDevice.hasEarpiece
        )
        activeCall?.outputs = plain
        if LaunchOptions.current.screen == .inCallHeadset {
            let airPods = SoundOutputs.Port(type: .bluetoothHFP, uid: "a", name: "AirPods Pro"), car = SoundOutputs.Port(type: .carAudio, uid: "c", name: "CarPlay")
            activeCall?.outputs = SoundOutputs(inputs: [airPods, car], outputs: [airPods], plugged: nil, hasEarpiece: ThisDevice.hasEarpiece)
        }
        if contacts.count > 2, [.inCallTwo, .inCallWaiting].contains(LaunchOptions.current.screen) {
            let other = contacts[2]
            let call = ActiveCall(contact: other, number: other.primaryNumber, sim: .one, phase: .held, connectedAt: .now.addingTimeInterval(-412), canAnswerHolding: true)
            if LaunchOptions.current.screen == .inCallTwo { heldCall = call } else { waitingCall = call }
            canSwapCalls = heldCall != nil
        }
        if LaunchOptions.current.screen == .inCallAway {
            activeCall?.isOnPhone = true
            activeCall?.canTake = true
        }
    }
    #endif
}
