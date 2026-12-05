import Foundation
import SwiftData

/// What rows.md distinguishes.
nonisolated enum RowKind: String, Codable, Sendable, CaseIterable { case sms, mms, call }

/// How the phone knows a row: by its id and its date together.
nonisolated struct RowRef: Codable, Sendable, Hashable {
    var id: Int
    var dateMs: Int
    var address = ""
}

/// A row here that came from the phone.
nonisolated struct KnownRow: Sendable, Equatable {
    /// `StoredMessage` or `StoredCall`.
    var local: UUID
    var ref: RowRef
}

/// The newest received messages that the user has seen in a conversation.
nonisolated struct ReadBound: Codable, Sendable, Equatable {
    var phoneThreadID: Int
    var sms: RowRef?
    var mms: RowRef?
}

/// What is asked of the phone, kept until it has answered: the same wish has the same id.
nonisolated struct RowDeletion: Codable, Sendable, Equatable, Identifiable {
    var id = UUID().uuidString
    var kind: RowKind
    var rows: [RowRef]
    /// Everything up to the one row, also what is not here.
    var andOlder = false
    var phoneThreadID = 0
    /// What goes here when the phone has deleted it: by the phone's id, if it may still be there.
    var locals: [UUID] = []
    /// A conversation that goes as a whole.
    var thread: UUID?
}

nonisolated struct RowRemoval: Sendable, Equatable {
    var threads: Set<UUID> = []
    /// Keys of files of MMS that belong to nothing any more.
    var pictures: [String] = []
}

/// Reading and deleting on both phones (rows.md), and conversations without notifications.
extension MessageStore {
    private static var wishesKey: String { "unreadWishes" }
    private static var mutedKey: String { "mutedThreads" }
    private static var keptKey: String { "rowsKeptThrough" }

    // MARK: - What the phone has

    /// Everything of one kind that came from the phone and is not deleted here, by ascending id. Without what came out of a backup: it may be
    /// gone on the phone for long, and the user wanted it back.
    func knownRows(_ kind: RowKind) throws -> [KnownRow] {
        let kept = try decoded(Int.self, Self.keptKey) ?? 0
        let rows: [KnownRow]
        switch kind {
        case .sms:
            var descriptor = FetchDescriptor(predicate: #Predicate<StoredMessage> { !$0.isRemoved && $0.phoneID > 0 && $0.phoneDateMs > kept })
            descriptor.propertiesToFetch = [\.id, \.phoneID, \.phoneDateMs]
            rows = try modelContext.fetch(descriptor).map { KnownRow(local: $0.id, ref: RowRef(id: $0.phoneID, dateMs: $0.phoneDateMs)) }
        case .mms:
            let removed = Set(try removedMessages())
            var descriptor = FetchDescriptor(predicate: #Predicate<StoredMMS> { $0.mmsID > 0 && $0.dateMs > kept })
            descriptor.propertiesToFetch = [\.messageID, \.mmsID, \.dateMs]
            rows = try modelContext.fetch(descriptor).filter { !removed.contains($0.messageID) }.map { KnownRow(local: $0.messageID, ref: RowRef(id: $0.mmsID, dateMs: $0.dateMs)) }
        case .call:
            let descriptor = FetchDescriptor(predicate: #Predicate<StoredCall> { !$0.isRemoved && $0.phoneID > 0 && $0.dateMs > kept })
            rows = try modelContext.fetch(descriptor).map { KnownRow(local: $0.id, ref: RowRef(id: $0.phoneID, dateMs: $0.dateMs, address: $0.address)) }
        }
        return rows.sorted { ($0.ref.id, $0.ref.dateMs) < ($1.ref.id, $1.ref.dateMs) }
    }

    private func removedMessages() throws -> [UUID] {
        var descriptor = FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.isRemoved })
        descriptor.propertiesToFetch = [\.id]
        return try modelContext.fetch(descriptor).map(\.id)
    }

    /// Received and unread here, without those that the user marked unread.
    func unreadRows(_ kind: RowKind) throws -> [KnownRow] {
        guard kind != .call else { return [] }
        let wishes = Set(try decoded([UUID].self, Self.wishesKey) ?? [])
        let unread = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.isUnread && !$0.isRemoved && !$0.isOutgoing })).filter { !wishes.contains($0.id) }
        let rows: [KnownRow]
        if kind == .sms {
            rows = unread.filter { $0.phoneID > 0 && $0.phoneDateMs > 0 }.map { KnownRow(local: $0.id, ref: RowRef(id: $0.phoneID, dateMs: $0.phoneDateMs)) }
        } else {
            let ids = unread.map(\.id)
            rows = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { ids.contains($0.messageID) && $0.mmsID > 0 })).map {
                KnownRow(local: $0.messageID, ref: RowRef(id: $0.mmsID, dateMs: $0.dateMs))
            }
        }
        return rows.sorted { ($0.ref.id, $0.ref.dateMs) < ($1.ref.id, $1.ref.dateMs) }
    }

    /// What is imported now is not looked for on the phone. Inside `saving`.
    func keepImported(through date: Date) throws {
        try put(JSONEncoder().encode(Int(date.timeIntervalSince1970 * 1000)), Self.keptKey)
    }

    // MARK: - Read

    /// Read on the Android phone. Returns the conversations that changed.
    func markRead(messages ids: [UUID]) throws -> Set<UUID> {
        try saving {
            var threads: Set<UUID> = []
            for id in ids {
                guard let message = try message(id), message.isUnread else { continue }
                message.isUnread = false
                threads.insert(message.threadID)
            }
            try forgetWishes(ids)
            for id in threads { if let thread = try thread(id) { try summarize(thread) } }
            return threads
        }
    }

    /// Received and unread here in the phone's conversation `phoneThreadID`, neither newer nor of a larger id than what another device read (several.md).
    /// Without those that the user wants unread here.
    func unread(inPhoneThread phoneThreadID: Int, sms: RowRef?, mms: RowRef?) throws -> [UUID] {
        let wishes = Set(try decoded([UUID].self, Self.wishesKey) ?? [])
        var found: [UUID] = []
        if let sms {
            let threads = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredThread> { $0.phoneThreadID == phoneThreadID })).map(\.id)
            let id = sms.id, date = sms.dateMs
            found += try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { threads.contains($0.threadID) && $0.isUnread && !$0.isRemoved && !$0.isOutgoing }))
                .filter { $0.phoneID > 0 && $0.phoneID <= id && $0.phoneDateMs > 0 && $0.phoneDateMs <= date }.map(\.id)
        }
        if let mms {
            let id = mms.id, date = mms.dateMs
            let read = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { $0.phoneThreadID == phoneThreadID }))
                .filter { $0.mmsID > 0 && $0.mmsID <= id && $0.dateMs <= date }.map(\.messageID)
            found += try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { read.contains($0.id) && $0.isUnread && !$0.isRemoved && !$0.isOutgoing })).map(\.id)
        }
        return found.filter { !wishes.contains($0) }
    }

    /// The newest received messages here. Nil when the phone has none of them.
    func readBound(_ threadID: UUID) throws -> ReadBound? {
        guard let thread = try thread(threadID) else { return nil }
        var sms = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { $0.threadID == threadID && !$0.isOutgoing && !$0.isRemoved && $0.phoneID > 0 && $0.phoneDateMs > 0 },
            sortBy: [SortDescriptor(\.phoneDateMs, order: .reverse), SortDescriptor(\.phoneID, order: .reverse)]
        )
        sms.fetchLimit = 1
        let newest = try modelContext.fetch(sms).first
        let mms = try newestMMS(in: threadID, received: true)
        let phoneThreadID = newest != nil && thread.phoneThreadID > 0 ? thread.phoneThreadID : mms?.phoneThreadID ?? 0
        guard phoneThreadID > 0, newest != nil || mms != nil else { return nil }
        return ReadBound(
            phoneThreadID: phoneThreadID, sms: newest.map { RowRef(id: $0.phoneID, dateMs: $0.phoneDateMs) },
            mms: mms.flatMap { $0.phoneThreadID == phoneThreadID ? RowRef(id: $0.mmsID, dateMs: $0.dateMs) : nil }
        )
    }

    private func newestMMS(in threadID: UUID, received: Bool) throws -> StoredMMS? {
        let messages = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> {
            $0.threadID == threadID && !$0.isRemoved && $0.phoneID == 0 && $0.clientID == "" && (!received || !$0.isOutgoing)
        })).map(\.id)
        return try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { messages.contains($0.messageID) && $0.mmsID > 0 })).max { ($0.dateMs, $0.mmsID) < ($1.dateMs, $1.mmsID) }
    }

    /// The user wants these unread, whatever the phone says. Inside `saving`.
    func addWishes(_ ids: [UUID]) throws {
        let known = try decoded([UUID].self, Self.wishesKey) ?? []
        try put(JSONEncoder().encode(Array((known + ids.filter { !known.contains($0) }).suffix(1000))), Self.wishesKey)
    }

    /// Inside `saving`.
    func forgetWishes(_ ids: [UUID]) throws {
        guard let known = try decoded([UUID].self, Self.wishesKey), !known.isEmpty else { return }
        let gone = Set(ids), left = known.filter { !gone.contains($0) }
        if left.count != known.count { try put(JSONEncoder().encode(left), Self.wishesKey) }
    }

    // MARK: - Deleting

    /// Messages that are gone, here or on the phone. Their identity stays, without content, so that no repeat brings them back.
    /// - Parameter whole: A conversation that goes as a whole: what is older than them does not come either.
    @discardableResult
    func remove(messages ids: [UUID], whole: UUID? = nil) throws -> RowRemoval {
        try saving {
            var removal = RowRemoval(pictures: try emptyMMS(ids))
            for id in ids {
                guard let message = try message(id), !message.isRemoved else { continue }
                if whole == message.threadID, let thread = try thread(message.threadID) { thread.removedThroughMs = max(thread.removedThroughMs, message.phoneDateMs) }
                message.isRemoved = true
                message.isUnread = false
                message.text = ""
                removal.threads.insert(message.threadID)
            }
            try forgetWishes(ids)
            for id in removal.threads {
                guard let thread = try thread(id) else { continue }
                try summarize(thread)
                if !thread.hasMessages { thread.isPinned = false }
            }
            return removal
        }
    }

    /// What has to be asked of the phone to delete these, and what it never had.
    func deletions(of messages: [UUID]) throws -> (there: [RowDeletion], here: [UUID]) {
        var sms: [KnownRow] = [], mms: [KnownRow] = [], here: [UUID] = []
        let contents = Dictionary(uniqueKeysWithValues: try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { messages.contains($0.messageID) })).map { ($0.messageID, $0) })
        for id in messages {
            guard let message = try message(id), !message.isRemoved else { continue }
            if let content = contents[id] {
                if content.mmsID > 0 { mms.append(KnownRow(local: id, ref: RowRef(id: content.mmsID, dateMs: content.dateMs))) } else { here.append(id) }
            } else if message.phoneID > 0, message.phoneDateMs > 0 {
                sms.append(KnownRow(local: id, ref: RowRef(id: message.phoneID, dateMs: message.phoneDateMs, address: try thread(message.threadID)?.address ?? "")))
            } else {
                here.append(id)
            }
        }
        return (Self.deletions(.sms, sms) + Self.deletions(.mms, mms), here)
    }

    /// Of the calls, likewise.
    func deletions(ofCalls calls: [UUID]) throws -> (there: [RowDeletion], here: [UUID]) {
        let found = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { calls.contains($0.id) && !$0.isRemoved }))
        let there = found.filter { $0.phoneID > 0 }.map { KnownRow(local: $0.id, ref: RowRef(id: $0.phoneID, dateMs: $0.dateMs, address: $0.address)) }
        return (Self.deletions(.call, there), found.filter { $0.phoneID <= 0 }.map(\.id))
    }

    private static var deletionPart: Int { 100 }

    private static func deletions(_ kind: RowKind, _ rows: [KnownRow]) -> [RowDeletion] {
        stride(from: 0, to: rows.count, by: deletionPart).map { start in
            let part = rows[start..<min(start + deletionPart, rows.count)]
            return RowDeletion(kind: kind, rows: part.map(\.ref), locals: part.map(\.local))
        }
    }

    /// A whole conversation, up to the newest that is here.
    func deletions(ofThread threadID: UUID) throws -> (there: [RowDeletion], here: [UUID]) {
        guard let thread = try thread(threadID) else { return ([], []) }
        let all = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.threadID == threadID && !$0.isRemoved }))
        let ids = all.map(\.id)
        let mms = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { ids.contains($0.messageID) && $0.mmsID > 0 }))
        let isMMS = Set(mms.map(\.messageID))
        let sms = all.filter { $0.phoneID > 0 && $0.phoneDateMs > 0 }
        var there: [RowDeletion] = []
        if thread.phoneThreadID > 0, let newest = sms.max(by: { ($0.phoneDateMs, $0.phoneID) < ($1.phoneDateMs, $1.phoneID) }) {
            there.append(RowDeletion(
                kind: .sms, rows: [RowRef(id: newest.phoneID, dateMs: newest.phoneDateMs, address: thread.address)], andOlder: true, phoneThreadID: thread.phoneThreadID,
                locals: sms.map(\.id), thread: threadID
            ))
        } else if !sms.isEmpty {
            // The phone's number of the conversation is not known (from a backup, or nothing new came since): each message it has, by its own id.
            var parts = Self.deletions(.sms, sms.map { KnownRow(local: $0.id, ref: RowRef(id: $0.phoneID, dateMs: $0.phoneDateMs, address: thread.address)) })
            // As a whole only where one answer covers all of it.
            if parts.count == 1 { parts[0].thread = threadID }
            there += parts
        }
        if let newest = mms.filter({ $0.phoneThreadID > 0 }).max(by: { ($0.dateMs, $0.mmsID) < ($1.dateMs, $1.mmsID) }) {
            there.append(RowDeletion(
                kind: .mms, rows: [RowRef(id: newest.mmsID, dateMs: newest.dateMs)], andOlder: true, phoneThreadID: newest.phoneThreadID,
                locals: mms.filter { $0.phoneThreadID == newest.phoneThreadID }.map(\.messageID), thread: threadID
            ))
        }
        let covered = Set(there.flatMap(\.locals))
        return (there, ids.filter { !covered.contains($0) && (there.isEmpty || !isMMS.contains($0)) })
    }

    /// The whole call log, up to the newest that is here.
    func deletionOfAllCalls() throws -> (there: [RowDeletion], here: [UUID]) {
        let all = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { !$0.isRemoved }))
        let known = all.filter { $0.phoneID > 0 }
        guard let newest = known.max(by: { ($0.dateMs, $0.phoneID) < ($1.dateMs, $1.phoneID) }) else { return ([], all.map(\.id)) }
        let there = RowDeletion(kind: .call, rows: [RowRef(id: newest.phoneID, dateMs: newest.dateMs, address: newest.address)], andOlder: true, locals: known.map(\.id))
        return ([there], all.filter { $0.phoneID <= 0 }.map(\.id))
    }

    /// Of these, the ones with such an id on the phone.
    func locals(_ ids: [UUID], _ kind: RowKind, withPhoneIDs phoneIDs: Set<Int>) throws -> Set<UUID> {
        guard !phoneIDs.isEmpty else { return [] }
        switch kind {
        case .sms: return Set(try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { ids.contains($0.id) })).filter { phoneIDs.contains($0.phoneID) }.map(\.id))
        case .mms: return Set(try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { ids.contains($0.messageID) })).filter { phoneIDs.contains($0.mmsID) }.map(\.messageID))
        case .call: return Set(try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { ids.contains($0.id) })).filter { phoneIDs.contains($0.phoneID) }.map(\.id))
        }
    }

    // MARK: - Conversations without notifications

    func mutedThreads() throws -> Set<UUID> { Set(try decoded([UUID].self, Self.mutedKey) ?? []) }

    func isMuted(_ threadID: UUID) throws -> Bool { try mutedThreads().contains(threadID) }

    func setMuted(_ isMuted: Bool, _ threadID: UUID) throws {
        try saving { try mute(isMuted, threadID) }
    }

    /// Inside `saving`.
    func mute(_ isMuted: Bool, _ threadID: UUID) throws {
        var muted = try mutedThreads()
        guard isMuted ? muted.insert(threadID).inserted : muted.remove(threadID) != nil else { return }
        try put(JSONEncoder().encode(muted.sorted { $0.uuidString < $1.uuidString }), Self.mutedKey)
    }

    func decoded<Value: Decodable>(_ type: Value.Type, _ name: String) throws -> Value? {
        try value(name).flatMap { try? JSONDecoder().decode(type, from: $0) }
    }
}
