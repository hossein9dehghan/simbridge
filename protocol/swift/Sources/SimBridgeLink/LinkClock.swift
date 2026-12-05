import Foundation
import os

/// Monotonic time. Injectable for tests.
protocol LinkClock: Sendable {
    /// Time since an arbitrary fixed origin.
    var now: Duration { get }
    /// Returns at `deadline`, or throws `CancellationError`.
    func sleep(until deadline: Duration) async throws
}

/// Time that keeps counting while the app is suspended and while the device sleeps.
struct SystemLinkClock: LinkClock {
    private let origin: ContinuousClock.Instant

    init() { origin = ContinuousClock.now }

    var now: Duration { origin.duration(to: .now) }

    func sleep(until deadline: Duration) async throws {
        try await Task.sleep(until: origin.advanced(by: deadline), tolerance: .milliseconds(50), clock: .continuous)
    }
}

/// Time that this app was running: the time it was suspended, or the device slept, counts as none (transport.md, "Sleeping
/// phones"). No deadline can pass while nobody could have acted, and nothing is due at once after waking up.
///
/// iOS tells nobody that it suspended a process. A tick every second notices: whoever looks at the clock much later than the
/// last tick was not running in between.
final class AwakeClock: LinkClock {
    private struct State {
        var seen: Duration
        var asleep: Duration = .zero
    }

    static let tick: Duration = .seconds(1)
    /// A gap that a busy device explains. Shorter suspensions do not matter for any deadline here.
    static let allowance: Duration = .seconds(3)

    /// How long the app had been suspended, each time it was noticed. Single consumer.
    let wakes: AsyncStream<Duration>
    private let wakeContinuation: AsyncStream<Duration>.Continuation
    private let raw: any LinkClock
    private let state: OSAllocatedUnfairLock<State>

    init(_ raw: any LinkClock = SystemLinkClock()) {
        self.raw = raw
        state = .init(initialState: State(seen: raw.now))
        (wakes, wakeContinuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(16))
        Task.detached(priority: .utility) { [weak self, raw] in
            while true {
                do { try await raw.sleep(until: raw.now + Self.tick) } catch { return }
                guard let self else { return }
                _ = self.now
            }
        }
    }

    deinit { wakeContinuation.finish() }

    var now: Duration {
        let raw = raw
        let (now, slept) = state.withLock { state -> (Duration, Duration?) in
            let real = raw.now
            let gap = real - state.seen
            state.seen = max(state.seen, real)
            guard gap > Self.allowance else { return (real - state.asleep, nil) }
            // The last tick was at most one interval before the app was suspended.
            let slept = gap - Self.tick
            state.asleep += slept
            return (real - state.asleep, slept)
        }
        if let slept { wakeContinuation.yield(slept) }
        return now
    }

    func sleep(until deadline: Duration) async throws {
        while true {
            let left = deadline - now
            guard left > .zero else { return try Task.checkCancellation() }
            try await raw.sleep(until: raw.now + left)
        }
    }
}

/// Runs `body`, or cancels it and throws ``LinkError/timedOut`` at `deadline`.
/// `body` must react to cancellation.
func withDeadline<T: Sendable>(
    _ deadline: Duration,
    clock: any LinkClock,
    _ body: @escaping @Sendable () async throws -> T
) async throws -> T {
    try await withThrowingTaskGroup(of: T.self) { group in
        group.addTask { try await body() }
        group.addTask {
            try await clock.sleep(until: deadline)
            throw LinkError.timedOut
        }
        defer { group.cancelAll() }
        return try await group.next()!
    }
}
