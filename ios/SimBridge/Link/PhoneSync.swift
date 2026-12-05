import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// The call log and the contacts of the phone (sync.md). The phone is the only source; nothing is written back.
/// Nothing here logs: not a number, not a name.
final class PhoneSync {
    /// What the phone lets this iPhone see.
    enum Access: Equatable, Sendable { case unknown, allowed, denied }

    static let firstLimit = 200
    static let limit = 100
    static let largestLimit = 1000
    /// The date is a call's beginning, so a call may have come into the log after a newer one.
    static let overlapMs = 10 * 60 * 1000
    static let contactsEvery: TimeInterval = 24 * 3600
    /// A bound against a phone that never ends: 60 contacts in each.
    private static let contactPages = 2000
    private static let largestPhoto = 8 * 1024

    private let link: any LinkService
    /// Nil when nobody needs the result any more.
    private let store: () async -> MessageStore?
    private let now: () -> Date

    private(set) var calls = Access.unknown { didSet { if oldValue != calls { onAccess() } } }
    private(set) var contacts = Access.unknown { didSet { if oldValue != contacts { onAccess() } } }
    var onAccess: () -> Void = {}
    /// After a change is stored.
    var onCalls: (MessageStore.CallResult) -> Void = { _ in }
    var onContacts: () -> Void = {}
    /// Missed calls after this are new to the user.
    var seenUntil: () async -> Date = { .distantPast }

    private var task: Task<Void, Never>?
    private var session: UInt64?
    private var isPullingContacts = false

    init(link: any LinkService, now: @escaping () -> Date, store: @escaping () async -> MessageStore?) {
        self.link = link
        self.now = now
        self.store = store
    }

    /// On every new active session: what was missed, and the phone then sends what is new by itself.
    func opened(_ session: UInt64) {
        guard session != self.session else { return }
        self.session = session
        let before = task
        before?.cancel()
        task = Task {
            await before?.value
            guard !Task.isCancelled else { return }
            await BackgroundTime.run("calls") { await pullCalls() }
            guard !Task.isCancelled else { return }
            await BackgroundTime.run("contacts") { await pullContacts() }
        }
    }

    /// The pairing is over.
    func reset() {
        task?.cancel()
        task = nil
        session = nil
        calls = .unknown
        contacts = .unknown
    }

    // MARK: - Calls

    private func pullCalls() async {
        guard let store = await store() else { return }
        let newest: Int?
        do { newest = try await store.newestCallMs() } catch { return }
        let since = newest.map { max(0, $0 - Self.overlapMs) } ?? 0
        var limit = newest == nil ? Self.firstLimit : Self.limit
        while !Task.isCancelled {
            var envelope = SBEnvelope()
            envelope.callLogSyncRequest.sinceDateMs = UInt64(since)
            envelope.callLogSyncRequest.limit = UInt32(limit)
            let page: SBCallLogPage
            do {
                guard case .callLogPage(let answer) = try await link.request(envelope).payload else { return }
                page = answer
            } catch LinkError.remote(.permissionDenied) {
                return calls = .denied
            } catch {
                return
            }
            calls = .allowed
            let rows = Self.rows(page)
            // History is not news.
            let newSince = newest == nil ? nil : await seenUntil()
            guard let result = try? await store.addCalls(rows, newSince: newSince) else { return }
            if result.changed { onCalls(result) }
            // Older ones are in the window, and a page cannot be continued: a larger one.
            guard newest != nil, page.hasMore_p, limit < Self.largestLimit, !rows.isEmpty else { return }
            limit = min(limit * 3, Self.largestLimit)
        }
    }

    /// Rows that the phone pushes after a call. Throws when they could not be stored: then they must not be acknowledged.
    func ingest(_ page: SBCallLogPage) async throws {
        guard let store = await store() else { throw CancellationError() }
        let result = try await store.addCalls(Self.rows(page), newSince: await seenUntil())
        if result.changed { onCalls(result) }
    }

    private static func rows(_ page: SBCallLogPage) -> [PhoneCall] {
        page.entries.prefix(largestLimit).compactMap { entry in
            guard entry.dateMs > 0, entry.dateMs < 1 << 52 else { return nil }
            let kind: CallLogKind = switch entry.type {
            case .incoming: .incoming
            case .outgoing: .outgoing
            case .missed: .missed
            case .rejected: .rejected
            case .blocked: .blocked
            default: .unknown
            }
            return PhoneCall(
                id: Int(entry.id), address: String(entry.address.prefix(64)), dateMs: Int(entry.dateMs), duration: Int(entry.durationS),
                kind: kind, subscriptionID: Int(entry.subscriptionID)
            )
        }
    }

    // MARK: - Contacts

    /// What changed, now: somebody waits for it.
    func refreshContacts() async { await pullContacts(isWanted: true) }

    private func pullContacts(isWanted: Bool = false) async {
        guard let store = await store() else { return }
        guard var progress = try? await store.contactProgress() else { return }
        // What the phone tells now and did not before: once from the beginning.
        if !progress.token.isEmpty, !progress.isFull, progress.hasExtras != true { progress.startOver() }
        let isDue = isWanted || progress.token.isEmpty || progress.isFull || progress.finishedAt.map { abs(now().timeIntervalSince($0)) >= Self.contactsEvery } ?? true
        guard isDue, !isPullingContacts else { return }
        isPullingContacts = true
        defer { isPullingContacts = false }
        var hasRestarted = false
        if progress.token.isEmpty, !progress.isFull { progress.startOver() }
        for _ in 0..<Self.contactPages where !Task.isCancelled {
            var envelope = SBEnvelope()
            envelope.contactsSyncRequest.sinceToken = progress.token
            let page: SBContactsPage
            do {
                guard case .contactsPage(let answer) = try await link.request(envelope).payload else { return }
                page = answer
            } catch LinkError.remote(.invalidArgument) where !progress.token.isEmpty && !hasRestarted {
                // The phone has forgotten what this token covers.
                hasRestarted = true
                progress.startOver()
                guard (try? await store.setContactProgress(progress)) != nil else { return }
                continue
            } catch LinkError.remote(.permissionDenied) {
                return contacts = .denied
            } catch {
                return
            }
            contacts = .allowed
            let isLast = !page.hasMore_p
            let before = progress.token
            if !page.nextToken.isEmpty { progress.token = page.nextToken }
            let dropsOthers = isLast && progress.isFull
            if isLast {
                progress.isFull = false
                progress.finishedAt = now()
            }
            guard (try? await store.applyContacts(Self.contacts(page), progress: progress, dropsOthers: dropsOthers)) != nil else { return }
            onContacts()
            // Without a new token the same page would come again.
            if isLast || progress.token == before { return }
        }
    }

    /// Changes that the phone pushes. False: there is no token, so they cannot be used, and the phone should wait until it is asked.
    func ingest(_ page: SBContactsPage) async throws -> Bool {
        guard let store = await store() else { throw CancellationError() }
        var progress = try await store.contactProgress()
        guard !progress.token.isEmpty else { return false }
        // While a sync runs, its own token must not be passed over: what is still to come would be missed.
        let moves = !isPullingContacts && !progress.isFull
        if moves, !page.nextToken.isEmpty { progress.token = page.nextToken }
        try await store.applyContacts(Self.contacts(page), progress: progress, dropsOthers: false)
        onContacts()
        if page.hasMore_p, moves {
            progress.finishedAt = nil
            try await store.setContactProgress(progress)
            Task { await pullContacts() }
        }
        return true
    }

    private static func contacts(_ page: SBContactsPage) -> [PhoneContact] {
        page.contacts.prefix(500).filter { !$0.lookupKey.isEmpty }.map { contact in
            let numbers = contact.numbers.prefix(40).filter { !$0.number.isEmpty }.map {
                ContactNumber(
                    number: String($0.number.prefix(64)), normalized: String($0.normalized.prefix(64)), label: String($0.label.prefix(64)),
                    rowID: $0.id > 0 ? Int($0.id) : nil, kind: $0.kind.isEmpty ? nil : String($0.kind.prefix(16))
                )
            }
            let emails = contact.emails.prefix(20).filter { !$0.address.isEmpty }.map {
                ContactEmail(address: String($0.address.prefix(200)), label: String($0.label.prefix(64)), rowID: $0.id > 0 ? Int($0.id) : nil, kind: $0.kind.isEmpty ? nil : String($0.kind.prefix(16)))
            }
            let name = contact.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
            let photo = contact.thumbnailJpeg
            return PhoneContact(
                lookupKey: contact.lookupKey, name: name.isEmpty ? numbers.first?.number ?? "" : String(name.prefix(200)), numbers: numbers,
                photo: photo.isEmpty || photo.count > largestPhoto ? nil : photo, isDeleted: contact.deleted,
                isStarred: contact.starred, emails: emails, version: String(contact.version.prefix(100))
            )
        }
    }
}

nonisolated extension ContactProgress {
    mutating func startOver() {
        token = ""
        generation += 1
        isFull = true
        hasExtras = true
    }
}
