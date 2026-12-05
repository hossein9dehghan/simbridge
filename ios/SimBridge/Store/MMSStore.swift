import Foundation
import SwiftData

/// MMS of the phone, in the same conversations as its SMS (mms.md). Receiving only.
extension MessageStore {
    /// When its content comes under another id, the notice of it is at most so much older.
    private static var noticeMs: Int { 10 * 60 * 1000 }

    struct MMSResult: Sendable, Equatable {
        var notices: [IncomingNotice] = []
        var changed: Set<UUID> = []
        /// Files here that belong to nothing any more.
        var dropped: [String] = []
    }

    /// - Parameter isNews: Pushed by the phone: unread, and the user is told. What was pulled is history.
    /// - Parameter asides: Senders that are blocked: nobody is told.
    func addMMS(_ list: [PhoneMMS], isNews: Bool, reading: UUID?, asides: Set<String> = []) throws -> MMSResult {
        try saving {
            var result = MMSResult()
            for mms in list {
                let isAside = !mms.isGroup && asides.contains(mms.sender)
                if let known = try stored(mms) {
                    guard let message = try message(known.messageID), !message.isRemoved, let thread = try thread(message.threadID) else { continue }
                    if try update(known, message, mms) { result.changed.insert(thread.id) }
                    guard isNews, !mms.isOutgoing, !message.isAnnounced, !isAside else { continue }
                    if !message.isUnread, thread.id != reading {
                        message.isUnread = true
                        try summarize(thread)
                        result.changed.insert(thread.id)
                    }
                    result.notices.append(try notice(message, thread, mms))
                    continue
                }
                let thread = try findOrCreateThread(mms)
                // Deleted here.
                guard isNews || mms.dateMs > thread.removedThroughMs else { continue }
                if !mms.isNotDownloaded { try dropNotice(of: mms, &result) }
                let message = StoredMessage(
                    threadID: thread.id, date: mms.date, order: mms.id, text: mms.text, isOutgoing: mms.isOutgoing, status: mms.status,
                    subscriptionID: mms.subscriptionID
                )
                message.isUnread = isNews && !mms.isOutgoing && thread.id != reading && !isAside
                message.isAnnounced = mms.isOutgoing || isAside
                modelContext.insert(message)
                modelContext.insert(StoredMMS(messageID: message.id, mms))
                try summarize(thread)
                result.changed.insert(thread.id)
                if isNews, !mms.isOutgoing, !isAside { result.notices.append(try notice(message, thread, mms)) }
            }
            return result
        }
    }

    /// The whole text of one that came cut.
    func setText(_ text: String, ofMMS messageID: UUID) throws {
        try saving {
            guard let message = try message(messageID), !message.isRemoved, let mms = try mms(messageID) else { return }
            message.text = text
            mms.isTextCut = false
            if let thread = try thread(message.threadID) { try summarize(thread) }
        }
    }

    private func stored(_ mms: PhoneMMS) throws -> StoredMMS? {
        let id = mms.id, dateMs = mms.dateMs
        return try fetchOne(#Predicate<StoredMMS> { $0.mmsID == id && $0.dateMs == dateMs })
    }

    func mms(_ messageID: UUID) throws -> StoredMMS? { try fetchOne(#Predicate<StoredMMS> { $0.messageID == messageID }) }

    /// What can change: how far one went that the phone sends itself.
    private func update(_ known: StoredMMS, _ message: StoredMessage, _ mms: PhoneMMS) throws -> Bool {
        var changed = false
        if mms.isOutgoing, message.status != mms.status.rawValue {
            message.status = mms.status.rawValue
            if let thread = try thread(message.threadID) { try summarize(thread) }
            changed = true
        }
        return changed
    }

    private func dropNotice(of mms: PhoneMMS, _ result: inout MMSResult) throws {
        let threadID = mms.threadID, from = mms.dateMs - Self.noticeMs, to = mms.dateMs
        let notices = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> {
            $0.isNotDownloaded && $0.phoneThreadID == threadID && $0.dateMs >= from && $0.dateMs <= to
        }))
        // The newest of them: each content has one.
        guard let notice = notices.max(by: { $0.dateMs < $1.dateMs }) else { return }
        if let message = try message(notice.messageID) {
            let thread = try thread(message.threadID)
            modelContext.delete(message)
            if let thread {
                try summarize(thread)
                result.changed.insert(thread.id)
            }
        }
        modelContext.delete(notice)
    }

    private func findOrCreateThread(_ mms: PhoneMMS) throws -> StoredThread {
        guard mms.isGroup else { return try findOrCreateThread(mms.address, phoneThreadID: mms.threadID) }
        let phoneThreadID = mms.threadID
        let members = mms.members
        if let group = try fetchOne(#Predicate<StoredGroup> { $0.phoneThreadID == phoneThreadID }), let thread = try thread(group.threadID) {
            let data = try JSONEncoder().encode(Self.joined(Self.members(group), members))
            if group.members != data { group.members = data }
            return thread
        }
        let thread = StoredThread(address: "")
        // Never found by an address.
        thread.key = "g:\(phoneThreadID)"
        modelContext.insert(thread)
        let group = StoredGroup(threadID: thread.id, phoneThreadID: phoneThreadID)
        group.members = try JSONEncoder().encode(members)
        modelContext.insert(group)
        return thread
    }

    private static func joined(_ known: [String], _ new: [String]) -> [String] {
        known + new.filter { address in !known.contains { AddressMatcher.same($0, address) } }
    }

    static func members(_ group: StoredGroup) -> [String] { (try? JSONDecoder().decode([String].self, from: group.members)) ?? [] }

    func members(of threadID: UUID) throws -> [String] {
        try fetchOne(#Predicate<StoredGroup> { $0.threadID == threadID }).map(Self.members) ?? []
    }

    private func notice(_ message: StoredMessage, _ thread: StoredThread, _ mms: PhoneMMS) throws -> IncomingNotice {
        IncomingNotice(
            messageID: message.id, threadID: thread.id, address: mms.sender, text: message.text,
            kind: MMSKind(mms.parts, isNotDownloaded: mms.isNotDownloaded), isGroup: mms.isGroup, subscriptionID: mms.subscriptionID
        )
    }

    static func content(_ mms: StoredMMS) -> MMSContent {
        MMSContent(
            id: mms.mmsID, dateMs: mms.dateMs, sender: mms.sender, subject: mms.subject, isTextCut: mms.isTextCut, isNotDownloaded: mms.isNotDownloaded,
            parts: (try? JSONDecoder().decode([MMSPart].self, from: mms.parts)) ?? []
        )
    }

    /// By message.
    func contents(of messages: [StoredMessage]) throws -> [UUID: MMSContent] {
        let ids = messages.map(\.id)
        let found = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { ids.contains($0.messageID) }))
        return Dictionary(uniqueKeysWithValues: found.map { ($0.messageID, Self.content($0)) })
    }

    /// What stays of removed ones is their identity. Inside `saving`. Returns the keys of their files.
    func emptyMMS(_ messageIDs: [UUID]) throws -> [String] {
        var keys: [String] = []
        for mms in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { messageIDs.contains($0.messageID) })) {
            let content = Self.content(mms)
            keys += content.parts.map(content.key)
            mms.sender = ""
            mms.subject = ""
            mms.parts = Data()
        }
        return keys
    }
}
