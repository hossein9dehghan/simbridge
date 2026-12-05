import Foundation
import SimBridgeProtocol
import SwiftUI

// What the screens show. `AppModel` makes these from the store and the link.

nonisolated enum SimSlot: Int, CaseIterable, Identifiable, Hashable, Sendable {
    case one = 1
    case two = 2

    var id: Int { rawValue }
}

/// The local link in use right now (D11).
nonisolated enum Transport: Hashable, Sendable {
    case bluetooth, wifi

    @MainActor var title: LocalizedStringKey {
        switch self {
        case .bluetooth: "Bluetooth"
        case .wifi: "Wi‑Fi"
        }
    }

    var symbol: String {
        switch self {
        case .bluetooth: "dot.radiowaves.left.and.right"
        case .wifi: "wifi"
        }
    }
}

nonisolated struct SimCard: Identifiable, Hashable, Sendable {
    let slot: SimSlot
    var carrier: String
    var number: String
    /// 0...4 bars; nil when the phone did not say.
    var signal: Int?
    var network: String

    var id: SimSlot { slot }
}

enum ConnectionState: Hashable, Sendable {
    case connected
    case connecting
    case disconnected
    case bluetoothOff
    /// This app may not use Bluetooth.
    case bluetoothDenied
    /// Only Wi-Fi is allowed, and this app may not use the local network.
    case wifiDenied
    /// Only Wi-Fi is allowed, and this iPhone is on none.
    case notOnWifi
    /// The saved pairing cannot be used any more.
    case pairingBroken

    var tint: Color {
        switch self {
        case .connected: Palette.success
        case .connecting: Palette.warning
        case .disconnected, .bluetoothOff, .bluetoothDenied, .wifiDenied, .notOnWifi, .pairingBroken: Palette.danger
        }
    }

    /// A shape of its own for trouble, not only a color.
    var symbol: String {
        switch self {
        case .connected, .connecting: "iphone.radiowaves.left.and.right"
        default: "iphone.slash"
        }
    }

    var title: LocalizedStringKey {
        switch self {
        case .connected: "Connected"
        case .connecting: "Reconnecting…"
        case .disconnected: "Not connected"
        case .bluetoothOff: "Bluetooth is off"
        case .bluetoothDenied: "Bluetooth is not allowed"
        case .wifiDenied: "Local network is off"
        case .notOnWifi: "Not on Wi‑Fi"
        case .pairingBroken: "Pairing lost"
        }
    }

    /// Plain-language explanation with what to do about it (U-10).
    func guidance(_ mode: ConnectionMode) -> LocalizedStringKey {
        switch self {
        case .connected:
            mode == .wifiOnly
                ? "Texts and calls go through your Android phone while this app is open. In the background nothing arrives: the connection is set to Wi‑Fi only."
                : "Texts and calls go through your Android phone."
        case .connecting:
            switch mode {
            case .automatic: "Looking for your Android phone. Keep it nearby, or on the same Wi‑Fi."
            case .bluetoothOnly: "Looking for your Android phone. Keep it nearby."
            case .wifiOnly: "Looking for your Android phone on this Wi‑Fi."
            }
        case .disconnected:
            switch mode {
            case .automatic: "Your Android phone is out of reach. Bring it closer, or join the same Wi‑Fi network."
            case .bluetoothOnly: "Your Android phone is out of reach. Bring it closer. Wi‑Fi is not used: the connection is set to Bluetooth only."
            case .wifiOnly: "Your Android phone was not found on this Wi‑Fi. Join the same network with both phones. Bluetooth is not used: the connection is set to Wi‑Fi only."
            }
        case .bluetoothOff: "Turn on Bluetooth in Control Center to reach your Android phone."
        case .bluetoothDenied: "Allow Bluetooth for \(AppBrand.displayName) in Settings to reach your Android phone."
        case .wifiDenied: "Allow the local network for \(AppBrand.displayName) in Settings. Bluetooth is not used: the connection is set to Wi‑Fi only."
        case .notOnWifi: "Join the Wi‑Fi of your Android phone. Bluetooth is not used: the connection is set to Wi‑Fi only."
        case .pairingBroken: "This iPhone can’t read its key any more. Unpair in Settings and scan a new code."
        }
    }

    /// One short line for the notice above the tab bar.
    var shortHint: LocalizedStringKey? {
        switch self {
        case .connected: nil
        case .connecting: "Keep your Android phone nearby."
        case .disconnected: "Your Android phone is out of reach."
        case .bluetoothOff: "Turn it on in Control Center."
        case .bluetoothDenied, .wifiDenied: "Allow it in Settings."
        case .notOnWifi: "The connection is set to Wi‑Fi only."
        case .pairingBroken: "Unpair and scan a new code."
        }
    }

    var isUsable: Bool { self == .connected }
    /// It may be over in a moment, without anybody doing anything.
    var isGap: Bool { self == .connecting || self == .disconnected || self == .notOnWifi }
    /// Trying again can help.
    var canRetry: Bool { self == .disconnected || self == .connecting }
}

extension ConnectionMode {
    var title: LocalizedStringKey {
        switch self {
        case .automatic: "Automatic"
        case .bluetoothOnly: "Bluetooth only"
        case .wifiOnly: "Wi‑Fi only"
        }
    }

    /// What follows from the choice, also what the user loses.
    var consequence: LocalizedStringKey {
        switch self {
        case .automatic: "Wi‑Fi when both phones are on the same network, otherwise Bluetooth. Calls and messages arrive in the background too."
        case .bluetoothOnly: "Wi‑Fi is never used. Calls and messages arrive in the background too, as long as the phones are close together."
        case .wifiOnly: "Bluetooth is never used. While this app is in the background or the iPhone is locked, calls do not ring and messages do not arrive. They show up when you open the app."
        }
    }

    var symbol: String {
        switch self {
        case .automatic: "arrow.triangle.branch"
        case .bluetoothOnly: "dot.radiowaves.left.and.right"
        case .wifiOnly: "wifi"
        }
    }
}

extension WifiProblem {
    var title: LocalizedStringKey {
        switch self {
        case .notOnWifi: "Not on Wi‑Fi"
        case .notFound: "Not found on this Wi‑Fi"
        case .unreachable: "Wi‑Fi keeps the phones apart"
        case .refused: "No answer over Wi‑Fi"
        }
    }

    /// Only what can be seen from here. A reason that cannot be seen is named as a possibility.
    var detail: LocalizedStringKey {
        switch self {
        case .notOnWifi: "This iPhone is not connected to a Wi‑Fi network."
        case .notFound: "Your Android phone does not show up on this network. It may be on another one, or the network keeps devices apart, as many guest networks do."
        case .unreachable: "Your Android phone shows up on this network, but connections to it get no answer. Guest networks often do this. Another network or a hotspot helps."
        case .refused: "Your Android phone is on this network and refuses the connection. Open \(AppBrand.displayName) there."
        }
    }

    /// Whether a VPN can be a reason for it.
    var canBeVPN: Bool { self == .notFound || self == .unreachable }
}

/// What the app can do.
enum AppFeatures {
    /// Promised in the welcome texts. Off until sound was heard on real phones: until then calls are built, not proven.
    static var callAudio: Bool { false }

    /// See `HotspotJoiner`.
    static let hotspotJoiner: (any HotspotJoiner)? = nil
}

struct DeviceStatus: Hashable, Sendable {
    /// The phone's model when it is known.
    var name: String
    /// 0...1; nil when the phone did not say.
    var battery: Double?
    var isCharging: Bool
    var sims: [SimCard]
    var lastSync: Date?

    static var unknown: DeviceStatus {
        DeviceStatus(name: String(localized: "Android phone"), battery: nil, isCharging: false, sims: [], lastSync: nil)
    }

    init(name: String, battery: Double?, isCharging: Bool, sims: [SimCard], lastSync: Date?) {
        self.name = name
        self.battery = battery
        self.isCharging = isCharging
        self.sims = sims
        self.lastSync = lastSync
    }

    /// The protocol has no name for the phone.
    init(_ phone: PhoneSnapshot) {
        self = .unknown
        battery = phone.battery.map { Double($0) / 100 }
        isCharging = phone.isCharging
        sims = phone.cards
        lastSync = phone.updatedAt
    }
}

nonisolated enum PhoneLabel: Hashable, Sendable {
    case mobile, home, work, main
    /// In the words and the language of its phone.
    case other(String)

    var text: Text {
        switch self {
        case .mobile: Text("mobile")
        case .home: Text("home")
        case .work: Text("work")
        case .main: Text("main")
        case .other(let label): label.isEmpty ? Text("phone") : label == "other" ? Text("other") : Text(verbatim: label)
        }
    }

    /// The word of the protocol.
    var key: String {
        switch self {
        case .mobile: "mobile"
        case .home: "home"
        case .work: "work"
        case .main: "main"
        case .other(let label): label.isEmpty ? "mobile" : label
        }
    }

    /// The common English words are said in this iPhone's language.
    init(_ label: String) {
        self = switch label.lowercased() {
        case "mobile": .mobile
        case "home": .home
        case "work": .work
        case "main": .main
        default: .other(label)
        }
    }
}

nonisolated struct PhoneNumber: Hashable, Sendable {
    var label: PhoneLabel
    /// As it is written on its phone.
    var number: String
    /// E.164 when it is known, otherwise the digits.
    var plain: String

    init(label: PhoneLabel, number: String, plain: String? = nil) {
        self.label = label
        self.number = number
        self.plain = plain ?? ContactMatcher.plain(number)
    }
}

/// Where a contact is kept.
nonisolated enum ContactPlace: Hashable, Sendable, CaseIterable { case iPhone, android }

/// One person, on one phone or on both.
nonisolated struct Contact: Identifiable, Hashable, Sendable {
    static let bookPrefix = "iphone:"

    /// The Android phone's lookup key, or that of the iPhone with `bookPrefix`.
    let id: String
    /// The iPhone's name first.
    var name: String
    /// The Android phone's, when it is another one.
    var otherName: String?
    var phones: [PhoneNumber]
    /// In the iPhone's contacts.
    var bookID: String?
    /// The lookup key on the Android phone.
    var androidKey: String?
    /// For `PhotoCache`.
    var photoKey: String?
    /// As the Android phone has it.
    var android: ContactSnapshot?

    /// One of the Android phone's favourites.
    var isFavorite: Bool { android?.isStarred == true }
    var canEditOnAndroid: Bool { android?.version.isEmpty == false }

    init(id: String = UUID().uuidString, name: String, phones: [PhoneNumber]) {
        self.id = id
        self.name = name
        self.phones = phones
    }

    var places: Set<ContactPlace> {
        var places: Set<ContactPlace> = []
        if bookID != nil { places.insert(.iPhone) }
        if androidKey != nil { places.insert(.android) }
        return places
    }

    /// Letters first, in the order of this iPhone's language; numbers and signs at the end.
    static func order(_ a: Contact, _ b: Contact) -> Bool {
        if (a.indexLetter == "#") != (b.indexLetter == "#") { return b.indexLetter == "#" }
        let order = a.name.localizedStandardCompare(b.name)
        return order == .orderedSame ? a.id < b.id : order == .orderedAscending
    }

    /// Found by a part of either name, in any kind of Persian letters, or of a number.
    func matches(_ query: String) -> Bool {
        let digits = AddressMatcher.digits(query)
        return SearchText.contains(name, query) || otherName.map { SearchText.contains($0, query) } == true
            || (digits.count >= 2 && !query.contains(where: \.isLetter) && phones.contains { AddressMatcher.digits($0.number).contains(digits) })
    }

    var primaryNumber: String { phones.first?.number ?? "" }

    /// First letter for the alphabetical index.
    var indexLetter: String {
        guard let first = name.first else { return "#" }
        if first == "آ" { return "ا" }
        return first.isLetter ? String(first).uppercased() : "#"
    }
}

enum MessageDirection: Hashable, Sendable {
    case incoming, outgoing
}

enum DeliveryStatus: Hashable, Sendable {
    case sending, sent, delivered, failed
    /// No answer from the phone: it may have been sent.
    case unconfirmed

    var isFailure: Bool { self == .failed || self == .unconfirmed }

    init(_ status: MessageStatus, isUnconfirmed: Bool) {
        self = switch status {
        case .sending: .sending
        case .sent: .sent
        case .delivered: .delivered
        case .failed: isUnconfirmed ? .unconfirmed : .failed
        }
    }
}

struct Message: Identifiable, Hashable, Sendable {
    let id: UUID
    var text: String
    var date: Date
    var direction: MessageDirection
    var status: DeliveryStatus
    /// Nil when the SIM is not in the phone any more.
    var sim: SimSlot?
    var cursor: MessageCursor?
    /// Of an MMS.
    var mms: MMSContent?
    /// In a group: who wrote it, in words and as an address.
    var sender: String?
    /// The last message of a conversation has no text.
    var kind: MMSKind?

    init(id: UUID = UUID(), text: String, date: Date, direction: MessageDirection, status: DeliveryStatus = .delivered, sim: SimSlot? = .one, cursor: MessageCursor? = nil) {
        self.id = id
        self.text = text
        self.date = date
        self.direction = direction
        self.status = status
        self.sim = sim
        self.cursor = cursor
    }

    /// The text, or what it has instead.
    var preview: String { text.isEmpty ? kind?.words ?? "" : text }

    /// A one-time code in an incoming message, in ASCII digits.
    var verificationCode: String? { direction == .incoming ? VerificationCode.find(in: text) : nil }
}

struct MessageThread: Identifiable, Hashable, Sendable {
    let id: UUID
    var contact: Contact?
    /// Phone number or sender ID ("MyBank").
    var address: String
    /// The messages themselves are read page by page (`ConversationModel`).
    var lastMessage: Message?
    var unreadCount: Int
    var isPinned: Bool
    var sim: SimSlot?
    /// The others of a group, as addresses and as names; empty for a conversation between two.
    var members: [String] = []
    var memberNames: [String] = []
    /// No notifications; calls are not affected.
    var isMuted = false

    init(id: UUID = UUID(), contact: Contact?, address: String, lastMessage: Message? = nil, unreadCount: Int = 0, isPinned: Bool = false, sim: SimSlot? = nil) {
        self.id = id
        self.contact = contact
        self.address = address
        self.lastMessage = lastMessage
        self.unreadCount = unreadCount
        self.isPinned = isPinned
        self.sim = sim
    }

    var isGroup: Bool { !members.isEmpty }

    var displayName: String {
        if isGroup { return memberNames.formatted(.list(type: .and, width: .narrow)) }
        return contact?.name ?? (address.isEmpty ? String(localized: "Unknown") : address)
    }

    var avatarKind: AvatarView.Kind {
        if isGroup { return .group }
        if contact != nil { return .person }
        return address.contains(where: \.isLetter) ? .service : .unknown
    }

    /// Sender IDs such as "MyBank" cannot be answered.
    var canReply: Bool { !isGroup && AddressMatcher.canReply(to: address) }
    var lastDate: Date { lastMessage?.date ?? .distantPast }
}

enum CallKind: Hashable, Sendable {
    case incoming, outgoing, missed, declined
    /// The phone has a kind that this version does not know.
    case other

    init(_ kind: CallLogKind) {
        self = switch kind {
        case .incoming: .incoming
        case .outgoing: .outgoing
        case .missed: .missed
        case .rejected, .blocked: .declined
        case .unknown: .other
        }
    }

    var symbol: String {
        switch self {
        case .incoming: "phone.arrow.down.left"
        case .outgoing: "phone.arrow.up.right"
        case .missed: "phone.arrow.down.left"
        case .declined: "phone.down"
        case .other: "phone"
        }
    }

    var title: LocalizedStringKey {
        switch self {
        case .incoming: "Incoming"
        case .outgoing: "Outgoing"
        case .missed: "Missed"
        case .declined: "Declined"
        case .other: "Call"
        }
    }
}

struct CallRecord: Identifiable, Hashable, Sendable {
    let id: UUID
    var contact: Contact?
    var number: String
    var date: Date
    var kind: CallKind
    var duration: TimeInterval
    /// Nil when the SIM is not in the phone any more.
    var sim: SimSlot?
    /// Consecutive calls folded into one row, like the iOS Phone app: newest first, this one included.
    var members: [CallSnapshot] = []
    var count: Int

    init(id: UUID = UUID(), contact: Contact?, number: String, date: Date, kind: CallKind, duration: TimeInterval = 0, sim: SimSlot? = .one, count: Int = 1) {
        self.id = id
        self.contact = contact
        self.number = number
        self.date = date
        self.kind = kind
        self.duration = duration
        self.sim = sim
        self.count = count
    }

    var displayName: String { contact?.name ?? (number.isEmpty ? String(localized: "Unknown") : number) }
    var avatarKind: AvatarView.Kind { contact == nil ? .unknown : .person }
    /// Withheld numbers cannot be called.
    var canCall: Bool { AddressMatcher.canReply(to: number) }

    /// Neighbours of the same person and of the same sort (missed or not) become one row.
    static func grouped(_ calls: [CallSnapshot], contact: (String) -> Contact?, sim: (Int) -> SimSlot?) -> [CallRecord] {
        var records: [CallRecord] = []
        for call in calls {
            let person = contact(call.address), kind = CallKind(call.kind)
            if let last = records.last, (last.kind == .missed) == (kind == .missed), !call.address.isEmpty,
               person.map({ $0.id == last.contact?.id }) ?? (last.contact == nil && AddressMatcher.same(last.number, call.address)),
               Calendar.current.isDate(last.members.last?.date ?? last.date, inSameDayAs: call.date) {
                records[records.count - 1].members.append(call)
                records[records.count - 1].count += 1
                continue
            }
            var record = CallRecord(
                id: call.id, contact: person, number: call.address, date: call.date, kind: kind, duration: TimeInterval(call.duration),
                sim: sim(call.subscriptionID)
            )
            record.members = [call]
            records.append(record)
        }
        return records
    }
}
