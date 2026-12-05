import Foundation

/// What a notification says. Built apart from the system so that the preview setting can be tested.
nonisolated struct NotificationContent: Equatable, Sendable {
    /// One per message: posting it again replaces it.
    var identifier: String
    /// Groups the notifications of a conversation. An id, never a number.
    var thread: String
    var title: String
    var body: String
    var category: Category
    /// Without a sound of its own.
    var isSilent = false
    /// In the list only: no banner.
    var isPassive = false

    enum Category: String, Sendable, CaseIterable {
        case message = "message"
        /// Senders that cannot be answered.
        case announcement = "announcement"
        /// The same two, with a one-time code in the text.
        case messageCode = "messageCode"
        case announcementCode = "announcementCode"
        case device = "device"
        /// One missed call from a number that can be called.
        case missedCall = "missedCall"
        /// Several, or a withheld number.
        case missedCalls = "missedCalls"
        /// A call rings here; its buttons are the user's texts.
        case ringing = "ringing"
        /// A call rings here without CallKit.
        case call = "call"
        /// What an app of the Android phone shows there.
        case mirrored = "mirrored"
        /// A file waits for a yes.
        case file = "file"
    }
}

/// The notification settings of this app. Switches only; nothing about messages is in UserDefaults.
nonisolated struct NotificationSettings: Sendable, Equatable {
    static let notifyKey = "notifyMessages"
    static let previewsKey = "showPreviews"
    static let lowBatteryKey = "lowBatteryAlert"
    static let missedKey = "notifyMissedCalls"
    static let ringingKey = "offerRejectTexts"

    var notifiesMessages = true
    var showsPreviews = true
    var alertsLowBattery = true
    var notifiesMissedCalls = true
    /// What a Focus of the iPhone allows.
    var focus = FocusRules()

    init(notifiesMessages: Bool = true, showsPreviews: Bool = true, alertsLowBattery: Bool = true, notifiesMissedCalls: Bool = true) {
        self.notifiesMissedCalls = notifiesMissedCalls
        self.notifiesMessages = notifiesMessages
        self.showsPreviews = showsPreviews
        self.alertsLowBattery = alertsLowBattery
    }

    init(_ defaults: UserDefaults) {
        func value(_ key: String) -> Bool { defaults.object(forKey: key) as? Bool ?? true }
        self.init(notifiesMessages: value(Self.notifyKey), showsPreviews: value(Self.previewsKey), alertsLowBattery: value(Self.lowBatteryKey), notifiesMissedCalls: value(Self.missedKey))
        focus = FocusRules(defaults)
    }
}

/// What the filter of a Focus says (Settings, Focus, Focus Filters). Without one everything is allowed.
nonisolated struct FocusRules: Sendable, Equatable {
    static let simsKey = "focusSims"
    static let mirrorKey = "focusMirror"

    /// Empty: every SIM.
    var sims: Set<SimSlot> = []
    var allowsMirrored = true

    init() {}

    init(_ defaults: UserDefaults) {
        sims = Set((defaults.array(forKey: Self.simsKey) as? [Int] ?? []).compactMap(SimSlot.init))
        allowsMirrored = defaults.object(forKey: Self.mirrorKey) as? Bool ?? true
    }

    func save(_ defaults: UserDefaults) {
        defaults.set(sims.map(\.rawValue).sorted(), forKey: Self.simsKey)
        defaults.set(allowsMirrored, forKey: Self.mirrorKey)
    }

    /// A SIM that is not known is never held back.
    func allows(_ sim: SimSlot?) -> Bool { sims.isEmpty || sim.map(sims.contains) ?? true }

    /// What is not allowed is in the list of notifications, without a sound and a banner: nothing is lost.
    func apply(_ content: NotificationContent, sim: SimSlot?) -> NotificationContent {
        guard !allows(sim) else { return content }
        var quiet = content
        quiet.isSilent = true
        quiet.isPassive = true
        return quiet
    }
}

nonisolated enum NotificationBuilder {
    /// Nil when the setting is off. Without previews there is neither the sender nor the text.
    static func incoming(_ notice: IncomingNotice, name: String?, settings: NotificationSettings) -> NotificationContent? {
        guard settings.notifiesMessages else { return nil }
        // A group cannot be answered from here.
        let canReply = AddressMatcher.canReply(to: notice.address) && !notice.isGroup
        let words = notice.kind.map { notice.text.isEmpty ? $0.words : notice.text } ?? notice.text
        // Without previews a button would say what the text is.
        let hasCode = settings.showsPreviews && VerificationCode.find(in: notice.text) != nil
        return NotificationContent(
            identifier: identifier(notice.messageID),
            thread: notice.threadID.uuidString,
            title: !settings.showsPreviews ? AppBrand.displayName : notice.isGroup ? String(localized: "\(sender(notice.address, name: name)), group") : sender(notice.address, name: name),
            body: settings.showsPreviews ? words : String(localized: "New message"),
            category: hasCode ? (canReply ? .messageCode : .announcementCode) : canReply ? .message : .announcement
        )
    }

    /// A message that did not go out while the user was not looking, for example a reply from a notification.
    static func notSent(
        messageID: UUID, threadID: UUID, address: String, name: String?, isUnconfirmed: Bool, settings: NotificationSettings
    ) -> NotificationContent {
        let body: String
        if !settings.showsPreviews {
            body = String(localized: "Open \(AppBrand.displayName) to try again.")
        } else if isUnconfirmed {
            body = String(localized: "Your Android phone didn’t confirm your message to \(sender(address, name: name)).")
        } else {
            body = String(localized: "Your message to \(sender(address, name: name)) wasn’t sent. Open the conversation to try again.")
        }
        return NotificationContent(
            identifier: "failed-\(messageID.uuidString)", thread: threadID.uuidString,
            title: String(localized: "Message not sent"), body: body, category: .device
        )
    }

    static let callsThread = "calls"

    /// Nil when there is nothing to say or the setting is off. Without previews nobody is named.
    static func missed(_ calls: [(call: CallSnapshot, name: String?)], settings: NotificationSettings) -> NotificationContent? {
        guard settings.notifiesMissedCalls, let newest = calls.max(by: { $0.call.date < $1.call.date }) else { return nil }
        func who(_ entry: (call: CallSnapshot, name: String?)) -> String {
            entry.call.address.isEmpty ? String(localized: "Unknown") : sender(entry.call.address, name: entry.name)
        }
        guard calls.count > 1 else {
            return NotificationContent(
                identifier: missedIdentifier(newest.call.id), thread: callsThread,
                title: settings.showsPreviews ? who(newest) : AppBrand.displayName, body: String(localized: "Missed call"),
                category: AddressMatcher.canReply(to: newest.call.address) ? .missedCall : .missedCalls
            )
        }
        var names: [String] = []
        for entry in calls.sorted(by: { $0.call.date > $1.call.date }) where !names.contains(who(entry)) { names.append(who(entry)) }
        return NotificationContent(
            identifier: "missed-calls", thread: callsThread, title: String(localized: "\(calls.count) missed calls"),
            body: settings.showsPreviews ? names.prefix(3).formatted(.list(type: .and)) + (names.count > 3 ? "…" : "") : String(localized: "Open \(AppBrand.displayName) to see them."),
            category: .missedCalls
        )
    }

    static func missedIdentifier(_ id: UUID) -> String { "missed-\(id.uuidString)" }

    static func lowBattery(_ percent: Int) -> NotificationContent {
        NotificationContent(
            identifier: "low-battery", thread: "device",
            title: String(localized: "Android phone battery is low"),
            body: String(localized: "\((Double(percent) / 100).formatted(.percent)) left. Texts stop when it runs out."),
            category: .device
        )
    }

    static let leftBehindIdentifier = "left-behind"

    /// Written when the connection ends and read later: so the time of it, not how long ago that is.
    static func leftBehind(since date: Date) -> NotificationContent {
        NotificationContent(
            identifier: leftBehindIdentifier, thread: "device", title: String(localized: "Is your Android phone with you?"),
            body: String(localized: "It has not been near since \(date.formatted(date: .omitted, time: .shortened)). Until it is, its calls and texts don’t arrive here."),
            category: .device
        )
    }

    static let soundThread = "sound"

    /// While a call rings here that has no sound here.
    static func noSound(_ problem: SoundProblem) -> NotificationContent {
        NotificationContent(
            identifier: "no-sound", thread: soundThread, title: String(localized: "This call has no sound on this iPhone"),
            body: String(localized: "Speak and listen on the Android phone.") + " " + problem.adviceText, category: .device, isSilent: true
        )
    }

    static let ringingThread = "ringing"

    /// While a call rings here: CallKit's screen has no place for a text of one's own.
    static func ringing(_ id: UUID, number: String, name: String?, settings: NotificationSettings) -> NotificationContent {
        NotificationContent(
            identifier: "ringing-\(id.uuidString)", thread: ringingThread,
            title: settings.showsPreviews ? sender(number, name: name) : AppBrand.displayName, body: String(localized: "Is calling. Reject with a text:"),
            category: .ringing, isSilent: true, isPassive: true
        )
    }

    static let inAppThread = "call"

    static func callIdentifier(_ id: UUID) -> String { "call-\(id.uuidString)" }

    /// In place of CallKit's screen.
    static func call(_ id: UUID, number: String, name: String?, settings: NotificationSettings) -> NotificationContent {
        NotificationContent(
            identifier: callIdentifier(id), thread: inAppThread,
            title: !settings.showsPreviews ? AppBrand.displayName : number.isEmpty ? String(localized: "Unknown") : sender(number, name: name),
            body: String(localized: "Incoming call"), category: .call
        )
    }

    static let mirrorThread = "mirror-"

    static func mirrorIdentifier(_ key: String) -> String { "mirror-\(key)" }

    /// Never as if it were an app of this iPhone.
    static func mirrored(_ item: MirroredNotifications.Item, settings: NotificationSettings) -> NotificationContent {
        let text = item.isHidden ? String(localized: "Content hidden") : [item.title, item.text].filter { !$0.isEmpty }.joined(separator: "\n")
        return NotificationContent(
            identifier: mirrorIdentifier(item.id), thread: mirrorThread + item.appID,
            title: settings.showsPreviews ? String(localized: "\(BidiText.isolated(item.appName)) on the Android phone") : AppBrand.displayName,
            body: settings.showsPreviews ? text : String(localized: "Notification on the Android phone"),
            category: .mirrored, isSilent: true, isPassive: true
        )
    }

    static let filesThread = "files"

    static func fileIdentifier(_ id: String) -> String { "file-\(id)" }

    /// Nothing about the file itself: what it is called may say too much on a locked iPhone.
    static func fileOffered(_ id: String, count: Int) -> NotificationContent {
        NotificationContent(
            identifier: fileIdentifier(id), thread: filesThread, title: String(localized: "File from your Android phone"),
            body: count > 1 ? String(localized: "\(count) files are waiting for your answer.") : String(localized: "A file is waiting for your answer."),
            category: .file
        )
    }

    static func fileArrived(_ transfer: FileTransfer, settings: NotificationSettings) -> NotificationContent {
        NotificationContent(
            identifier: fileIdentifier(transfer.id), thread: filesThread, title: String(localized: "File saved"),
            body: settings.showsPreviews ? String(localized: "\(transfer.name) is in the Files app, in the folder \(AppBrand.displayName).") : String(localized: "A file from your Android phone is in the Files app."),
            category: .device, isSilent: true
        )
    }

    static func identifier(_ messageID: UUID) -> String { "sms-\(messageID.uuidString)" }

    private static func sender(_ address: String, name: String?) -> String {
        if let name { return name }
        return address.contains(where: \.isLetter) ? address : BidiText.isolatedLTR(address)
    }
}
