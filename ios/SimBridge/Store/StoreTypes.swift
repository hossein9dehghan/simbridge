import Foundation
import SimBridgeProtocol

/// An SMS as the phone describes it.
nonisolated struct PhoneSMS: Sendable, Equatable {
    var id: Int
    var threadID: Int
    var address: String
    var text: String
    var dateMs: Int
    var isOutgoing: Bool
    var status: MessageStatus
    var subscriptionID: Int

    var date: Date { Date(timeIntervalSince1970: Double(dateMs) / 1000) }
}

nonisolated extension PhoneSMS {
    init(_ sms: SBSmsMessage) {
        id = Int(sms.id)
        threadID = Int(sms.threadID)
        address = sms.address
        text = sms.body
        dateMs = Int(clamping: sms.dateMs)
        subscriptionID = Int(sms.subscriptionID)
        switch sms.box {
        case .sent:
            // Android keeps no delivery state in this box, so nothing more is claimed.
            (isOutgoing, status) = (true, .sent)
        case .outbox, .queued:
            (isOutgoing, status) = (true, .sending)
        case .failed:
            (isOutgoing, status) = (true, .failed)
        default:
            (isOutgoing, status) = (false, .delivered)
        }
    }
}

/// A place in a conversation.
nonisolated struct MessageCursor: Sendable, Hashable {
    var date: Date
    var order: Int
}

nonisolated struct MessageSnapshot: Sendable, Equatable, Identifiable {
    var id: UUID
    var threadID: UUID
    var date: Date
    var order: Int
    var text: String
    var isOutgoing: Bool
    var status: MessageStatus
    var isUnconfirmed: Bool
    var subscriptionID: Int
    var mms: MMSContent?

    var cursor: MessageCursor { MessageCursor(date: date, order: order) }
}

nonisolated struct ThreadSnapshot: Sendable, Equatable, Identifiable {
    var id: UUID
    var address: String
    var phoneThreadID: Int
    var lastDate: Date
    var lastText: String
    var lastIsOutgoing: Bool
    var lastStatus: MessageStatus
    var lastSubscriptionID: Int
    var hasMessages: Bool
    var unreadCount: Int
    var isPinned: Bool
    var isComplete: Bool
    /// The last message has no text.
    var lastKind: MMSKind?
    /// The others of a group; empty for a conversation between two.
    var members: [String] = []
    var isMuted = false
}

/// Part of a conversation, oldest first.
nonisolated struct MessagePage: Sendable, Equatable {
    var messages: [MessageSnapshot]
    var hasOlder: Bool
    var hasNewer: Bool
}

/// A message the user should be told about.
nonisolated struct IncomingNotice: Sendable, Equatable {
    var messageID: UUID
    var threadID: UUID
    var address: String
    var text: String
    /// Of an MMS.
    var kind: MMSKind?
    var isGroup = false
    var subscriptionID = 0
}

/// What to hand to the phone.
nonisolated struct OutgoingJob: Sendable, Equatable {
    var messageID: UUID
    var threadID: UUID
    var clientID: String
    var address: String
    var text: String
    var subscriptionID: Int
}
