import Foundation
import os

/// Received chunks waiting for one consumer. Thread-safe.
final class ChunkInbox: Sendable {
    /// Unread bytes above which the connection is given up (two largest messages).
    static let capacity = 2 * (1 << 20) + 65536

    private struct State {
        var chunks: [Data] = []
        var bytes = 0
        var finished = false
        var authenticated = false
        var waiter: CheckedContinuation<Data?, Never>?
    }

    private let state = OSAllocatedUnfairLock(initialState: State())

    /// The phone at the other end has proved that it is ours. Known to everybody at once, whatever is still queued.
    var isAuthenticated: Bool { state.withLock { $0.authenticated } }
    func authenticate() { state.withLock { $0.authenticated = true } }

    /// Returns false when the inbox is full; it is finished then.
    @discardableResult
    func push(_ chunk: Data) -> Bool {
        let (waiter, accepted) = state.withLock { state -> (CheckedContinuation<Data?, Never>?, Bool) in
            guard !state.finished else { return (nil, true) }
            if let waiter = state.waiter {
                state.waiter = nil
                return (waiter, true)
            }
            guard state.bytes + chunk.count <= Self.capacity else {
                state.finished = true
                state.chunks = []
                return (nil, false)
            }
            state.chunks.append(chunk)
            state.bytes += chunk.count
            return (nil, true)
        }
        waiter?.resume(returning: chunk)
        return accepted
    }

    /// No more chunks will come. Chunks already pushed are still delivered.
    func finish() {
        let waiter = state.withLock { state -> CheckedContinuation<Data?, Never>? in
            state.finished = true
            defer { state.waiter = nil }
            return state.waiter
        }
        waiter?.resume(returning: nil)
    }

    /// The next chunk, nil when finished or cancelled. One caller at a time.
    func next() async -> Data? {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                let result = state.withLock { state -> (Bool, Data?) in
                    if !state.chunks.isEmpty {
                        let chunk = state.chunks.removeFirst()
                        state.bytes -= chunk.count
                        return (true, chunk)
                    }
                    if state.finished || Task.isCancelled || state.waiter != nil { return (true, nil) }
                    state.waiter = continuation
                    return (false, nil)
                }
                if result.0 { continuation.resume(returning: result.1) }
            }
        } onCancel: {
            let waiter = state.withLock { state -> CheckedContinuation<Data?, Never>? in
                defer { state.waiter = nil }
                return state.waiter
            }
            waiter?.resume(returning: nil)
        }
    }
}
