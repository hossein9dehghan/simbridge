import Foundation

// Compiled into the app and into the widget extension.

/// Everything the widgets know. Nothing is here that they do not show.
nonisolated struct GlanceData: Codable, Equatable, Sendable {
    struct Item: Codable, Equatable, Sendable, Identifiable {
        /// The conversation on this iPhone; not a number.
        var id: UUID
        var name: String
        var isNumber: Bool
        var text: String
        var date: Date
        var isOutgoing: Bool
        var isUnread: Bool
    }

    static let maximumItems = 3
    static let maximumText = 160

    var isConnected: Bool
    /// Since when the line is like that.
    var since: Date
    /// When the app last said so. It cannot say that it was ended.
    var checkedAt: Date
    var unread: Int
    /// When the newest message came or went.
    var latest: Date?
    /// Newest first. Empty while previews are off.
    var items: [Item]
    /// The user switched previews off: neither names nor texts leave the app.
    var hidesContent = false

    /// After this long without a word from the app, "connected" is not claimed any more.
    static let trust: TimeInterval = 3 * 3600

    var trustedUntil: Date { checkedAt.addingTimeInterval(Self.trust) }

    /// A claim that is too old becomes "looking".
    func line(at date: Date) -> GlanceLine {
        guard isConnected else { return .broken }
        return date < trustedUntil ? .carried : .searching
    }
}

/// The one file in the App Group container. Encrypted until the first unlock after a restart, not in backups, deleted when the
/// phones are unpaired. Without the container (a profile without the group) every call does nothing.
nonisolated struct GlanceFile: Sendable {
    static let group = "group.dev.simbridge.ios"

    /// Nil without a container.
    let directory: URL?

    static var shared: GlanceFile {
        GlanceFile(directory: FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group)?.appending(path: "Glance", directoryHint: .isDirectory))
    }

    private var url: URL? { directory?.appending(path: "glance.json") }

    /// Nil also before the first unlock.
    func read() -> GlanceData? {
        guard let url, let data = try? Data(contentsOf: url) else { return nil }
        return try? JSONDecoder().decode(GlanceData.self, from: data)
    }

    @discardableResult
    func write(_ glance: GlanceData) -> Bool {
        guard var directory, let url, let data = try? JSONEncoder().encode(glance) else { return false }
        do {
            try FileManager.default.createDirectory(
                at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
            )
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try directory.setResourceValues(values)
            try data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return true
        } catch {
            return false
        }
    }

    /// True if there was something.
    @discardableResult
    func erase() -> Bool {
        guard let directory, FileManager.default.fileExists(atPath: directory.path) else { return false }
        return (try? FileManager.default.removeItem(at: directory)) != nil
    }
}

/// Where a tap on a widget or the Live Activity leads. iOS hands these to the app that owns the widget; the scheme is not
/// registered, so no other app or web page can open them.
nonisolated enum GlanceLink: Equatable, Sendable {
    case messages
    case thread(UUID)
    case calls

    private static let scheme = "dev-simbridge-glance"

    var url: URL {
        let path = switch self {
        case .messages: "messages"
        case .thread(let id): "thread/\(id.uuidString)"
        case .calls: "calls"
        }
        return URL(string: "\(Self.scheme)://\(path)")!
    }

    init?(_ url: URL) {
        guard url.scheme == Self.scheme else { return nil }
        switch url.host() {
        case "messages": self = .messages
        case "calls": self = .calls
        case "thread":
            guard let id = UUID(uuidString: url.lastPathComponent) else { return nil }
            self = .thread(id)
        default: return nil
        }
    }
}
