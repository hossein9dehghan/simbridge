import Foundation
import Observation
import SimBridgeLink

/// How much went over Bluetooth and over the local network, since the user last began to count. Numbers only.
@Observable
final class TrafficLog {
    private struct Saved: Codable {
        var since: Date
        var counts: LinkBytes.Counts
    }

    private static let key = "traffic"

    private(set) var since: Date
    private(set) var total: LinkBytes.Counts
    @ObservationIgnored private var seen = LinkBytes.Counts()
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let now: () -> LinkBytes.Counts

    init(defaults: UserDefaults, date: Date = .now, now: @escaping () -> LinkBytes.Counts = { LinkBytes.shared.now }) {
        self.defaults = defaults
        self.now = now
        let saved = defaults.data(forKey: Self.key).flatMap { try? JSONDecoder().decode(Saved.self, from: $0) }
        since = saved?.since ?? date
        total = saved?.counts ?? LinkBytes.Counts()
    }

    /// When the screen is looked at, and when the app is left.
    func update() {
        let now = now()
        guard now != seen else { return }
        total.bluetooth.sent += now.bluetooth.sent - seen.bluetooth.sent
        total.bluetooth.received += now.bluetooth.received - seen.bluetooth.received
        total.network.sent += now.network.sent - seen.network.sent
        total.network.received += now.network.received - seen.network.received
        seen = now
        save()
    }

    func reset(date: Date = .now) {
        update()
        total = LinkBytes.Counts()
        since = date
        save()
    }

    private func save() {
        if let data = try? JSONEncoder().encode(Saved(since: since, counts: total)) { defaults.set(data, forKey: Self.key) }
    }
}

/// How much room something takes on this iPhone.
nonisolated enum DiskUse {
    @concurrent
    static func size(of folder: URL) async -> Int64 {
        let keys: Set<URLResourceKey> = [.totalFileAllocatedSizeKey, .isRegularFileKey]
        guard let files = FileManager.default.enumerator(at: folder, includingPropertiesForKeys: Array(keys)) else { return 0 }
        var size: Int64 = 0
        while let file = files.nextObject() as? URL {
            guard let values = try? file.resourceValues(forKeys: keys), values.isRegularFile == true else { continue }
            size += Int64(values.totalFileAllocatedSize ?? 0)
        }
        return size
    }
}
