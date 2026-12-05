import Foundation
import Observation

/// Messages and the call list in an encrypted file, and out of one (N-22). Pictures, contacts and settings are not in it: the phone has them.
/// The file goes only where the user puts it; until then it lies in the temporary folder, which is in no backup, encrypted already.
@Observable
final class Backup {
    struct Summary: Equatable, Sendable {
        var created: Date
        var messages: Int
        var calls: Int
        /// Made with the Android phone that is paired now.
        var isSamePhone: Bool
    }

    enum Problem: Equatable, Sendable { case notOurs, tooNew, cannotOpen, damaged, tooLarge, noRoom, notNow }

    private(set) var isWorking = false
    private(set) var problem: Problem?
    /// Ready to be shared.
    private(set) var file: URL?
    /// What a chosen file holds; nothing of it is here yet.
    private(set) var found: Summary?
    /// How many were not here before.
    private(set) var restored: BackupEnd?

    @ObservationIgnored private let store: () async -> MessageStore?
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored private let iterations: UInt32
    @ObservationIgnored private var reader: BackupReader?
    /// Messages came in.
    @ObservationIgnored var onRestored: () async -> Void = {}

    private static var folder: URL { URL.temporaryDirectory.appending(path: "Backup", directoryHint: .isDirectory) }
    nonisolated private static let part = 500
    nonisolated static let identityKey = "identity"
    nonisolated static let syncedKey = "syncedThrough"

    init(now: @escaping () -> Date = { .now }, iterations: UInt32 = BackupFile.iterations, store: @escaping () async -> MessageStore?) {
        self.now = now
        self.iterations = iterations
        self.store = store
    }

    /// The last one is gone with it.
    func make(passphrase: String) async {
        guard !isWorking else { return }
        begin()
        defer { isWorking = false }
        guard let store = await store() else { return problem = .notNow }
        let url = Self.folder.appending(path: "\(AppBrand.displayName) \(now().formatted(.iso8601.year().month().day())).\(BackupFile.fileExtension)")
        do {
            try? FileManager.default.removeItem(at: Self.folder)
            try FileManager.default.createDirectory(at: Self.folder, withIntermediateDirectories: true)
            try await Self.write(to: url, passphrase: passphrase, iterations: iterations, created: now(), store: store)
            file = url
        } catch {
            try? FileManager.default.removeItem(at: url)
            problem = .noRoom
        }
    }

    @concurrent nonisolated private static func write(to url: URL, passphrase: String, iterations: UInt32, created: Date, store: MessageStore) async throws {
        let writer = try BackupWriter(to: url, passphrase: passphrase, iterations: iterations)
        let encoder = BackupJSON.encoder()
        try writer.write(encoder.encode(BackupLine(head: BackupHead(created: created, phone: try await store.value(identityKey)))))
        var end = BackupEnd()
        for thread in try await store.backupThreads() {
            try writer.write(encoder.encode(BackupLine(thread: thread)))
            end.threads += 1
        }
        while true {
            let messages = try await store.backupMessages(offset: end.messages, limit: part)
            for message in messages { try writer.write(encoder.encode(BackupLine(message: message))) }
            end.messages += messages.count
            if messages.count < part { break }
        }
        for call in try await store.backupCalls() {
            try writer.write(encoder.encode(BackupLine(call: call)))
            end.calls += 1
        }
        try writer.write(encoder.encode(BackupLine(end: end)))
        try writer.finish()
    }

    /// Reads the whole file before anything of it counts.
    func open(_ url: URL, passphrase: String) async {
        guard !isWorking else { return }
        begin()
        defer { isWorking = false }
        let isScoped = url.startAccessingSecurityScopedResource()
        defer { if isScoped { url.stopAccessingSecurityScopedResource() } }
        do {
            // The right to read it ends with this call.
            let copy = Self.folder.appending(path: "import")
            try FileManager.default.createDirectory(at: Self.folder, withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: copy)
            try FileManager.default.copyItem(at: url, to: copy)
            let (reader, head, end) = try await Self.check(copy, passphrase: passphrase)
            self.reader = reader
            let phone = try? await store()?.value(Self.identityKey)
            found = Summary(created: head.created, messages: end.messages, calls: end.calls, isSamePhone: head.phone != nil && head.phone == phone)
        } catch {
            discard()
            problem = switch error as? BackupFile.Problem {
            case .notOurs: .notOurs
            case .tooNew: .tooNew
            case .cannotOpen: .cannotOpen
            case .tooLarge: .tooLarge
            case .damaged: .damaged
            case .cannotWrite: .noRoom
            case nil: error is DecodingError ? .damaged : .notOurs
            }
        }
    }

    @concurrent nonisolated private static func check(_ url: URL, passphrase: String) async throws -> (BackupReader, BackupHead, BackupEnd) {
        let reader = try BackupReader(url, passphrase: passphrase)
        let decoder = BackupJSON.decoder()
        var head: BackupHead?
        var end: BackupEnd?
        var count = BackupEnd()
        try await reader.lines { data in
            guard end == nil else { throw BackupFile.Problem.damaged }
            let line = try decoder.decode(BackupLine.self, from: data)
            if let first = line.head {
                guard head == nil else { throw BackupFile.Problem.damaged }
                guard first.version == 1 else { throw BackupFile.Problem.tooNew }
                head = first
                return
            }
            guard head != nil else { throw BackupFile.Problem.damaged }
            if line.thread != nil { count.threads += 1 }
            if line.message != nil { count.messages += 1 }
            if line.call != nil { count.calls += 1 }
            end = line.end
        }
        guard let head, let end, end == count else { throw BackupFile.Problem.damaged }
        return (reader, head, end)
    }

    /// After the user's yes. What is here already stays as it is; doing it twice changes nothing.
    func restore() async {
        guard !isWorking, let reader, let found else { return }
        begin()
        defer { isWorking = false }
        guard let store = await store() else { return problem = .notNow }
        do {
            restored = try await Self.restore(reader, samePhone: found.isSamePhone, into: store)
            await onRestored()
        } catch {
            problem = .notNow
        }
        discard()
    }

    @concurrent nonisolated private static func restore(_ reader: BackupReader, samePhone: Bool, into store: MessageStore) async throws -> BackupEnd {
        let decoder = BackupJSON.decoder()
        var added = BackupEnd()
        var threads: [BackupThread] = [], messages: [BackupMessage] = [], calls: [BackupCall] = []
        var places: [UUID: UUID] = [:]
        var newest = 0
        func flush() async throws {
            if !threads.isEmpty {
                places.merge(try await store.restore(threads, samePhone: samePhone)) { $1 }
                added.threads += threads.count
                threads = []
            }
            if !messages.isEmpty {
                newest = max(newest, messages.map(\.phoneDateMs).max() ?? 0)
                added.messages += try await store.restore(messages, places: places, samePhone: samePhone)
                messages = []
            }
            if !calls.isEmpty {
                added.calls += try await store.restore(calls, samePhone: samePhone)
                calls = []
            }
        }
        try await reader.lines { data in
            let line = try decoder.decode(BackupLine.self, from: data)
            // Conversations come before their messages.
            if let thread = line.thread { threads.append(thread) }
            if let message = line.message { messages.append(message) }
            if let call = line.call { calls.append(call) }
            if threads.count + messages.count + calls.count >= part { try await flush() }
        }
        try await flush()
        // What came to the phone since the backup is fetched from there: not only what the first sync of a fresh app brings.
        if samePhone, newest > 0 { try await store.setValue(Data(String(newest).utf8), syncedKey) }
        return added
    }

    /// The share sheet is closed, or the page.
    func discard() {
        file = nil
        found = nil
        reader = nil
        try? FileManager.default.removeItem(at: Self.folder)
    }

    private func begin() {
        isWorking = true
        problem = nil
        restored = nil
    }
}
