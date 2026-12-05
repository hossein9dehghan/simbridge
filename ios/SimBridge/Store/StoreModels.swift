import Foundation
import SwiftData

/// One conversation. The last message is copied here so that the list does not read every message.
@Model
nonisolated final class StoredThread {
    #Index<StoredThread>([\.key], [\.lastDate])

    @Attribute(.unique) var id: UUID
    var address: String
    /// `AddressMatcher.key`.
    var key: String
    /// Android's thread id; 0 until the phone told it.
    var phoneThreadID: Int
    var hasMessages: Bool
    var lastDate: Date
    var lastText: String
    var lastIsOutgoing: Bool
    var lastStatus: Int
    var lastSubscriptionID: Int
    var unreadCount: Int
    var isPinned: Bool
    /// The phone has nothing older.
    var isComplete: Bool
    /// History up to this moment (phone time) was deleted here and is not shown again.
    var removedThroughMs: Int

    init(id: UUID = UUID(), address: String) {
        self.id = id
        self.address = address
        key = AddressMatcher.key(address)
        phoneThreadID = 0
        hasMessages = false
        lastDate = .distantPast
        lastText = ""
        lastIsOutgoing = false
        lastStatus = MessageStatus.delivered.rawValue
        lastSubscriptionID = 0
        unreadCount = 0
        isPinned = false
        isComplete = false
        removedThroughMs = 0
    }
}

@Model
nonisolated final class StoredMessage {
    #Index<StoredMessage>([\.threadID, \.date], [\.phoneID], [\.clientID], [\.isUnread])

    @Attribute(.unique) var id: UUID
    var threadID: UUID
    var date: Date
    /// Second sort key after `date`.
    var order: Int
    var text: String
    var isOutgoing: Bool
    var status: Int
    var subscriptionID: Int
    /// Android's message id; 0 until the phone told it. Android can give the id of a deleted message to a new one.
    var phoneID: Int
    /// The phone's date of the message; 0 until the phone told it. Together with `phoneID` it identifies a message.
    var phoneDateMs: Int
    /// `client_message_id` of the current attempt; empty for messages that were not sent from here.
    var clientID: String
    /// The phone has answered for `clientID`.
    var isAccepted: Bool
    /// The phone gave up on `clientID`: another attempt needs a new id, because the phone sends each id at most once.
    var needsNewClientID: Bool
    /// Failed here without an answer: it may have been sent.
    var isUnconfirmed: Bool
    var attemptedAt: Date
    var isUnread: Bool
    /// Arrived as a new message and its notification was handled (history never is).
    var isAnnounced: Bool
    /// Deleted here. The row stays without text, so that the phone's copy does not bring it back.
    var isRemoved: Bool

    init(id: UUID = UUID(), threadID: UUID, date: Date, order: Int, text: String, isOutgoing: Bool, status: MessageStatus, subscriptionID: Int) {
        self.id = id
        self.threadID = threadID
        self.date = date
        self.order = order
        self.text = text
        self.isOutgoing = isOutgoing
        self.status = status.rawValue
        self.subscriptionID = subscriptionID
        phoneID = 0
        phoneDateMs = 0
        clientID = ""
        isAccepted = false
        needsNewClientID = false
        isUnconfirmed = false
        attemptedAt = .distantPast
        isUnread = false
        isAnnounced = false
        isRemoved = false
    }
}

/// Small single values: what the phone told last, and which phone it was.
@Model
nonisolated final class StoredValue {
    @Attribute(.unique) var name: String
    var data: Data

    init(name: String, data: Data) {
        self.name = name
        self.data = data
    }
}

/// The order matters: a status only moves forward.
nonisolated enum MessageStatus: Int, Sendable {
    case sending = 0, sent = 1, delivered = 2, failed = 3
}
