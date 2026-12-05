import Foundation
import SimBridgeProtocol
import SwiftData

/// What an MMS has beside its text. The row in `StoredMessage` with the same id is the bubble; MMS have numbers of their own on the phone, so
/// `phoneID` and `phoneDateMs` stay 0 there.
@Model
nonisolated final class StoredMMS {
    #Index<StoredMMS>([\.mmsID, \.dateMs], [\.dateMs], [\.messageID])

    @Attribute(.unique) var messageID: UUID
    /// Android's id among MMS; with the date it is the identity.
    var mmsID: Int
    var dateMs: Int
    var phoneThreadID: Int
    /// Empty when sent from the phone.
    var sender: String
    var subject: String
    var isTextCut: Bool
    var isNotDownloaded: Bool
    /// `[MMSPart]` as JSON.
    var parts: Data

    init(messageID: UUID, _ mms: PhoneMMS) {
        self.messageID = messageID
        mmsID = mms.id
        dateMs = mms.dateMs
        phoneThreadID = mms.threadID
        sender = mms.sender
        subject = mms.subject
        isTextCut = mms.isTextCut
        isNotDownloaded = mms.isNotDownloaded
        parts = (try? JSONEncoder().encode(mms.parts)) ?? Data()
    }
}

/// A conversation with several people. It has no address of its own.
@Model
nonisolated final class StoredGroup {
    @Attribute(.unique) var threadID: UUID
    var phoneThreadID: Int
    /// `[String]` as JSON: the others, as the phone names them.
    var members: Data

    init(threadID: UUID, phoneThreadID: Int) {
        self.threadID = threadID
        self.phoneThreadID = phoneThreadID
        members = Data()
    }
}

nonisolated struct MMSPart: Codable, Sendable, Hashable, Identifiable {
    var id: Int
    /// The sender's claim.
    var type: String
    /// 0: not known.
    var size: Int
    var name: String
    var hasThumbnail: Bool

    var isText: Bool { type.lowercased() == "text/plain" }
    var isPicture: Bool { type.lowercased().hasPrefix("image/") }
    var isMovie: Bool { type.lowercased().hasPrefix("video/") }
    var isSound: Bool { type.lowercased().hasPrefix("audio/") }
}

/// What a bubble shows beside its text.
nonisolated struct MMSContent: Sendable, Hashable {
    var id: Int
    var dateMs: Int
    var sender: String
    var subject: String
    var isTextCut: Bool
    var isNotDownloaded: Bool
    var parts: [MMSPart]

    /// Pictures and files. The text is in the message itself.
    var attachments: [MMSPart] { parts.filter { !$0.isText } }
    /// Where its files are kept here; Android may use the numbers of deleted ones again.
    func key(_ part: MMSPart) -> String { "\(dateMs)-\(id)-\(part.id)" }
}

/// In a word, for lists and notifications.
nonisolated enum MMSKind: Sendable, Hashable {
    case pictures(Int), movie, sound, file, notDownloaded, empty

    init(_ parts: [MMSPart], isNotDownloaded: Bool) {
        let parts = parts.filter { !$0.isText }
        self = if isNotDownloaded { .notDownloaded }
            else if parts.isEmpty { .empty }
            else if parts.allSatisfy(\.isPicture) { .pictures(parts.count) }
            else if parts.allSatisfy(\.isMovie) { .movie }
            else if parts.allSatisfy(\.isSound) { .sound } else { .file }
    }

    var words: String {
        switch self {
        case .pictures(1): String(localized: "Photo")
        case .pictures(let count): String(localized: "\(count) photos")
        case .movie: String(localized: "Video")
        case .sound: String(localized: "Audio message")
        case .file: String(localized: "Attachment")
        case .notDownloaded: String(localized: "Picture message, not downloaded")
        case .empty: String(localized: "Picture message")
        }
    }
}

/// An MMS as the phone describes it.
nonisolated struct PhoneMMS: Sendable, Equatable {
    var id: Int
    var threadID: Int
    var dateMs: Int
    var isOutgoing: Bool
    var status: MessageStatus = .delivered
    var subscriptionID = 0
    var sender: String
    var recipients: [String] = []
    var isGroup = false
    var subject = ""
    var text: String
    var isTextCut = false
    var isNotDownloaded = false
    var parts: [MMSPart] = []

    var date: Date { Date(timeIntervalSince1970: Double(dateMs) / 1000) }
    /// The other one of a conversation between two.
    var address: String { isOutgoing ? recipients.first ?? "" : sender }
    /// Everybody else, each once.
    var members: [String] {
        var members: [String] = []
        for address in (sender.isEmpty ? [] : [sender]) + recipients where !members.contains(where: { AddressMatcher.same($0, address) }) { members.append(address) }
        return members
    }
}

nonisolated extension PhoneMMS {
    /// Nil for one without a date, which has no place.
    init?(_ mms: SBMmsMessage) {
        guard mms.dateMs > 0, mms.dateMs < 1 << 52 else { return nil }
        let isOutgoing: Bool
        let status: MessageStatus
        switch mms.box {
        case .sent: (isOutgoing, status) = (true, .sent)
        case .outbox, .queued: (isOutgoing, status) = (true, .sending)
        case .failed: (isOutgoing, status) = (true, .failed)
        default: (isOutgoing, status) = (false, .delivered)
        }
        self.init(
            id: Int(mms.id), threadID: Int(mms.threadID), dateMs: Int(mms.dateMs), isOutgoing: isOutgoing, status: status,
            subscriptionID: Int(mms.subscriptionID), sender: isOutgoing ? "" : String(mms.from.prefix(100)), recipients: mms.to.prefix(100).map { String($0.prefix(100)) },
            isGroup: mms.group, subject: String(mms.subject.prefix(200)), text: String(mms.text.prefix(4000)), isTextCut: mms.textCut,
            isNotDownloaded: mms.notDownloaded, parts: mms.parts.prefix(30).map {
                MMSPart(id: Int($0.id), type: String($0.contentType.prefix(100)), size: Int(clamping: $0.size), name: String($0.name.prefix(200)), hasThumbnail: $0.thumbnail)
            }
        )
    }
}
