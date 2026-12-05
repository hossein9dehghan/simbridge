import Foundation
import os
@testable import SimBridgeLink

/// An L2CAP channel in the place of the radio: both directions take turns in connection events, in pieces of the MTU, at
/// a limited rate; behind it is a buffer that says nothing about itself, as in CoreBluetooth. Real time.
final class RadioPipe: ByteStream, @unchecked Sendable {
    struct Air: Sendable, CustomStringConvertible {
        var mtu = 185
        /// kbit/s of stream bytes, each direction.
        var rate = 100.0
        /// ms between connection events.
        var interval = 30.0
        /// Bytes that a direction holds before a write has to wait.
        var buffer = 4096
        /// ms until the channel is open.
        var opening = 0.0

        var description: String { "mtu \(mtu), \(Int(rate)) kbit/s, every \(Int(interval)) ms, buffer \(buffer)" }
    }
    private struct Lane {
        var bytes = Data()
        var waiting: [(data: Data, continuation: CheckedContinuation<Void, any Error>)] = []
        var credit = 0.0
        var largest = 0
    }
    private struct State {
        var out = Lane(), back = Lane()
        var isClosed = false
        /// Nothing moves, and nothing is said.
        var isFrozen = false
        var pieces: [Int] = []
    }

    let air: Air
    private let state = OSAllocatedUnfairLock(initialState: State())
    private let inbox = ChunkInbox()

    init(_ air: Air) { self.air = air }

    var largestBacklog: Int { state.withLock { $0.out.largest } }
    var pieces: [Int] { state.withLock { $0.pieces } }
    var isClosed: Bool { state.withLock { $0.isClosed } }
    func freeze(_ frozen: Bool = true) { state.withLock { $0.isFrozen = frozen } }

    func start(_ receive: @escaping @Sendable (Data) -> Void) {
        let air = air, state = state, inbox = inbox
        Task.detached(priority: .high) {
            let begin = ContinuousClock.now + .milliseconds(air.opening)
            var event = 0.0
            while !state.withLock({ $0.isClosed }) {
                event += air.interval
                try? await Task.sleep(until: begin + .milliseconds(event), tolerance: .milliseconds(1))
                // After a late wake-up the events that were missed are caught up.
                let (out, back, accepted) = state.withLock { state -> ([Data], [Data], [CheckedContinuation<Void, any Error>]) in
                    guard !state.isFrozen, !state.isClosed else { return ([], [], []) }
                    let out = Self.take(&state.out, air), back = Self.take(&state.back, air)
                    state.pieces += out.map(\.count) + back.map(\.count)
                    var accepted: [CheckedContinuation<Void, any Error>] = []
                    while let first = state.out.waiting.first, state.out.bytes.count + first.data.count <= air.buffer {
                        state.out.bytes += first.data
                        accepted.append(first.continuation)
                        state.out.waiting.removeFirst()
                    }
                    return (out, back, accepted)
                }
                accepted.forEach { $0.resume() }
                out.forEach(receive)
                back.forEach { _ = inbox.push($0) }
            }
        }
    }

    private static func take(_ lane: inout Lane, _ air: Air) -> [Data] {
        let perEvent = air.rate / 8 * air.interval
        // Air time that nobody used is gone.
        lane.credit = min(lane.credit + perEvent, perEvent + Double(air.mtu))
        var pieces: [Data] = []
        while !lane.bytes.isEmpty {
            let size = min(air.mtu, lane.bytes.count)
            guard lane.credit >= Double(size) else { break }
            lane.credit -= Double(size)
            pieces.append(Data(lane.bytes.prefix(size)))
            lane.bytes = Data(lane.bytes.dropFirst(size))
        }
        return pieces
    }

    /// From the phone; its own queue is not the subject here.
    func reply(_ data: Data) { state.withLock { $0.back.bytes += data } }

    func receive() async throws -> Data? { await inbox.next() }

    func write(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            let result: Result<Void, any Error>? = state.withLock { state in
                if state.isClosed { return .failure(LinkError.transport) }
                if state.out.waiting.isEmpty, state.out.bytes.count + data.count <= air.buffer {
                    state.out.bytes += data
                    state.out.largest = max(state.out.largest, state.out.bytes.count)
                    return .success(())
                }
                state.out.waiting.append((data, continuation))
                return nil
            }
            if let result { continuation.resume(with: result) }
        }
    }

    func close() {
        let waiting = state.withLock { state in
            state.isClosed = true
            defer { state.out.waiting = [] }
            return state.out.waiting.map(\.continuation)
        }
        waiting.forEach { $0.resume(throwing: LinkError.transport) }
        inbox.finish()
    }
}
