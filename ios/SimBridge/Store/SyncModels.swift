import Foundation
import SwiftData

/// A row of the phone's call log. Its identity is the phone's id and date together.
@Model
nonisolated final class StoredCall {
    #Index<StoredCall>([\.dateMs], [\.phoneID, \.dateMs], [\.isNew])

    @Attribute(.unique) var id: UUID
    var phoneID: Int
    /// The beginning of the call, by the phone's clock.
    var dateMs: Int
    /// Empty when withheld.
    var address: String
    var durationSeconds: Int
    /// `CallLogKind`.
    var kind: Int
    var subscriptionID: Int
    /// A missed call that the user has not seen in the list.
    var isNew: Bool
    /// Removed from the list here. The row stays without its number, so that the phone's copy does not bring it back.
    var isRemoved: Bool

    init(_ call: PhoneCall, isNew: Bool) {
        id = UUID()
        phoneID = call.id
        dateMs = call.dateMs
        address = call.address
        durationSeconds = call.duration
        kind = call.kind.rawValue
        subscriptionID = call.subscriptionID
        self.isNew = isNew
        isRemoved = false
    }
}

@Model
nonisolated final class StoredContact {
    @Attribute(.unique) var lookupKey: String
    var name: String
    /// `[ContactNumber]` as JSON.
    var numbers: Data
    /// The full sync that brought or confirmed it.
    var generation: Int

    init(lookupKey: String, name: String, numbers: Data, generation: Int) {
        self.lookupKey = lookupKey
        self.name = name
        self.numbers = numbers
        self.generation = generation
    }
}

/// What the phone tells since it lets contacts be edited.
@Model
nonisolated final class StoredContactExtra {
    @Attribute(.unique) var lookupKey: String
    var isStarred: Bool
    /// Opaque, for EditContact. Empty: cannot be edited.
    var version: String
    /// `[ContactEmail]` as JSON.
    var emails: Data

    init(lookupKey: String) {
        self.lookupKey = lookupKey
        isStarred = false
        version = ""
        emails = Data()
    }
}

/// Apart from the contact, so that the list does not read every picture.
@Model
nonisolated final class StoredPhoto {
    @Attribute(.unique) var lookupKey: String
    var jpeg: Data

    init(lookupKey: String, jpeg: Data) {
        self.lookupKey = lookupKey
        self.jpeg = jpeg
    }
}

/// The raw values are stored.
nonisolated enum CallLogKind: Int, Sendable {
    case unknown = 0, incoming = 1, outgoing = 2, missed = 3, rejected = 4, blocked = 5
}

/// A row as the phone reports it.
nonisolated struct PhoneCall: Sendable, Equatable {
    var id: Int
    var address: String
    var dateMs: Int
    var duration = 0
    var kind: CallLogKind
    var subscriptionID = 0
}

/// A row as the app shows it.
nonisolated struct CallSnapshot: Sendable, Hashable, Identifiable {
    let id: UUID
    var address: String
    var date: Date
    var duration: Int
    var kind: CallLogKind
    var subscriptionID: Int
}

nonisolated struct ContactNumber: Codable, Sendable, Equatable, Hashable {
    var number: String
    /// E.164 when the phone knows it, otherwise its digits; empty for what cannot be compared.
    var normalized: String
    /// In the phone's words.
    var label: String
    /// The phone's row of it, and its kind in the protocol's words, if it has one of them.
    var rowID: Int?
    var kind: String?
}

nonisolated struct ContactEmail: Codable, Sendable, Equatable, Hashable {
    var address: String
    var label: String
    var rowID: Int?
    var kind: String?
}

/// A contact as the phone reports it.
nonisolated struct PhoneContact: Sendable, Equatable {
    var lookupKey: String
    var name: String
    var numbers: [ContactNumber]
    var photo: Data?
    var isDeleted = false
    var isStarred = false
    var emails: [ContactEmail] = []
    var version = ""
}

nonisolated struct ContactSnapshot: Sendable, Equatable, Hashable {
    let lookupKey: String
    var name: String
    var numbers: [ContactNumber]
    var isStarred = false
    var emails: [ContactEmail] = []
    /// Empty: cannot be edited.
    var version = ""
}

/// How far the contacts are synced. Saved together with the page that it covers.
nonisolated struct ContactProgress: Codable, Sendable, Equatable {
    /// Opaque, the phone's. Empty: start over.
    var token = ""
    /// Counts full syncs; contacts of an older one are dropped at the end of a full sync.
    var generation = 0
    /// A full sync has begun and not reached its last page.
    var isFull = false
    var finishedAt: Date?
    /// Favourites, e-mails and versions were asked for.
    var hasExtras: Bool?
}
