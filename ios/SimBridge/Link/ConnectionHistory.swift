import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// What happened to the connection, for the next problem that nobody can watch: times and kinds of events only. No number,
/// name, address, content, key or network is ever in it. On this iPhone only, until the user shares it.
nonisolated struct HistoryEntry: Codable, Equatable, Sendable, Identifiable {
    enum Kind: Codable, Equatable, Sendable {
        case launched(inBackground: Bool)
        case foreground, background
        /// Run by iOS for a background refresh.
        case refresh(connected: Bool)
        case mode(String)
        case bluetoothOn, bluetoothOff
        case connected
        case disconnected(String)
        case restored
        /// Seconds.
        case woken(Int)
        case sessionOpened(String)
        case sessionClosed(String, String)
        case soundOpened(String)
        case soundClosed(String)
        /// Where to, and why.
        case soundMoved(String, String)
        case messagesMoved(String)
        case checked(String, answered: Bool)
    }

    var id = UUID()
    var date: Date
    var kind: Kind

    private enum CodingKeys: String, CodingKey { case date = "t", kind = "k" }
}

nonisolated extension HistoryEntry.Kind {
    init(_ event: LinkHistoryEvent) {
        func name(_ kind: TransportKind) -> String { kind == .tcp ? "wifi" : "bluetooth" }
        self = switch event {
        case .bluetoothOn: .bluetoothOn
        case .bluetoothOff: .bluetoothOff
        case .connected: .connected
        case .disconnected(let reason): .disconnected(reason.rawValue)
        case .restored: .restored
        case .woken(let after): .woken(Int(after / .seconds(1)))
        case .sessionOpened(let kind): .sessionOpened(name(kind))
        case .sessionClosed(let kind, let reason): .sessionClosed(name(kind), "\(reason)")
        case .soundOpened(let kind): .soundOpened(name(kind))
        case .soundClosed(let kind): .soundClosed(name(kind))
        case .soundMoved(let kind, let reason): .soundMoved(name(kind), reason.rawValue)
        case .messagesMoved(let kind): .messagesMoved(name(kind))
        case .checked(let kind, let answered): .checked(name(kind), answered: answered)
        }
    }

    /// For sharing, the same in every language.
    var code: String {
        switch self {
        case .launched(let inBackground): "app launched\(inBackground ? " in background" : "")"
        case .foreground: "app foreground"
        case .background: "app background"
        case .refresh(let connected): "background refresh, \(connected ? "connected" : "not connected")"
        case .mode(let mode): "mode \(mode)"
        case .bluetoothOn: "bluetooth on"
        case .bluetoothOff: "bluetooth off"
        case .connected: "bluetooth connected"
        case .disconnected(let reason): "bluetooth disconnected, \(reason)"
        case .restored: "restored by iOS"
        case .woken(let seconds): "woken after \(seconds) s"
        case .sessionOpened(let kind): "session open, \(kind)"
        case .sessionClosed(let kind, let reason): "session closed, \(kind), \(reason)"
        case .soundOpened(let kind): "sound open, \(kind)"
        case .soundClosed(let kind): "sound closed, \(kind)"
        case .soundMoved(let kind, let reason): "sound moved to \(kind), \(reason)"
        case .messagesMoved(let kind): "messages moved to \(kind)"
        case .checked(let kind, let answered): "checked \(kind), \(answered ? "answered" : "no answer")"
        }
    }
}

/// The last 300 events, in memory and in one protected file.
actor ConnectionHistory {
    static let capacity = 300

    private let file: URL?
    private var entries: [HistoryEntry] = []
    private var isLoaded = false
    /// Cleared while the file could not be read: what is in it must not come back.
    private var ignoresFile = false
    private let now: @Sendable () -> Date

    /// - Parameter file: Nil keeps it in memory.
    init(file: URL?, now: @escaping @Sendable () -> Date = { .now }) {
        self.file = file
        self.now = now
    }

    static var standard: URL { URL.applicationSupportDirectory.appending(path: "History/connection.json") }

    func add(_ kind: HistoryEntry.Kind) {
        load()
        entries.append(HistoryEntry(date: now(), kind: kind))
        trim()
        save()
    }

    /// Oldest first.
    func all() -> [HistoryEntry] {
        load()
        return entries
    }

    func clear() {
        entries = []
        ignoresFile = true
        isLoaded = true
        save()
    }

    /// Plain text for a report.
    func text(app: String, system: String) -> String {
        load()
        let format = Date.ISO8601FormatStyle(includingFractionalSeconds: true, timeZone: .current)
        return (["Connection history, app \(app), iOS \(system)"] + entries.map { "\($0.date.formatted(format))  \($0.kind.code)" }).joined(separator: "\n") + "\n"
    }

    private func trim() {
        if entries.count > Self.capacity { entries.removeFirst(entries.count - Self.capacity) }
    }

    /// Before the first unlock after a restart the file cannot be read: what happens until then is kept in memory and put behind it later.
    private func load() {
        guard !isLoaded, let file else { return }
        guard FileManager.default.fileExists(atPath: file.path) else { return isLoaded = true }
        guard let data = try? Data(contentsOf: file) else { return }
        isLoaded = true
        guard !ignoresFile, let saved = try? JSONDecoder().decode([HistoryEntry].self, from: data) else { return }
        entries = saved + entries
        trim()
    }

    private func save() {
        guard isLoaded || ignoresFile, let file, let data = try? JSONEncoder().encode(entries) else { return }
        var directory = file.deletingLastPathComponent()
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: StoreLocation.protection])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? directory.setResourceValues(values)
        try? data.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }
}
