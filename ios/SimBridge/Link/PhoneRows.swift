import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// Reading and deleting on both phones (rows.md): what was read or deleted on the Android phone is so here, and what the user reads or deletes here is
/// so there, where that is allowed. Nothing is deleted here for an answer that is not whole. Nothing here logs.
@Observable
final class PhoneRows {
    enum Access: Equatable, Sendable {
        case unknown, off
        /// Switched on, and Android's permission is missing.
        case notYet
        case on
    }

    struct Timing: Sendable {
        /// Much at once is deleted only if the phone says it again after this time.
        var doubt: Duration = .seconds(60)
        var request: Duration = .seconds(30)
        /// New rows are looked at so long after the first of them: the phone tells of a change only up to what it was asked about last.
        var settle: Duration = .seconds(2)
    }

    /// What a deletion on both phones came to.
    enum Outcome: Equatable, Sendable {
        case done
        /// So many are still on the Android phone, and here.
        case kept(Int)
        /// The answer got lost with the connection: it is asked again.
        case pending
        case notConnected, notAllowed, changed, busy, failed
    }

    nonisolated private struct Progress: Codable, Equatable {
        var throughID: Int64
        var stamp: UInt64
    }

    /// What belongs to one pairing.
    nonisolated static var storedValues: [String] { RowKind.allCases.map(Key.progress) + [Key.marks, Key.deletions] }

    nonisolated private enum Key {
        static func progress(_ kind: RowKind) -> String { "rows.\(kind.rawValue)" }
        static let marks = "readMarks"
        static let deletions = "rowDeletions"
    }

    static let checkPart = 400
    /// More than so many, and more than half, are much at once.
    static let many = 20

    private(set) var messages = Access.unknown
    private(set) var calls = Access.unknown
    /// Contacts may be edited there. Nil: not known.
    private(set) var contacts: Bool?
    /// The Android app does not know it yet.
    private(set) var needsUpdate = false
    /// What waits for the phone's word, as it is known here.
    private(set) var deleting: Set<UUID> = []

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let store: () async -> MessageStore?
    @ObservationIgnored private let timing: Timing
    @ObservationIgnored var patience: () async -> Void = {}
    /// Gone here, with their kind.
    @ObservationIgnored var onRemoved: (RowKind, [UUID], RowRemoval) async -> Void = { _, _, _ in }
    /// Read there: the messages and their conversations.
    @ObservationIgnored var onRead: ([UUID], Set<UUID>) async -> Void = { _, _ in }
    @ObservationIgnored var isConnected: () -> Bool = { true }
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var tasks: [RowKind: Task<Void, Never>] = [:]
    @ObservationIgnored private var again: Set<RowKind> = []
    @ObservationIgnored private var doubts: [RowKind: (rows: Set<RowRef>, at: ContinuousClock.Instant)] = [:]
    @ObservationIgnored private var recheck: [RowKind: Task<Void, Never>] = [:]
    @ObservationIgnored private var settling: [RowKind: Task<Void, Never>] = [:]
    @ObservationIgnored private var marks: [UUID: ReadBound] = [:]
    @ObservationIgnored private var told: [UUID: ReadBound] = [:]
    @ObservationIgnored private var marking: Task<Void, Never>?
    @ObservationIgnored private var deletions: [RowDeletion] = []
    @ObservationIgnored private var isLoaded = false
    @ObservationIgnored private var resending = false

    init(link: any LinkService, timing: Timing = Timing(), store: @escaping () async -> MessageStore?) {
        self.link = link
        self.timing = timing
        self.store = store
    }

    var isKnown: Bool { messages != .unknown }

    private func load() async {
        guard !isLoaded, let store = await store() else { return }
        isLoaded = true
        for (thread, bound) in (try? await store.decoded([UUID: ReadBound].self, Key.marks)).flatMap({ $0 }) ?? [:] where marks[thread] == nil { marks[thread] = bound }
        deletions = ((try? await store.decoded([RowDeletion].self, Key.deletions)).flatMap { $0 } ?? []) + deletions
        deletionsChanged()
    }

    /// On every new active session.
    func connected() {
        // Asked for again whatever it was: the phone may have been told otherwise meanwhile.
        told = [:]
        Task {
            await load()
            await ask()
            guard !needsUpdate else { return }
            flushMarks()
            await resend()
            for kind in RowKind.allCases { check(kind) }
        }
    }

    func reset() {
        for task in tasks.values { task.cancel() }
        for task in recheck.values { task.cancel() }
        for task in settling.values { task.cancel() }
        tasks = [:]
        recheck = [:]
        settling = [:]
        again = []
        doubts = [:]
        marks = [:]
        told = [:]
        deletions = []
        deletionsChanged()
        messages = .unknown
        calls = .unknown
        contacts = nil
        needsUpdate = false
        isLoaded = true
    }

    // MARK: - Whether it is allowed

    func ask() async {
        var envelope = SBEnvelope()
        envelope.phoneAccessRequest = SBPhoneAccessRequest()
        do {
            guard case .phoneAccess(let message) = try await link.request(envelope).payload else { return needsUpdate = true }
            apply(message)
        } catch LinkError.remote(.unsupported) {
            needsUpdate = true
        } catch {
            // The next connection asks.
        }
    }

    func receive(_ message: SBPhoneAccess, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        apply(message)
        flushMarks()
    }

    private func apply(_ message: SBPhoneAccess) {
        func access(_ state: SBPhoneAccess.State) -> Access {
            switch state {
            case .on: .on
            case .notYet: .notYet
            default: .off
            }
        }
        needsUpdate = false
        messages = access(message.messages)
        calls = access(message.calls)
        contacts = message.contacts
    }

    // MARK: - Read or deleted on the Android phone

    /// The phone says that there is something to ask about.
    func receive(_ message: SBRowsState) {
        guard let kind = RowKind(message.kind) else { return }
        check(kind)
    }

    /// New rows came from the phone. Until it is asked again it tells nothing of them, so it is asked again a moment later: once for a burst.
    func arrived(_ kind: RowKind) {
        guard settling[kind] == nil, !needsUpdate, isConnected() else { return }
        settling[kind] = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.settle)
            guard !Task.isCancelled, let self else { return }
            settling[kind] = nil
            if !needsUpdate, isConnected() { check(kind) }
        }
    }

    /// One at a time for each kind; what comes meanwhile leads to one more.
    private func check(_ kind: RowKind) {
        guard tasks[kind] == nil else {
            again.insert(kind)
            return
        }
        tasks[kind] = Task { [weak self] in
            await BackgroundTime.run("rows") { await self?.checkNow(kind) }
            guard !Task.isCancelled, let self else { return }
            tasks[kind] = nil
            if again.remove(kind) != nil { check(kind) }
        }
    }

    private func checkNow(_ kind: RowKind) async {
        guard let store = await store() else { return }
        let saved = (try? await store.decoded(Progress.self, Key.progress(kind))).flatMap { $0 }
        var envelope = SBEnvelope()
        envelope.rowsRequest.kind = kind.message
        envelope.rowsRequest.throughID = saved?.throughID ?? 0
        envelope.rowsRequest.stamp = saved?.stamp ?? 0
        guard let reply = try? await link.request(envelope, timeout: timing.request), case .rowsState(let state) = reply.payload, state.kind == kind.message, !Task.isCancelled else { return }
        // The same up to there: what came after was never looked at, and may be gone already.
        let isFinished = if state.same { await checkAll(kind, in: store, after: saved?.throughID ?? 0) } else { await checkAll(kind, in: store) }
        guard !Task.isCancelled else { return }
        if isFinished { try? await store.setValue((try? JSONEncoder().encode(Progress(throughID: state.throughID, stamp: state.stamp))) ?? Data(), Key.progress(kind)) }
        await checkUnread(kind, in: store)
    }

    /// True when the phone said of every row whether it is there, and what is gone went here.
    private func checkAll(_ kind: RowKind, in store: MessageStore, after: Int64? = nil) async -> Bool {
        guard var rows = try? await store.knownRows(kind) else { return false }
        if let after { rows.removeAll { Int64($0.ref.id) <= after } }
        var gone: [KnownRow] = []
        for start in stride(from: 0, to: rows.count, by: Self.checkPart) {
            let part = Array(rows[start..<min(start + Self.checkPart, rows.count)])
            guard let answer = await asked(kind, part) else { return false }
            gone += answer.gone.map { part[$0] }
        }
        guard !Task.isCancelled else { return false }
        if gone.count > Self.many, gone.count * 2 > rows.count {
            let refs = Set(gone.map(\.ref))
            // Only what was gone both times.
            guard let before = doubts[kind], before.rows.isSuperset(of: refs), ContinuousClock.now - before.at >= timing.doubt else {
                doubt(kind, refs)
                return false
            }
            doubts[kind] = nil
        } else {
            doubts[kind] = nil
        }
        guard !gone.isEmpty else { return true }
        return await remove(kind, gone.map(\.local), in: store)
    }

    private func doubt(_ kind: RowKind, _ rows: Set<RowRef>) {
        // The first time counts.
        if doubts[kind]?.rows.isSuperset(of: rows) != true { doubts[kind] = (rows, .now) }
        recheck[kind]?.cancel()
        recheck[kind] = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.doubt + .milliseconds(50))
            if !Task.isCancelled { self?.check(kind) }
        }
    }

    private func checkUnread(_ kind: RowKind, in store: MessageStore) async {
        guard let rows = try? await store.unreadRows(kind), !rows.isEmpty else { return }
        var read: [UUID] = []
        for start in stride(from: 0, to: rows.count, by: Self.checkPart) {
            let part = Array(rows[start..<min(start + Self.checkPart, rows.count)])
            guard let answer = await asked(kind, part) else { break }
            read += answer.read.map { part[$0].local }
        }
        guard !read.isEmpty, !Task.isCancelled, let threads = try? await store.markRead(messages: read), !threads.isEmpty else { return }
        await onRead(read, threads)
    }

    /// Places in `rows`. Nil when the answer cannot be used.
    private func asked(_ kind: RowKind, _ rows: [KnownRow]) async -> (gone: [Int], read: [Int])? {
        var envelope = SBEnvelope()
        envelope.rowsCheck.kind = kind.message
        envelope.rowsCheck.ids = rows.map { Int64($0.ref.id) }
        envelope.rowsCheck.datesMs = rows.map { UInt64($0.ref.dateMs) }
        guard let reply = try? await link.request(envelope, timeout: timing.request), case .rowsChecked(let answer) = reply.payload, !Task.isCancelled else { return nil }
        return Self.places(answer, kind, count: rows.count)
    }

    static func places(_ answer: SBRowsChecked, _ kind: RowKind, count: Int) -> (gone: [Int], read: [Int])? {
        let gone = answer.gone.map(Int.init), read = answer.read.map(Int.init)
        func isWhole(_ places: [Int]) -> Bool { places.allSatisfy { $0 < count } && zip(places, places.dropFirst()).allSatisfy { $0 < $1 } }
        guard answer.kind == kind.message, Int(answer.count) == count, isWhole(gone), isWhole(read), Set(gone).isDisjoint(with: read) else { return nil }
        return (gone, read)
    }

    private func remove(_ kind: RowKind, _ locals: [UUID], whole: UUID? = nil, in store: MessageStore) async -> Bool {
        if kind == .call {
            guard (try? await store.removeCalls(locals)) != nil else { return false }
            await onRemoved(kind, locals, RowRemoval())
        } else {
            guard let removal = try? await store.remove(messages: locals, whole: whole) else { return false }
            await onRemoved(kind, locals, removal)
        }
        return true
    }

    // MARK: - Read here

    /// The phone tells the other devices what is read here, also when it may not mark it read itself (several.md).
    @ObservationIgnored var relays = false

    /// The user has seen a conversation that far. The phone is told as soon as it can be.
    func seen(_ thread: UUID, through bound: ReadBound?) async {
        guard messages == .on || messages == .unknown || relays, !needsUpdate, let bound else { return }
        await load()
        guard bound != told[thread], bound != marks[thread] else { return }
        marks[thread] = bound
        await saveMarks()
        flushMarks()
    }

    private func saveMarks() async {
        guard let store = await store(), let data = try? JSONEncoder().encode(marks) else { return }
        try? await store.setValue(data, Key.marks)
    }

    private func flushMarks() {
        guard marking == nil, !marks.isEmpty, messages != .unknown else { return }
        marking = Task { [weak self] in
            await BackgroundTime.run("read") { await self?.sendMarks() }
            self?.marking = nil
        }
    }

    private func sendMarks() async {
        guard messages == .on || relays else {
            // Read here stays here.
            marks = [:]
            return await saveMarks()
        }
        await patience()
        while let (thread, bound) = marks.first {
            var envelope = SBEnvelope()
            envelope.markThreadRead.threadID = Int64(bound.phoneThreadID)
            if let sms = bound.sms { envelope.markThreadRead.sms = sms.message }
            if let mms = bound.mms { envelope.markThreadRead.mms = mms.message }
            do {
                _ = try await link.request(envelope)
            } catch LinkError.remote {
                // Refused: the next look at it is another wish.
            } catch {
                return // the next connection
            }
            told[thread] = bound
            if marks[thread] == bound { marks[thread] = nil }
            await saveMarks()
        }
    }

    // MARK: - Deleted here

    /// On both phones, after the user's yes. The phone first; here only what it has deleted.
    func delete(_ wishes: [RowDeletion], here: [UUID], kind: RowKind) async -> Outcome {
        await load()
        await patience()
        guard let store = await store() else { return .failed }
        var kept = 0
        for wish in wishes {
            deletions.append(wish)
            deletionsChanged()
            // Before it is sent: an answer that gets lost must not be forgotten.
            guard await saveDeletions() else {
                drop(wish)
                return .failed
            }
            let outcome = await send(wish, in: store)
            switch outcome {
            case .done: break
            case .kept(let count): kept += count
            default:
                return outcome
            }
        }
        let thread = wishes.lazy.compactMap(\.thread).first
        if !here.isEmpty { _ = await remove(kind, here, whole: thread, in: store) }
        return kept == 0 ? .done : .kept(kept)
    }

    private func send(_ wish: RowDeletion, in store: MessageStore) async -> Outcome {
        var envelope = SBEnvelope()
        envelope.deleteRows.clientID = wish.id
        envelope.deleteRows.kind = wish.kind.message
        envelope.deleteRows.rows = wish.rows.map(\.message)
        envelope.deleteRows.andOlder = wish.andOlder
        envelope.deleteRows.threadID = Int64(wish.phoneThreadID)
        let outcome: Outcome
        do {
            guard case .rowsDeleted(let answer) = try await link.request(envelope, timeout: timing.request).payload else { throw LinkError.remote(.unsupported) }
            let left = Set(answer.kept.map(Int.init))
            let gone: [UUID]
            if left.isEmpty {
                gone = wish.locals
            } else if wish.andOlder {
                // Not all of what stays may be named: the check finds out.
                gone = []
                check(wish.kind)
            } else {
                let still = try await store.locals(wish.locals, wish.kind, withPhoneIDs: left)
                gone = wish.locals.filter { !still.contains($0) }
            }
            // It is gone there. If it cannot be stored here, the next check finds it.
            if !gone.isEmpty { _ = await remove(wish.kind, gone, whole: left.isEmpty ? wish.thread : nil, in: store) }
            outcome = left.isEmpty ? .done : .kept(left.count)
        } catch LinkError.remote(let code) {
            switch code {
            case .permissionDenied: outcome = .notAllowed
            case .notFound:
                outcome = .changed
                check(wish.kind)
            case .busy: outcome = .busy
            default: outcome = .failed
            }
        } catch LinkError.notConnected {
            outcome = .notConnected
        } catch LinkError.connectionLost, LinkError.timedOut {
            return .pending // kept, and sent again with the same id
        } catch {
            outcome = .failed
        }
        drop(wish)
        _ = await saveDeletions()
        return outcome
    }

    /// Answers that got lost.
    private func resend() async {
        guard !resending, let store = await store() else { return }
        resending = true
        defer { resending = false }
        for wish in deletions {
            if await send(wish, in: store) == .pending { return }
        }
    }

    private func drop(_ wish: RowDeletion) {
        deletions.removeAll { $0.id == wish.id }
        deletionsChanged()
    }

    private func deletionsChanged() { deleting = Set(deletions.flatMap { $0.locals + ($0.thread.map { [$0] } ?? []) }) }

    private func saveDeletions() async -> Bool {
        guard let store = await store(), let data = try? JSONEncoder().encode(deletions) else { return false }
        return (try? await store.setValue(data, Key.deletions)) != nil
    }
}

nonisolated private extension RowKind {
    init?(_ kind: SBRowKind) {
        switch kind {
        case .sms: self = .sms
        case .mms: self = .mms
        case .call: self = .call
        default: return nil
        }
    }
}

nonisolated extension RowKind {
    var message: SBRowKind {
        switch self {
        case .sms: .sms
        case .mms: .mms
        case .call: .call
        }
    }
}

nonisolated extension RowRef {
    var message: SBRowRef {
        var ref = SBRowRef()
        ref.id = Int64(id)
        ref.dateMs = UInt64(max(0, dateMs))
        ref.address = address
        return ref
    }
}
