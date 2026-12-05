import Foundation

/// Exponential delay with jitter between connection attempts.
public struct ReconnectBackoff: Sendable {
    public let initial: Duration
    public let maximum: Duration
    /// Fraction of the delay that is randomized away, 0...1.
    public let jitter: Double
    private var failures = 0

    public init(initial: Duration = .milliseconds(500), maximum: Duration = .seconds(30), jitter: Double = 0.2) {
        self.initial = initial
        self.maximum = maximum
        self.jitter = min(max(jitter, 0), 1)
    }

    /// Records a failure and returns how long to wait. `random` is uniform in 0..<1.
    public mutating func nextDelay(random: Double = .random(in: 0..<1)) -> Duration {
        let exponent = min(failures, 20)
        failures += 1
        let delay = min(initial * Double(1 << exponent), maximum)
        return delay * (1 - jitter * random)
    }

    /// Call after a connection proved stable.
    public mutating func reset() { failures = 0 }
}

/// Remembers candidates (BLE peripherals, Wi-Fi endpoints) that failed, so the next attempt tries others first.
public struct PenaltyBox<ID: Hashable & Sendable>: Sendable {
    private struct Entry: Sendable {
        var failures = 0
        var backoff: ReconnectBackoff
        var until: Duration
    }

    /// Oldest entries are dropped above this count, so strangers cannot grow the table.
    private let capacity: Int
    private let template: ReconnectBackoff
    private var entries: [ID: Entry] = [:]

    public init(
        template: ReconnectBackoff = .init(initial: .seconds(1), maximum: .seconds(60), jitter: 0),
        capacity: Int = 64
    ) {
        self.template = template
        self.capacity = capacity
    }

    public mutating func penalize(_ id: ID, now: Duration) {
        if entries[id] == nil, entries.count >= capacity,
           let oldest = entries.min(by: { $0.value.until < $1.value.until })?.key {
            entries[oldest] = nil
        }
        var entry = entries[id] ?? Entry(backoff: template, until: now)
        entry.failures += 1
        entry.until = now + entry.backoff.nextDelay()
        entries[id] = entry
    }

    public mutating func forgive(_ id: ID) { entries[id] = nil }
    public mutating func removeAll() { entries = [:] }

    /// How often it failed since it was forgiven.
    public func failures(_ id: ID) -> Int { entries[id]?.failures ?? 0 }
    /// How long its penalty still runs.
    public func remaining(_ id: ID, now: Duration) -> Duration { max(.zero, (entries[id]?.until ?? now) - now) }

    public func isPenalized(_ id: ID, now: Duration) -> Bool {
        entries[id].map { now < $0.until } ?? false
    }

    /// When the next penalty that is still running ends.
    public func nextExpiry(now: Duration) -> Duration? {
        entries.values.map(\.until).filter { $0 > now }.min()
    }
}
