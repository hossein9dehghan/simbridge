import Foundation
import Synchronization
import SimBridgeLink

/// Numbers about the sound of the last calls, for a problem report: in memory only, no sound, no call, nobody's number. Which call it was is not known: a new one begins where no sound ended for a while.
nonisolated final class SoundNumbers: Sendable {
    static let shared = SoundNumbers()
    static let calls = 3
    static let gap: Duration = .seconds(20)

    private struct Kept {
        /// The newest last.
        var calls: [[String]] = []
        var last: ContinuousClock.Instant?
    }

    private let kept = Mutex(Kept())

    /// A connection that carried sound has ended.
    func note(_ sound: any CallSound) {
        guard let channel = sound as? AudioChannel else { return }
        let numbers = channel.statistics, playout = numbers.playout
        note([
            ("sent", numbers.sent), ("dropped", numbers.dropped), ("slowest_ms", Int(numbers.slowestSend / .milliseconds(1))), ("received", numbers.received), ("played", playout.played),
            ("empty", playout.underruns), ("gaps", playout.gaps), ("late", playout.late), ("skipped", playout.skipped), ("undecodable", numbers.undecodable), ("buffer_ms", numbers.playoutTarget * 20),
        ], isWifi: channel.transport == .tcp, at: .now)
    }

    func note(_ values: [(String, Int)], isWifi: Bool, at now: ContinuousClock.Instant) {
        let line = ([isWifi ? "wifi" : "bluetooth"] + values.map { "\($0.0)=\(min(max($0.1, 0), 99_999))" }).joined(separator: " ")
        kept.withLock { kept in
            if let last = kept.last, now - last < Self.gap, !kept.calls.isEmpty { kept.calls[kept.calls.count - 1].append(line) } else { kept.calls.append([line]) }
            kept.calls = kept.calls.suffix(Self.calls)
            kept.calls[kept.calls.count - 1] = kept.calls[kept.calls.count - 1].suffix(6)
            kept.last = now
        }
    }

    /// The newest call first.
    var lines: [String] {
        kept.withLock { kept in kept.calls.reversed().enumerated().flatMap { index, lines in lines.map { "call\(index + 1) \($0)" } } }
    }
}
