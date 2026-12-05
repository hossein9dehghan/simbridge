import Foundation

/// What other apps shared with this one, in the folder that the app and its share extension have together. The extension only puts files
/// here; the app takes them when it runs.
nonisolated struct ShareInbox: Sendable {
    struct Item: Sendable, Equatable {
        let folder: URL
        let file: URL
        var name: String
        var type: String
        var date: Date
    }

    private struct Info: Codable {
        var name: String
        var type: String
        var date: Date
    }

    let directory: URL?

    static let group = "group.dev.simbridge.ios"
    static let protection = FileProtectionType.completeUntilFirstUserAuthentication

    static var standard: ShareInbox {
        ShareInbox(directory: FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group)?.appending(path: "Outbox", directoryHint: .isDirectory))
    }

    private static let ready = "item-"
    private static let unfinished = "new-"
    private var pairedMarker: URL? { directory?.appending(path: "paired") }

    private func prepare() throws -> URL {
        guard var directory else { throw CocoaError(.fileNoSuchFile) }
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: Self.protection])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        return directory
    }

    // MARK: - The extension

    /// Whether the app is paired, as far as it said. It holds nothing.
    var isPaired: Bool { pairedMarker.map { FileManager.default.fileExists(atPath: $0.path) } ?? false }

    /// A place for one file. It is seen only after `finish`.
    func begin() throws -> URL {
        let folder = try prepare().appending(path: Self.unfinished + UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.protectionKey: Self.protection])
        return folder
    }

    func finish(_ folder: URL, name: String, type: String, now: Date = .now) throws {
        let info = try JSONEncoder().encode(Info(name: name, type: type, date: now))
        try info.write(to: folder.appending(path: "info.json"), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        let name = folder.lastPathComponent.replacingOccurrences(of: Self.unfinished, with: Self.ready)
        try FileManager.default.moveItem(at: folder, to: folder.deletingLastPathComponent().appending(path: name))
    }

    func cancel(_ folder: URL) { try? FileManager.default.removeItem(at: folder) }

    static func content(of folder: URL) -> URL { folder.appending(path: "content") }

    // MARK: - The app

    func setPaired(_ isPaired: Bool) {
        guard let pairedMarker, let _ = try? prepare() else { return }
        if isPaired {
            if !FileManager.default.fileExists(atPath: pairedMarker.path) { try? Data().write(to: pairedMarker) }
        } else {
            try? FileManager.default.removeItem(at: pairedMarker)
        }
    }

    /// Oldest first. What an extension left unfinished a day ago is removed.
    func items(now: Date = .now) -> [Item] {
        guard let directory, let folders = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil) else { return [] }
        var items: [Item] = []
        for folder in folders {
            if folder.lastPathComponent.hasPrefix(Self.unfinished) {
                let made = (try? FileManager.default.attributesOfItem(atPath: folder.path)[.creationDate] as? Date) ?? now
                if now.timeIntervalSince(made) > 24 * 3600 { try? FileManager.default.removeItem(at: folder) }
                continue
            }
            guard folder.lastPathComponent.hasPrefix(Self.ready) else { continue }
            guard let data = try? Data(contentsOf: folder.appending(path: "info.json")), let info = try? JSONDecoder().decode(Info.self, from: data) else { continue }
            items.append(Item(folder: folder, file: Self.content(of: folder), name: info.name, type: info.type, date: info.date))
        }
        return items.sorted { $0.date < $1.date }
    }

    func remove(_ item: Item) { try? FileManager.default.removeItem(at: item.folder) }

    func erase() {
        guard let directory else { return }
        try? FileManager.default.removeItem(at: directory)
    }
}
