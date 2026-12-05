import Foundation
import SwiftData

/// Messages and calls for a backup, and out of one.
extension MessageStore {
    func backupThreads() throws -> [BackupThread] {
        let muted = try mutedThreads()
        return try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredThread> { $0.hasMessages }, sortBy: [SortDescriptor(\.lastDate)])).map {
            let threadID = $0.id
            let group = $0.key.hasPrefix("g:") ? try fetchOne(#Predicate<StoredGroup> { $0.threadID == threadID }) : nil
            return BackupThread(
                id: $0.id, address: $0.address, phoneID: group?.phoneThreadID ?? $0.phoneThreadID, isPinned: $0.isPinned, isComplete: $0.isComplete,
                members: group.map(Self.members), isMuted: muted.contains(threadID) ? true : nil
            )
        }
    }

    /// Oldest first. Removed ones are not there.
    func backupMessages(offset: Int, limit: Int) throws -> [BackupMessage] {
        var descriptor = FetchDescriptor(predicate: #Predicate<StoredMessage> { !$0.isRemoved }, sortBy: [SortDescriptor(\.date), SortDescriptor(\.order)])
        descriptor.fetchOffset = offset
        descriptor.fetchLimit = limit
        let rows = try modelContext.fetch(descriptor)
        let ids = rows.map(\.id)
        let mms = Dictionary(uniqueKeysWithValues: try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMMS> { ids.contains($0.messageID) })).map { ($0.messageID, $0) })
        return rows.map { row in
            BackupMessage(
                thread: row.threadID, date: row.date, order: row.order, text: row.text, isOutgoing: row.isOutgoing, status: row.status,
                subscription: row.subscriptionID, phoneID: row.phoneID, phoneDateMs: row.phoneDateMs,
                mms: mms[row.id].map {
                    let content = Self.content($0)
                    return .init(
                        id: $0.mmsID, dateMs: $0.dateMs, phoneThreadID: $0.phoneThreadID, sender: $0.sender, subject: $0.subject,
                        isTextCut: $0.isTextCut, isNotDownloaded: $0.isNotDownloaded, parts: content.parts
                    )
                }
            )
        }
    }

    func backupCalls() throws -> [BackupCall] {
        try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredCall> { !$0.isRemoved }, sortBy: [SortDescriptor(\.dateMs)])).map {
            BackupCall(phoneID: $0.phoneID, dateMs: $0.dateMs, address: $0.address, seconds: $0.durationSeconds, kind: $0.kind, subscription: $0.subscriptionID)
        }
    }

    /// Where each conversation of a backup goes: the one with the same address, or a new one.
    func restore(_ threads: [BackupThread], samePhone: Bool, now: Date = .now) throws -> [UUID: UUID] {
        try saving {
            if samePhone { try keepImported(through: now) }
            var places: [UUID: UUID] = [:]
            for record in threads {
                let thread: StoredThread
                if let members = record.members {
                    thread = try group(record, members, samePhone: samePhone)
                } else if record.address.isEmpty {
                    continue
                } else {
                    thread = try findOrCreateThread(record.address, phoneThreadID: 0)
                    if samePhone, thread.phoneThreadID == 0 { thread.phoneThreadID = record.phoneID }
                }
                if record.isPinned { thread.isPinned = true }
                if record.isMuted == true { try mute(true, thread.id) }
                if samePhone, record.isComplete, record.phoneID != 0, thread.phoneThreadID == record.phoneID { thread.isComplete = true }
                places[record.id] = thread.id
            }
            return places
        }
    }

    private func group(_ record: BackupThread, _ members: [String], samePhone: Bool) throws -> StoredThread {
        let groups = try modelContext.fetch(FetchDescriptor<StoredGroup>())
        // Groups are known by the phone's number of the conversation.
        let number = samePhone && record.phoneID != 0 ? record.phoneID : nil
        let known = groups.first { group in
            if let number { return group.phoneThreadID == number }
            return group.phoneThreadID == 0 && Self.members(group) == members
        }
        if let known, let thread = try thread(known.threadID) { return thread }
        let thread = StoredThread(address: "")
        thread.key = "g:\(number.map(String.init) ?? thread.id.uuidString)"
        modelContext.insert(thread)
        let group = StoredGroup(threadID: thread.id, phoneThreadID: number ?? 0)
        group.members = try JSONEncoder().encode(members)
        modelContext.insert(group)
        return thread
    }

    /// Never unread, never announced, and nothing is sent again. Returns how many were not here.
    /// - Parameter samePhone: Its numbers of messages still mean something; those of another phone do not.
    func restore(_ messages: [BackupMessage], places: [UUID: UUID], samePhone: Bool) throws -> Int {
        try saving {
            var added = 0
            var touched: Set<UUID> = []
            for record in messages {
                guard let threadID = places[record.thread], try !isKnown(record, in: threadID, samePhone: samePhone) else { continue }
                var status = MessageStatus(rawValue: record.status) ?? .delivered
                // It was on its way when the backup was made: nobody knows what became of it.
                let isUnconfirmed = record.isOutgoing && status == .sending
                if isUnconfirmed { status = .failed }
                let message = StoredMessage(
                    threadID: threadID, date: record.date, order: record.order, text: record.text, isOutgoing: record.isOutgoing, status: status,
                    subscriptionID: samePhone ? record.subscription : 0
                )
                message.isUnconfirmed = isUnconfirmed
                message.isAnnounced = true
                if samePhone {
                    message.phoneID = record.phoneID
                    message.phoneDateMs = record.phoneDateMs
                }
                modelContext.insert(message)
                if let mms = record.mms {
                    modelContext.insert(StoredMMS(messageID: message.id, PhoneMMS(
                        // Another phone does not have its pictures.
                        id: samePhone ? mms.id : 0, threadID: samePhone ? mms.phoneThreadID : 0, dateMs: mms.dateMs, isOutgoing: record.isOutgoing,
                        sender: mms.sender, subject: mms.subject, text: record.text, isTextCut: mms.isTextCut, isNotDownloaded: mms.isNotDownloaded,
                        parts: mms.parts.filter { samePhone || $0.isText }
                    )))
                }
                touched.insert(threadID)
                added += 1
            }
            for id in touched { if let thread = try thread(id) { try summarize(thread) } }
            return added
        }
    }

    private func isKnown(_ record: BackupMessage, in threadID: UUID, samePhone: Bool) throws -> Bool {
        if samePhone, let mms = record.mms {
            let id = mms.id, dateMs = mms.dateMs
            return try fetchOne(#Predicate<StoredMMS> { $0.mmsID == id && $0.dateMs == dateMs }) != nil
        }
        if samePhone, record.phoneID != 0 {
            let id = record.phoneID, dateMs = record.phoneDateMs
            if try fetchOne(#Predicate<StoredMessage> { $0.phoneID == id && $0.phoneDateMs == dateMs }) != nil { return true }
        }
        let from = record.date.addingTimeInterval(-0.002), to = record.date.addingTimeInterval(0.002), text = record.text, isOutgoing = record.isOutgoing
        return try fetchOne(#Predicate<StoredMessage> {
            $0.threadID == threadID && $0.date >= from && $0.date <= to && $0.isOutgoing == isOutgoing && $0.text == text && !$0.isRemoved
        }) != nil
    }

    func restore(_ calls: [BackupCall], samePhone: Bool) throws -> Int {
        try saving {
            var added = 0
            for record in calls {
                let phoneID = samePhone ? record.phoneID : 0, dateMs = record.dateMs, address = record.address
                let known = try fetchOne(#Predicate<StoredCall> { $0.dateMs == dateMs && ($0.phoneID == phoneID || $0.address == address) })
                guard known == nil else { continue }
                modelContext.insert(StoredCall(
                    PhoneCall(id: phoneID, address: address, dateMs: dateMs, duration: record.seconds, kind: CallLogKind(rawValue: record.kind) ?? .unknown, subscriptionID: samePhone ? record.subscription : 0),
                    isNew: false
                ))
                added += 1
            }
            return added
        }
    }
}
