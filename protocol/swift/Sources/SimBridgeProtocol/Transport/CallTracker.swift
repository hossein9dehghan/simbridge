/// Which CallStates and CallSnapshots count (calls.md). The phone sends CallStates on every open session, so they repeat
/// and overtake each other; `sequence` orders them.
///
/// `session` identifies the session a message came on. A session that opened later has a larger number.
public struct CallTracker: Sendable {
    public struct SnapshotResult: Sendable, Equatable {
        /// Calls that were live here and are not in the snapshot: they are over.
        public var ended: [String] = []
        /// To be applied, in the order of the snapshot.
        public var updated: [SBCallState] = []
    }

    private enum End: Sendable {
        case ended
        /// Not in the snapshot of this session.
        case missing(session: UInt64)
    }

    private struct Entry: Sendable {
        var sequence: UInt64
        var end: End?
    }

    private static var maxCalls: Int { 64 }
    private static var maxIDLength: Int { 64 }

    private var calls: [String: Entry] = [:]
    /// From oldest to newest.
    private var order: [String] = []

    public init() {}

    public var live: Set<String> { Set(calls.filter { $0.value.end == nil }.keys) }

    /// True if the state is news and must be applied.
    public mutating func apply(_ state: SBCallState, on session: UInt64) -> Bool {
        guard (1...Self.maxIDLength).contains(state.callID.count) else { return false }
        switch state.state {
        case .ringing, .dialing, .active, .holding, .ended: break
        default: return false
        }
        if let entry = calls[state.callID] {
            switch entry.end {
            case nil:
                guard state.sequence > entry.sequence else { return false }
            case .ended:
                return false
            case .missing(let judge):
                // The call began while that snapshot was on its way, and another session was faster. What comes after the
                // snapshot on the same session, or on a later one, is newer than the snapshot. Anything else may be old.
                guard session >= judge, state.sequence >= entry.sequence, state.state != .ended else { return false }
            }
        } else {
            guard state.sequence > 0 else { return false }
            makeRoom()
            order.append(state.callID)
        }
        calls[state.callID] = Entry(sequence: state.sequence, end: state.state == .ended ? .ended : nil)
        return true
    }

    /// The first message of every control session.
    public mutating func apply(_ snapshot: SBCallSnapshot, on session: UInt64) -> SnapshotResult {
        var result = SnapshotResult()
        let listed = Set(snapshot.calls.map(\.callID))
        for id in order where calls[id]?.end == nil && !listed.contains(id) {
            calls[id]?.end = .missing(session: session)
            result.ended.append(id)
        }
        result.updated = snapshot.calls.filter { apply($0, on: session) }
        return result
    }

    /// The call was removed here without word from the phone (lost link). If it is still live later, it is news again.
    public mutating func forget(_ callID: String) {
        guard calls.removeValue(forKey: callID) != nil else { return }
        order.removeAll { $0 == callID }
    }

    private mutating func makeRoom() {
        guard order.count >= Self.maxCalls else { return }
        let index = order.firstIndex { calls[$0]?.end != nil } ?? 0
        calls[order.remove(at: index)] = nil
    }
}
