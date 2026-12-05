import Foundation
import SwiftData

/// The call log and the contacts of the phone, in the same protected file as the messages (sync.md).
extension MessageStore {
    private static var progressKey: String { "contactProgress" }

    // MARK: - Calls

    struct CallResult: Sendable, Equatable {
        /// Missed calls that were not here before and are new to the user.
        var newMissed: [CallSnapshot] = []
        var changed = false
    }

    /// Stores rows. Repeats are recognized by id and date and change nothing but what Android corrected.
    /// - Parameter newSince: Missed calls after this moment count as not seen; nil for history.
    func addCalls(_ calls: [PhoneCall], newSince: Date?) throws -> CallResult {
        try saving {
            var result = CallResult()
            for call in calls {
                let phoneID = call.id, dateMs = call.dateMs
                let known = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { $0.phoneID == phoneID && $0.dateMs == dateMs })).first
                if let known {
                    guard !known.isRemoved, known.durationSeconds != call.duration || known.kind != call.kind.rawValue || known.address != call.address else { continue }
                    known.durationSeconds = call.duration
                    known.kind = call.kind.rawValue
                    known.address = call.address
                    if call.kind != .missed { known.isNew = false }
                    result.changed = true
                    continue
                }
                let date = Date(timeIntervalSince1970: Double(dateMs) / 1000)
                let isNew = call.kind == .missed && newSince.map { date > $0 } == true
                let stored = StoredCall(call, isNew: isNew)
                modelContext.insert(stored)
                result.changed = true
                if isNew { result.newMissed.append(Self.snapshot(stored)) }
            }
            return result
        }
    }

    /// Nil when there is none: the first sync. Removed rows count too.
    func newestCallMs() throws -> Int? {
        var descriptor = FetchDescriptor<StoredCall>(sortBy: [SortDescriptor(\.dateMs, order: .reverse)])
        descriptor.fetchLimit = 1
        return try modelContext.fetch(descriptor).first?.dateMs
    }

    /// Newest first. Blocked ones are not shown.
    func calls(limit: Int) throws -> [CallSnapshot] {
        let blocked = CallLogKind.blocked.rawValue
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredCall> { !$0.isRemoved && $0.kind != blocked },
            sortBy: [SortDescriptor(\.dateMs, order: .reverse), SortDescriptor(\.phoneID, order: .reverse)]
        )
        descriptor.fetchLimit = limit
        return try modelContext.fetch(descriptor).map(Self.snapshot)
    }

    func call(_ id: UUID) throws -> CallSnapshot? {
        try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { $0.id == id && !$0.isRemoved })).first.map(Self.snapshot)
    }

    func newMissedCount() throws -> Int {
        try modelContext.fetchCount(FetchDescriptor(predicate: #Predicate<StoredCall> { $0.isNew && !$0.isRemoved }))
    }

    /// True if something changed.
    func markCallsSeen() throws -> Bool {
        try saving {
            let new = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { $0.isNew }))
            for call in new { call.isNew = false }
            return !new.isEmpty
        }
    }

    /// Not news: from somebody who is blocked.
    func markCallsSeen(_ ids: [UUID]) throws {
        try saving {
            for call in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { ids.contains($0.id) })) { call.isNew = false }
        }
    }

    func removeCalls(_ ids: [UUID]) throws {
        try saving {
            for call in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { ids.contains($0.id) })) {
                call.isRemoved = true
                call.isNew = false
                call.address = ""
            }
        }
    }

    private static func snapshot(_ call: StoredCall) -> CallSnapshot {
        CallSnapshot(
            id: call.id, address: call.address, date: Date(timeIntervalSince1970: Double(call.dateMs) / 1000),
            duration: call.durationSeconds, kind: CallLogKind(rawValue: call.kind) ?? .unknown, subscriptionID: call.subscriptionID
        )
    }

    // MARK: - Contacts

    func contactProgress() throws -> ContactProgress {
        try value(Self.progressKey).flatMap { try? JSONDecoder().decode(ContactProgress.self, from: $0) } ?? ContactProgress()
    }

    /// Stores a page and, with it, how far the sync is: never one without the other.
    /// - Parameter dropsOthers: The last page of a full sync: contacts that were not in it are gone.
    func applyContacts(_ page: [PhoneContact], progress: ContactProgress, dropsOthers: Bool) throws {
        try saving {
            for contact in page {
                let key = contact.lookupKey
                let known = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredContact> { $0.lookupKey == key })).first
                let photo = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredPhoto> { $0.lookupKey == key })).first
                let extra = try fetchOne(#Predicate<StoredContactExtra> { $0.lookupKey == key })
                if contact.isDeleted || contact.numbers.isEmpty {
                    if let known { modelContext.delete(known) }
                    if let photo { modelContext.delete(photo) }
                    if let extra { modelContext.delete(extra) }
                    continue
                }
                let numbers = try JSONEncoder().encode(contact.numbers)
                if let known {
                    known.name = contact.name
                    known.numbers = numbers
                    known.generation = progress.generation
                } else {
                    modelContext.insert(StoredContact(lookupKey: key, name: contact.name, numbers: numbers, generation: progress.generation))
                }
                if extra != nil || contact.isStarred || !contact.version.isEmpty || !contact.emails.isEmpty {
                    let extra = extra ?? StoredContactExtra(lookupKey: key)
                    if extra.modelContext == nil { modelContext.insert(extra) }
                    extra.isStarred = contact.isStarred
                    extra.version = contact.version
                    extra.emails = try JSONEncoder().encode(contact.emails)
                }
                switch (contact.photo, photo) {
                case (let new?, let old?): old.jpeg = new
                case (let new?, nil): modelContext.insert(StoredPhoto(lookupKey: key, jpeg: new))
                case (nil, let old?): modelContext.delete(old)
                case (nil, nil): break
                }
            }
            if dropsOthers {
                // What is inserted above is found too.
                let generation = progress.generation
                for contact in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredContact> { $0.generation != generation })) {
                    let key = contact.lookupKey
                    for photo in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredPhoto> { $0.lookupKey == key })) { modelContext.delete(photo) }
                    if let extra = try fetchOne(#Predicate<StoredContactExtra> { $0.lookupKey == key }) { modelContext.delete(extra) }
                    modelContext.delete(contact)
                }
            }
            try put(JSONEncoder().encode(progress), Self.progressKey)
        }
    }

    func setContactProgress(_ progress: ContactProgress) throws {
        try saving { try put(JSONEncoder().encode(progress), Self.progressKey) }
    }

    func contacts() throws -> [ContactSnapshot] {
        let extras = Dictionary(try modelContext.fetch(FetchDescriptor<StoredContactExtra>()).map { ($0.lookupKey, $0) }, uniquingKeysWith: { first, _ in first })
        return try modelContext.fetch(FetchDescriptor<StoredContact>()).map {
            var contact = ContactSnapshot(lookupKey: $0.lookupKey, name: $0.name, numbers: (try? JSONDecoder().decode([ContactNumber].self, from: $0.numbers)) ?? [])
            if let extra = extras[$0.lookupKey] {
                contact.isStarred = extra.isStarred
                contact.version = extra.version
                contact.emails = (try? JSONDecoder().decode([ContactEmail].self, from: extra.emails)) ?? []
            }
            return contact
        }
    }

    func photo(_ lookupKey: String) throws -> Data? {
        try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredPhoto> { $0.lookupKey == lookupKey })).first?.jpeg
    }

    func photoKeys() throws -> Set<String> {
        var descriptor = FetchDescriptor<StoredPhoto>()
        descriptor.propertiesToFetch = [\.lookupKey]
        return Set(try modelContext.fetch(descriptor).map(\.lookupKey))
    }

    // MARK: - Unpairing

    /// The phone or the user ended the pairing: what belongs to the phone's people goes, whatever happens to the messages.
    func eraseSynced() throws {
        try saving { try deleteSynced() }
    }

    func deleteSynced() throws {
        try modelContext.fetch(FetchDescriptor<StoredCall>()).forEach(modelContext.delete)
        try modelContext.fetch(FetchDescriptor<StoredContact>()).forEach(modelContext.delete)
        try modelContext.fetch(FetchDescriptor<StoredPhoto>()).forEach(modelContext.delete)
        try modelContext.fetch(FetchDescriptor<StoredContactExtra>()).forEach(modelContext.delete)
        try remove(Self.progressKey)
        for name in PhoneRows.storedValues { try remove(name) }
    }
}
