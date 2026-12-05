import Foundation

/// Allocates request ids and matches replies to requests that are still waiting.
struct RequestTracker: Sendable {
    /// Bound on simultaneous requests.
    static let capacity = 256

    private var nextID: UInt64 = 1
    private var deadlines: [UInt64: Duration] = [:]
    /// Sent without waiting for a reply, oldest first.
    private var unawaited: [UInt64] = []

    enum Reply: Sendable { case awaited, unawaited }

    var nextDeadline: Duration? { deadlines.values.min() }
    var isFull: Bool { deadlines.count >= Self.capacity }

    mutating func allocateID() -> UInt64 {
        defer { nextID = nextID == .max ? 1 : nextID + 1 }
        return nextID
    }

    mutating func expectReply(to id: UInt64, by deadline: Duration) {
        deadlines[id] = deadline
    }

    /// A reply to this message may come, nobody waits for it. Only the newest are remembered.
    mutating func sentWithoutWaiting(_ id: UInt64) {
        if unawaited.count >= Self.capacity { unawaited.removeFirst() }
        unawaited.append(id)
    }

    /// Nil for late and duplicate replies: every message has at most one.
    mutating func reply(to id: UInt64) -> Reply? {
        if deadlines.removeValue(forKey: id) != nil { return .awaited }
        guard let index = unawaited.firstIndex(of: id) else { return nil }
        unawaited.remove(at: index)
        return .unawaited
    }

    mutating func cancel(_ id: UInt64) { deadlines[id] = nil }

    mutating func expire(now: Duration) -> [UInt64] {
        let expired = deadlines.filter { $0.value <= now }.keys.sorted()
        for id in expired { deadlines[id] = nil }
        return expired
    }
}
