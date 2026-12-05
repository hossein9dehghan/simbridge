import Foundation
import SwiftData

/// The messages on this iPhone. Every change is saved before its method returns, or throws and leaves nothing behind.
@ModelActor
actor MessageStore {
    static func container(_ configuration: ModelConfiguration) throws -> ModelContainer {
        try ModelContainer(for: StoredThread.self, StoredMessage.self, StoredValue.self, StoredCall.self, StoredContact.self, StoredPhoto.self, StoredMMS.self, StoredGroup.self, StoredContactExtra.self, configurations: configuration)
    }

    /// Off the main thread: a model actor works on the kind of thread that created it.
    @concurrent
    static func open(_ makeContainer: @Sendable () throws -> ModelContainer) async throws -> MessageStore {
        let store = MessageStore(modelContainer: try makeContainer())
        await store.configure()
        return store
    }

    @concurrent
    static func inMemory() async throws -> MessageStore {
        try await open { try container(ModelConfiguration(isStoredInMemoryOnly: true, cloudKitDatabase: .none)) }
    }

    private func configure() { modelContext.autosaveEnabled = false }

    func saving<Result>(_ body: () throws -> Result) throws -> Result {
        do {
            let result = try body()
            if modelContext.hasChanges { try modelContext.save() }
            return result
        } catch {
            modelContext.rollback()
            throw error
        }
    }

    private static func ms(_ date: Date) -> Int { Int((date.timeIntervalSince1970 * 1000).rounded()) }
    /// The order of messages the phone has not numbered yet: after everything it has.
    private static let localOrder = 1 << 52

    // MARK: - Messages from the phone

    enum Received: Sendable, Equatable {
        /// New, or stored but not announced yet: tell the user, then call ``markAnnounced(_:)``.
        case announce(IncomingNotice)
        /// Nothing to tell.
        case known(threadID: UUID?)
    }

    /// Stores a pushed message. A repeat is recognized by the phone's id and date.
    /// - Parameter reading: The conversation the user is looking at.
    /// - Parameter isAside: Blocked: nobody is told, and it is not unread.
    func receive(_ sms: PhoneSMS, reading: UUID?, isAside: Bool = false) throws -> Received {
        try saving {
            if isAside, !sms.isOutgoing {
                if let known = try message(for: sms) {
                    known.isAnnounced = true
                    return .known(threadID: known.threadID)
                }
                let thread = try findOrCreateThread(sms.address, phoneThreadID: sms.threadID)
                insert(sms, in: thread).isAnnounced = true
                try summarize(thread)
                return .known(threadID: thread.id)
            }
            if let known = try message(for: sms) {
                guard !known.isAnnounced, !known.isRemoved, !known.isOutgoing else { return .known(threadID: known.threadID) }
                guard let thread = try thread(known.threadID) else { return .known(threadID: nil) }
                // It came with the history first, or the app ended before it was announced.
                if !known.isUnread, thread.id != reading {
                    known.isUnread = true
                    try summarize(thread)
                }
                return .announce(IncomingNotice(messageID: known.id, threadID: thread.id, address: thread.address, text: known.text, subscriptionID: known.subscriptionID))
            }
            let thread = try findOrCreateThread(sms.address, phoneThreadID: sms.threadID)
            let message = insert(sms, in: thread)
            message.isUnread = !sms.isOutgoing && thread.id != reading
            try summarize(thread)
            if sms.isOutgoing {
                message.isAnnounced = true
                return .known(threadID: thread.id)
            }
            return .announce(IncomingNotice(messageID: message.id, threadID: thread.id, address: thread.address, text: message.text, subscriptionID: message.subscriptionID))
        }
    }

    func markAnnounced(_ id: UUID) throws {
        try saving { try message(id)?.isAnnounced = true }
    }

    struct HistoryResult: Sendable, Equatable {
        var changedThreads: Set<UUID> = []
        var added = 0
        /// Messages that were here already.
        var known = 0
    }

    /// Stores old messages. They are never unread: the user may have read them on the phone long ago.
    func addHistory(_ page: [PhoneSMS]) throws -> HistoryResult {
        try saving {
            var result = HistoryResult()
            var threads: [UUID: StoredThread] = [:]
            for sms in page {
                if let known = try message(for: sms) {
                    result.known += 1
                    guard !known.isRemoved else {
                        if known.phoneDateMs == 0 { known.phoneDateMs = sms.dateMs }
                        continue
                    }
                    if adopt(sms, into: known) {
                        threads[known.threadID] = try thread(known.threadID)
                    }
                    continue
                }
                let thread = try findOrCreateThread(sms.address, phoneThreadID: sms.threadID)
                guard sms.dateMs > thread.removedThroughMs else {
                    result.known += 1
                    continue
                }
                // Not announced: if the phone pushes it later, it still counts as new; see `receive`.
                insert(sms, in: thread)
                threads[thread.id] = thread
                result.added += 1
            }
            for thread in threads.values { try summarize(thread) }
            result.changedThreads = Set(threads.keys)
            return result
        }
    }

    func markComplete(_ threadID: UUID) throws {
        try saving { try thread(threadID)?.isComplete = true }
    }

    /// A report about a message sent from here. Returns its conversation, nil when the message is not known.
    func applyStatus(clientID: String, phoneID: Int, status: MessageStatus) throws -> UUID? {
        guard !clientID.isEmpty else { return nil }
        return try saving {
            guard let message = try fetchOne(#Predicate<StoredMessage> { $0.clientID == clientID && !$0.isRemoved }) else { return nil }
            message.isAccepted = true
            if phoneID > 0, message.phoneID == 0 {
                // The history may have brought the same message before this report.
                let text = message.text, id = message.id, threadID = message.threadID
                let twins = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> {
                    $0.phoneID == phoneID && $0.threadID == threadID && $0.isOutgoing && $0.text == text && $0.id != id && $0.clientID == ""
                }))
                message.phoneID = phoneID
                message.order = phoneID
                for twin in twins {
                    message.phoneDateMs = twin.phoneDateMs
                    message.date = twin.date
                    modelContext.delete(twin)
                }
            }
            let current = MessageStatus(rawValue: message.status) ?? .sending
            switch (current, status) {
            case (.sending, _), (.sent, .delivered), (.sent, .failed), (.failed, .sent), (.failed, .delivered):
                // From failed only when the failure was our own guess.
                if current == .failed, message.needsNewClientID { break }
                message.status = status.rawValue
                message.isUnconfirmed = false
                message.needsNewClientID = status == .failed
            case (.failed, .failed):
                message.isUnconfirmed = false
                message.needsNewClientID = true
            default:
                break
            }
            if let thread = try thread(message.threadID) { try summarize(thread) }
            return message.threadID
        }
    }

    // MARK: - Sending

    func addOutgoing(_ text: String, in threadID: UUID, subscriptionID: Int, now: Date) throws -> UUID? {
        try saving {
            // A group has no address to send to.
            guard let thread = try thread(threadID), !thread.address.isEmpty else { return nil }
            // Never above the message it answers, even when the two clocks differ.
            let date = thread.hasMessages ? max(now, thread.lastDate.addingTimeInterval(0.001)) : now
            let message = StoredMessage(
                threadID: threadID, date: date, order: Self.localOrder + Self.ms(now),
                text: text, isOutgoing: true, status: .sending, subscriptionID: subscriptionID
            )
            message.clientID = UUID().uuidString
            message.isAnnounced = true
            modelContext.insert(message)
            try summarize(thread)
            return message.id
        }
    }

    /// A text that the phone sends by itself at its time. Its copy may have come with the history already.
    func addScheduled(_ text: ScheduledText, now: Date) throws {
        try saving {
            let clientID = text.id, threadID = text.threadID, body = text.text
            guard try fetchOne(#Predicate<StoredMessage> { $0.clientID == clientID }) == nil, let thread = try thread(threadID) else { return }
            let from = text.sendAt.addingTimeInterval(-120)
            let copy = try modelContext.fetch(FetchDescriptor(
                predicate: #Predicate<StoredMessage> { $0.threadID == threadID && $0.isOutgoing && $0.clientID == "" && $0.text == body && $0.date >= from && !$0.isRemoved },
                sortBy: [SortDescriptor(\.date)]
            )).first
            if let copy {
                copy.clientID = clientID
                copy.isAccepted = true
                return
            }
            let date = min(now, max(text.sendAt, thread.hasMessages && thread.lastDate < now ? thread.lastDate.addingTimeInterval(0.001) : text.sendAt))
            let message = StoredMessage(
                threadID: threadID, date: date, order: Self.localOrder + Self.ms(date), text: body, isOutgoing: true, status: .sending, subscriptionID: text.subscriptionID
            )
            message.clientID = clientID
            message.isAccepted = true
            message.isAnnounced = true
            message.attemptedAt = now
            modelContext.insert(message)
            try summarize(thread)
        }
    }

    /// The phone has said something about it.
    func isAccepted(_ id: UUID) throws -> Bool { try message(id)?.isAccepted ?? true }

    /// Starts an attempt to send. Nil when the message is gone or needs no attempt.
    func beginAttempt(_ id: UUID, now: Date) throws -> OutgoingJob? {
        try saving {
            guard let message = try message(id), message.isOutgoing, !message.isRemoved, !message.clientID.isEmpty,
                  let thread = try thread(message.threadID) else { return nil }
            switch MessageStatus(rawValue: message.status) {
            case .sending: break
            case .failed:
                if message.needsNewClientID {
                    if message.phoneID > 0 { retire(message) }
                    message.clientID = UUID().uuidString
                    message.phoneID = 0
                    message.phoneDateMs = 0
                }
                message.needsNewClientID = false
                message.isAccepted = false
                message.isUnconfirmed = false
                message.status = MessageStatus.sending.rawValue
            default: return nil
            }
            message.attemptedAt = now
            try summarize(thread)
            return OutgoingJob(
                messageID: id, threadID: thread.id, clientID: message.clientID,
                address: AddressMatcher.cleaned(thread.address), text: message.text, subscriptionID: message.subscriptionID
            )
        }
    }

    /// A failed message that was not sent from here (the phone's own): sending it again makes a new message.
    func copyForRetry(_ id: UUID, now: Date) throws -> UUID? {
        guard let message = try message(id), message.isOutgoing, message.clientID.isEmpty, !message.isRemoved,
              // Not its pictures as a text.
              message.status == MessageStatus.failed.rawValue, try mms(id) == nil else { return nil }
        return try addOutgoing(message.text, in: message.threadID, subscriptionID: message.subscriptionID, now: now)
    }

    /// The phone took the message over.
    func markAccepted(_ id: UUID, clientID: String) throws {
        try saving {
            guard let message = try message(id), message.clientID == clientID else { return }
            message.isAccepted = true
        }
    }

    /// The attempt failed. Nothing changes if the phone reported on it in the meantime.
    /// - Parameter isUnconfirmed: No answer: the phone may have sent it.
    func markFailed(_ id: UUID, clientID: String, isUnconfirmed: Bool) throws -> UUID? {
        try saving {
            guard let message = try message(id), message.clientID == clientID, !message.isAccepted,
                  message.status == MessageStatus.sending.rawValue, let thread = try thread(message.threadID) else { return nil }
            message.status = MessageStatus.failed.rawValue
            message.isUnconfirmed = isUnconfirmed
            try summarize(thread)
            return thread.id
        }
    }

    func outgoing(clientID: String) throws -> OutgoingJob? {
        guard let message = try fetchOne(#Predicate<StoredMessage> { $0.clientID == clientID && !$0.isRemoved }),
              let thread = try thread(message.threadID) else { return nil }
        return OutgoingJob(
            messageID: message.id, threadID: thread.id, clientID: clientID, address: thread.address,
            text: message.text, subscriptionID: message.subscriptionID
        )
    }

    /// Messages whose attempt was interrupted, oldest first.
    func interrupted() throws -> [(id: UUID, clientID: String, attemptedAt: Date)] {
        let sending = MessageStatus.sending.rawValue
        let descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { $0.isOutgoing && $0.status == sending && !$0.isAccepted && $0.clientID != "" && !$0.isRemoved },
            sortBy: [SortDescriptor(\.date)]
        )
        return try modelContext.fetch(descriptor).map { ($0.id, $0.clientID, $0.attemptedAt) }
    }

    // MARK: - Conversations

    /// Pinned ones first, then the newest.
    func threads(limit: Int) throws -> [ThreadSnapshot] {
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredThread> { $0.hasMessages && !$0.isPinned },
            sortBy: [SortDescriptor(\.lastDate, order: .reverse)]
        )
        descriptor.fetchLimit = limit
        let pinned = try modelContext.fetch(FetchDescriptor(
            predicate: #Predicate<StoredThread> { $0.hasMessages && $0.isPinned },
            sortBy: [SortDescriptor(\.lastDate, order: .reverse)]
        ))
        let muted = try mutedThreads()
        return try (pinned + modelContext.fetch(descriptor)).map { try snapshot($0, muted) }
    }

    func thread(id: UUID) throws -> ThreadSnapshot? { try thread(id).map { try snapshot($0, mutedThreads()) } }

    /// The user has written in it.
    func hasOutgoing(_ threadID: UUID) throws -> Bool {
        try modelContext.fetchCount(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.threadID == threadID && $0.isOutgoing && !$0.isRemoved })) > 0
    }

    /// The conversation with this address, if there is one.
    func findThread(_ address: String) throws -> UUID? {
        let key = AddressMatcher.key(address)
        return try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredThread> { $0.key == key })).first { AddressMatcher.same($0.address, address) }?.id
    }

    func unreadCount() throws -> Int {
        try modelContext.fetchCount(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.isUnread && !$0.isRemoved }))
    }

    /// The conversation with this address. A new one is not in the list until it has a message.
    func openThread(_ address: String) throws -> UUID {
        try saving { try findOrCreateThread(AddressMatcher.cleaned(address), phoneThreadID: 0).id }
    }

    /// Conversations whose address or messages contain the text, as `SearchText` compares it. The database cannot compare like that, so
    /// the texts are read: the newest first, in parts.
    func search(_ text: String, limit: Int = 60) throws -> [ThreadSnapshot] {
        let query = SearchText.Query(text)
        var ids: Set<UUID> = []
        var found = 0
        var messages = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { !$0.isRemoved }, sortBy: [SortDescriptor(\.date, order: .reverse), SortDescriptor(\.order, order: .reverse)]
        )
        messages.propertiesToFetch = [\.text, \.threadID]
        messages.fetchLimit = Self.searchPart
        while found < 400 {
            try Task.checkCancellation()
            let part = try modelContext.fetch(messages)
            for message in part where query.isIn(message.text) {
                ids.insert(message.threadID)
                found += 1
            }
            guard part.count == Self.searchPart else { break }
            messages.fetchOffset = (messages.fetchOffset ?? 0) + Self.searchPart
        }
        let digits = AddressMatcher.digits(text)
        for thread in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredThread> { $0.hasMessages }))
        where query.isIn(thread.address) || (digits.count >= 3 && AddressMatcher.digits(thread.address).contains(digits)) {
            ids.insert(thread.id)
        }
        let threads = try ids.compactMap { try thread($0) }.filter(\.hasMessages)
        let muted = try mutedThreads()
        return try threads.sorted { $0.lastDate > $1.lastDate }.prefix(limit).map { try snapshot($0, muted) }
    }

    private static var searchPart: Int { 500 }

    /// Of a message that came in.
    func text(of id: UUID) throws -> String? { try message(id).flatMap { $0.isOutgoing || $0.isRemoved ? nil : $0.text } }

    /// Messages that contain the text, newest first, with the address of their conversation. Like `search`.
    func messages(containing text: String, limit: Int, notIn hidden: Set<UUID> = []) throws -> [(message: MessageSnapshot, address: String)] {
        let query = SearchText.Query(text)
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { !$0.isRemoved }, sortBy: [SortDescriptor(\.date, order: .reverse), SortDescriptor(\.order, order: .reverse)]
        )
        descriptor.fetchLimit = Self.searchPart
        var found: [(MessageSnapshot, String)] = []
        while found.count < limit {
            try Task.checkCancellation()
            let part = try modelContext.fetch(descriptor)
            for message in part where found.count < limit && query.isIn(message.text) && !hidden.contains(message.threadID) {
                if let thread = try thread(message.threadID) { found.append((Self.snapshot(message, nil), thread.address)) }
            }
            guard part.count == Self.searchPart else { break }
            descriptor.fetchOffset = (descriptor.fetchOffset ?? 0) + Self.searchPart
        }
        return found
    }

    /// True if there was something unread.
    func markRead(_ threadID: UUID) throws -> Bool {
        try saving {
            let unread = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.threadID == threadID && $0.isUnread }))
            guard !unread.isEmpty, let thread = try thread(threadID) else { return false }
            for message in unread { message.isUnread = false }
            try forgetWishes(unread.map(\.id))
            try summarize(thread)
            return true
        }
    }

    /// - Parameter count: How many of the newest messages.
    /// - Parameter isWish: The user wants it, whatever the phone says.
    func markUnread(_ threadID: UUID, count: Int = 1, isWish: Bool = false) throws {
        try saving {
            guard let thread = try thread(threadID) else { return }
            var descriptor = FetchDescriptor(
                predicate: #Predicate<StoredMessage> { $0.threadID == threadID && !$0.isRemoved },
                sortBy: [SortDescriptor(\.date, order: .reverse), SortDescriptor(\.order, order: .reverse)]
            )
            descriptor.fetchLimit = count
            let messages = try modelContext.fetch(descriptor)
            for message in messages { message.isUnread = true }
            if isWish { try addWishes(messages.map(\.id)) }
            try summarize(thread)
        }
    }

    func setPinned(_ isPinned: Bool, _ threadID: UUID) throws {
        try saving { try thread(threadID)?.isPinned = isPinned }
    }

    /// Deletes a conversation on this iPhone. The phone keeps its copy, and it does not come back from there.
    /// Returns the keys of its pictures here.
    @discardableResult
    func deleteThread(_ threadID: UUID) throws -> [String] {
        try saving {
            guard let thread = try thread(threadID) else { return [] }
            let messages = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> { $0.threadID == threadID && !$0.isRemoved }))
            let pictures = try emptyMMS(messages.map(\.id))
            for message in messages {
                thread.removedThroughMs = max(thread.removedThroughMs, message.phoneDateMs)
                message.isRemoved = true
                message.isUnread = false
                message.text = ""
            }
            thread.isPinned = false
            thread.lastText = ""
            try mute(false, threadID)
            try forgetWishes(messages.map(\.id))
            try summarize(thread)
            return pictures
        }
    }

    // MARK: - Pages

    /// The newest messages of a conversation.
    func latest(in threadID: UUID, limit: Int) throws -> MessagePage {
        try older(in: threadID, than: nil, limit: limit)
    }

    /// The messages before a place.
    func older(in threadID: UUID, than cursor: MessageCursor?, limit: Int) throws -> MessagePage {
        let date = cursor?.date ?? .distantFuture, order = cursor?.order ?? .max
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> {
                $0.threadID == threadID && !$0.isRemoved && ($0.date < date || ($0.date == date && $0.order < order))
            },
            sortBy: [SortDescriptor(\.date, order: .reverse), SortDescriptor(\.order, order: .reverse)]
        )
        descriptor.fetchLimit = limit + 1
        let rows = try modelContext.fetch(descriptor)
        return MessagePage(messages: try snapshots(rows.prefix(limit).reversed()), hasOlder: rows.count > limit, hasNewer: cursor != nil)
    }

    /// The messages from a place on, that one included.
    func newer(in threadID: UUID, from cursor: MessageCursor, limit: Int) throws -> MessagePage {
        let date = cursor.date, order = cursor.order
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> {
                $0.threadID == threadID && !$0.isRemoved && ($0.date > date || ($0.date == date && $0.order >= order))
            },
            sortBy: [SortDescriptor(\.date), SortDescriptor(\.order)]
        )
        descriptor.fetchLimit = limit + 1
        let rows = try modelContext.fetch(descriptor)
        return MessagePage(messages: try snapshots(Array(rows.prefix(limit))), hasOlder: false, hasNewer: rows.count > limit)
    }

    /// Where to continue in the phone's history of a conversation. Nil when the phone has nothing more.
    func historyPosition(_ threadID: UUID) throws -> (phoneThreadID: Int, beforeMs: Int)? {
        guard let thread = try thread(threadID), thread.phoneThreadID != 0, !thread.isComplete else { return nil }
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { $0.threadID == threadID && $0.phoneDateMs > 0 && !$0.isRemoved },
            sortBy: [SortDescriptor(\.phoneDateMs)]
        )
        descriptor.fetchLimit = 1
        guard let oldest = try modelContext.fetch(descriptor).first else {
            return thread.removedThroughMs > 0 ? nil : (thread.phoneThreadID, 0)
        }
        return (thread.phoneThreadID, oldest.phoneDateMs)
    }

    // MARK: - Values

    func value(_ name: String) throws -> Data? {
        try fetchOne(#Predicate<StoredValue> { $0.name == name })?.data
    }

    func setValue(_ data: Data, _ name: String) throws {
        try saving { try put(data, name) }
    }

    /// Inside `saving`.
    func put(_ data: Data, _ name: String) throws {
        if let stored = try fetchOne(#Predicate<StoredValue> { $0.name == name }) {
            if stored.data != data { stored.data = data }
        } else {
            modelContext.insert(StoredValue(name: name, data: data))
        }
    }

    /// Inside `saving`.
    func remove(_ name: String) throws {
        if let stored = try fetchOne(#Predicate<StoredValue> { $0.name == name }) { modelContext.delete(stored) }
    }

    /// Everything, for unpairing.
    func eraseAll() throws {
        try saving {
            try modelContext.fetch(FetchDescriptor<StoredMessage>()).forEach(modelContext.delete)
            try modelContext.fetch(FetchDescriptor<StoredThread>()).forEach(modelContext.delete)
            try modelContext.fetch(FetchDescriptor<StoredValue>()).forEach(modelContext.delete)
            try modelContext.fetch(FetchDescriptor<StoredMMS>()).forEach(modelContext.delete)
            try modelContext.fetch(FetchDescriptor<StoredGroup>()).forEach(modelContext.delete)
            try deleteSynced()
        }
    }

    // MARK: - Helpers

    func fetchOne<Model: PersistentModel>(_ predicate: Predicate<Model>) throws -> Model? {
        var descriptor = FetchDescriptor(predicate: predicate)
        descriptor.fetchLimit = 1
        return try modelContext.fetch(descriptor).first
    }

    func thread(_ id: UUID) throws -> StoredThread? { try fetchOne(#Predicate<StoredThread> { $0.id == id }) }
    func message(_ id: UUID) throws -> StoredMessage? { try fetchOne(#Predicate<StoredMessage> { $0.id == id }) }

    private func lastMessage(_ threadID: UUID) throws -> StoredMessage? {
        var descriptor = FetchDescriptor(
            predicate: #Predicate<StoredMessage> { $0.threadID == threadID && !$0.isRemoved },
            sortBy: [SortDescriptor(\.date, order: .reverse), SortDescriptor(\.order, order: .reverse)]
        )
        descriptor.fetchLimit = 1
        return try modelContext.fetch(descriptor).first
    }

    /// The stored copy of a message from the phone, also when it was sent from here and the phone's row is new to us.
    private func message(for sms: PhoneSMS) throws -> StoredMessage? {
        let id = sms.id, dateMs = sms.dateMs, text = sms.text
        guard id != 0 else {
            // No id: the content decides.
            let isOutgoing = sms.isOutgoing
            return try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> {
                $0.phoneDateMs == dateMs && $0.text == text && $0.isOutgoing == isOutgoing
            })).first { try thread($0.threadID).map { AddressMatcher.same($0.address, sms.address) } ?? false }
        }
        if let exact = try fetchOne(#Predicate<StoredMessage> { $0.phoneID == id && $0.phoneDateMs == dateMs }) { return exact }
        // Out of a backup of another phone, without numbers; this phone has it too.
        let date = sms.date, isOutgoing = sms.isOutgoing
        for copy in try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> {
            $0.date == date && $0.phoneID == 0 && $0.phoneDateMs == 0 && $0.clientID == "" && $0.isOutgoing == isOutgoing && $0.text == text && !$0.isRemoved
        })) where try mms(copy.id) == nil {
            if let thread = try thread(copy.threadID), AddressMatcher.same(thread.address, sms.address) { return copy }
        }
        guard sms.isOutgoing else { return nil }
        // Sent from here: the phone dates its copy itself.
        let limit: TimeInterval = 600
        let reported = try modelContext.fetch(FetchDescriptor(predicate: #Predicate<StoredMessage> {
            $0.phoneID == id && $0.isOutgoing && $0.clientID != "" && $0.phoneDateMs == 0
        }))
        if let match = reported.first(where: { $0.isRemoved || $0.text == text }) { return match }
        let candidates = try modelContext.fetch(FetchDescriptor(
            predicate: #Predicate<StoredMessage> {
                $0.phoneID == 0 && $0.isOutgoing && $0.clientID != "" && $0.phoneDateMs == 0 && $0.text == text && !$0.isRemoved
            },
            sortBy: [SortDescriptor(\.date)]
        ))
        return try candidates.first { candidate in
            guard candidate.status != MessageStatus.failed.rawValue || candidate.isUnconfirmed,
                  abs(candidate.date.timeIntervalSince(sms.date)) < limit,
                  let thread = try thread(candidate.threadID) else { return false }
            return AddressMatcher.same(thread.address, sms.address)
        }
    }

    /// Takes over what the phone knows better. True if something changed.
    private func adopt(_ sms: PhoneSMS, into message: StoredMessage) -> Bool {
        var changed = false
        if message.phoneDateMs == 0 || message.phoneID == 0 {
            message.phoneID = sms.id
            message.phoneDateMs = sms.dateMs
            message.date = sms.date
            message.order = sms.id
            changed = true
        }
        if sms.isOutgoing {
            let current = MessageStatus(rawValue: message.status) ?? .sending
            // Its own reports know more than the phone's box; this only fills a gap.
            if current == .sending || (current == .failed && message.isUnconfirmed), sms.status != current, sms.status != .sending {
                message.status = sms.status.rawValue
                message.isUnconfirmed = false
                message.isAccepted = true
                message.needsNewClientID = sms.status == .failed
                changed = true
            }
        }
        return changed
    }

    /// The phone keeps its row of the failed attempt; this keeps it out of the conversation.
    private func retire(_ message: StoredMessage) {
        let attempt = StoredMessage(
            threadID: message.threadID, date: message.date, order: message.order, text: "", isOutgoing: true,
            status: .failed, subscriptionID: message.subscriptionID
        )
        attempt.phoneID = message.phoneID
        attempt.phoneDateMs = message.phoneDateMs
        attempt.clientID = message.clientID
        attempt.isRemoved = true
        modelContext.insert(attempt)
    }

    @discardableResult
    private func insert(_ sms: PhoneSMS, in thread: StoredThread) -> StoredMessage {
        let message = StoredMessage(
            threadID: thread.id, date: sms.date, order: sms.id, text: sms.text, isOutgoing: sms.isOutgoing,
            status: sms.status, subscriptionID: sms.subscriptionID
        )
        message.phoneID = sms.id
        message.phoneDateMs = sms.dateMs
        modelContext.insert(message)
        return message
    }

    func findOrCreateThread(_ address: String, phoneThreadID: Int) throws -> StoredThread {
        let key = AddressMatcher.key(address)
        let candidates = try modelContext.fetch(FetchDescriptor(
            predicate: #Predicate<StoredThread> { $0.key == key },
            sortBy: [SortDescriptor(\.lastDate, order: .reverse)]
        )).filter { AddressMatcher.same($0.address, address) }
        if let thread = candidates.first(where: { phoneThreadID != 0 && $0.phoneThreadID == phoneThreadID }) ?? candidates.first {
            if phoneThreadID != 0, thread.phoneThreadID != phoneThreadID {
                thread.phoneThreadID = phoneThreadID
                thread.isComplete = false
            }
            // The international form is exact: from now on a number of another country is not mistaken for this one.
            if AddressMatcher.isInternational(address), !AddressMatcher.isInternational(thread.address) { thread.address = address }
            return thread
        }
        let thread = StoredThread(address: address)
        thread.phoneThreadID = phoneThreadID
        modelContext.insert(thread)
        return thread
    }

    /// Copies the last message into its conversation.
    func summarize(_ thread: StoredThread) throws {
        let id = thread.id
        thread.unreadCount = try modelContext.fetchCount(FetchDescriptor(predicate: #Predicate<StoredMessage> {
            $0.threadID == id && $0.isUnread && !$0.isRemoved
        }))
        guard let last = try lastMessage(id) else {
            thread.hasMessages = false
            thread.lastText = ""
            return
        }
        thread.hasMessages = true
        thread.lastDate = last.date
        // The list shows two lines (four at accessibility sizes).
        thread.lastText = String(last.text.prefix(300))
        thread.lastIsOutgoing = last.isOutgoing
        thread.lastStatus = last.status
        thread.lastSubscriptionID = last.subscriptionID
    }

    private func snapshot(_ thread: StoredThread, _ muted: Set<UUID>) throws -> ThreadSnapshot {
        let kind = try !thread.hasMessages || !thread.lastText.isEmpty ? nil : lastMessage(thread.id).flatMap { try mms($0.id) }
        return ThreadSnapshot(
            id: thread.id, address: thread.address, phoneThreadID: thread.phoneThreadID, lastDate: thread.lastDate,
            lastText: thread.lastText, lastIsOutgoing: thread.lastIsOutgoing,
            lastStatus: MessageStatus(rawValue: thread.lastStatus) ?? .delivered, lastSubscriptionID: thread.lastSubscriptionID,
            hasMessages: thread.hasMessages, unreadCount: thread.unreadCount, isPinned: thread.isPinned, isComplete: thread.isComplete,
            lastKind: kind.map { MMSKind(Self.content($0).parts, isNotDownloaded: $0.isNotDownloaded) }, members: thread.key.hasPrefix("g:") ? try members(of: thread.id) : [],
            isMuted: muted.contains(thread.id)
        )
    }

    private func snapshots(_ messages: [StoredMessage]) throws -> [MessageSnapshot] {
        let contents = try contents(of: messages)
        return messages.map { Self.snapshot($0, contents[$0.id]) }
    }

    private static func snapshot(_ message: StoredMessage, _ mms: MMSContent?) -> MessageSnapshot {
        MessageSnapshot(
            id: message.id, threadID: message.threadID, date: message.date, order: message.order, text: message.text,
            isOutgoing: message.isOutgoing, status: MessageStatus(rawValue: message.status) ?? .delivered,
            isUnconfirmed: message.isUnconfirmed, subscriptionID: message.subscriptionID, mms: mms
        )
    }
}
