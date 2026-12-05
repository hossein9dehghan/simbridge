import Foundation

/// Why the sound is where it is.
public enum WayReason: String, Sendable, Hashable, CaseIterable {
    /// There is no other way.
    case onlyWay
    /// It was there first and is good enough.
    case first
    /// The other way became weak: this was seen coming, or sound began to fail there.
    case otherWeak
    /// Nothing came on the other way any more.
    case otherStalled
    /// The connection of the other way broke.
    case otherLost
    /// This way is good (again).
    case better
    /// Both are bad: sound goes on both, and this one is the less bad.
    case bothWeak
}

/// Decides on which way the sound of a call goes, and when both are used at once. Pure: the caller passes what it sees, and does
/// what is decided.
///
/// A change is never a jump: the second way carries the same sound for a moment, and only when it has shown that it can do it
/// alone does the first one stop. That costs little, so it begins early (a stall, a fall of quality), while the change itself
/// needs reasons that last, and a minimum time between two.
public struct WayChooser: Sendable {
    /// One way as it is now.
    public struct Way: Sendable, Equatable {
        public var sample: WaySample
        /// A sound connection is open there.
        public var isOpen: Bool
        /// There is a control session, so one could be opened.
        public var isPossible: Bool

        public init(sample: WaySample, isOpen: Bool, isPossible: Bool) {
            self.sample = sample
            self.isOpen = isOpen
            self.isPossible = isPossible
        }
    }

    public struct Decision: Sendable, Equatable {
        /// Where the sound is, nil without any.
        public var primary: TransportKind
        /// Where it is sent.
        public var flowing: Set<TransportKind>
        /// A sound connection that should be opened now, and wait.
        public var opens: TransportKind?
        /// Set when ``primary`` is another than before.
        public var moved: WayReason?
        /// Every way there is is bad.
        public var isWeak = false
    }

    public struct Rules: Sendable {
        /// Nothing for this long (the test phone sends every 60 ms): the other way helps at once.
        public var stall: Duration = .milliseconds(160)
        /// So much sound on its way without an acknowledgement.
        public var pileUp: Duration = .milliseconds(180)
        /// Below this the other way helps: that is cheap.
        public var helped = 75.0
        /// Below this, or expected to be below the second, the sound goes to the other way.
        public var weak = 45.0
        public var expectedWeak = 35.0
        /// From this on it is good (again).
        public var good = 60.0
        public var recoveredScore = 85.0
        public var strong = 75.0
        /// Both ways at least for this long before one stops.
        public var overlap: Duration = .milliseconds(400)
        /// How much better the other one must be.
        public var margin = 10.0
        /// Help ends when the first way was good for this long.
        public var recovered: Duration = .seconds(2)
        /// Help that led to nothing for this long ends in a choice between the two.
        public var longHelp: Duration = .seconds(10)
        /// Between two changes that nothing forces.
        public var rest: Duration = .seconds(10)
        /// Between two that a weak way forces.
        public var shortRest: Duration = .seconds(3)
        /// How long the preferred way must be strong before the sound returns to it; doubled each time that was a mistake.
        public var proof: Duration = .seconds(10)
        public var longestProof: Duration = .seconds(80)
        /// A return to the preferred way that had to be taken back within this time was a mistake.
        public var mistake: Duration = .seconds(60)
        /// A second connection is opened this long after the sound began.
        public var standbyAfter: Duration = .seconds(2)
        /// Between two attempts to open it.
        public var standbyRetry: Duration = .seconds(5)
        /// Both bad for this long.
        public var bothWeak: Duration = .seconds(1)

        public init() {}
    }

    private enum Goal { case help, improve }
    private struct Both { let since: Duration; var goal: Goal; var goodSince: Duration?; var badSince: Duration? }

    public var rules = Rules()
    /// Low Power Mode: no second connection until the first one needs it, and no return to the preferred way.
    public var isSaving = false
    /// Wi-Fi: less delay, more room, and Bluetooth stays free for control.
    public var preferred = TransportKind.tcp

    public private(set) var primary: TransportKind
    private let began: Duration
    private var both: Both?
    private var movedAt: Duration?
    private var returnedAt: Duration?
    private var proof: Duration
    private var strongSince: Duration?
    private var helpEndedAt: Duration?
    private var lastOpening: Duration?
    private var weakSince: Duration?
    private var isWeak = false
    private var openingPause: Duration

    public init(primary: TransportKind, now: Duration, rules: Rules = Rules()) {
        self.primary = primary
        self.rules = rules
        began = now
        proof = rules.proof
        openingPause = rules.standbyRetry
    }

    /// Every way there is is bad.
    public var isBothWeak: Bool { isWeak }

    /// How the opening of the second connection ended.
    public mutating func opened(_ isOpen: Bool) { openingPause = isOpen ? rules.standbyRetry : min(openingPause * 2, .seconds(60)) }

    public mutating func decide(_ ways: [TransportKind: Way], now: Duration) -> Decision {
        let other: TransportKind = primary == .tcp ? .ble : .tcp
        guard let mine = ways[primary], let second = ways[other], mine.isOpen || second.isOpen else {
            return decision(nil)
        }
        if !mine.isOpen { return move(to: other, .otherLost, now) }
        note(mine, second, now)
        guard second.isOpen else {
            both = nil
            isWeak = isWeakFor(mine.sample.score < rules.weak, now)
            return decision(nil, opens: opens(other, mine, second, now))
        }
        let here = mine.sample, there = second.sample
        guard var both else {
            isWeak = isWeakFor(false, now)
            if isStalled(here) || there.isFlowing {
                // Or the phone began to send there by itself: it lost the first way.
                self.both = Both(since: now, goal: .help)
            } else if here.score < rules.helped || here.predicted < rules.expectedWeak, helpEndedAt.map({ now - $0 >= .seconds(2) }) ?? true, there.score >= here.score + rules.margin {
                self.both = Both(since: now, goal: .help)
            } else if wantsReturn(to: other, here, now) {
                self.both = Both(since: now, goal: .improve)
            }
            return decision(nil)
        }
        let bad = isStalled(here) || here.score < rules.weak
        let good = !isStalled(here) && here.score >= rules.recoveredScore
        both.badSince = bad ? both.badSince ?? now : nil
        both.goodSince = good ? both.goodSince ?? now : nil
        self.both = both
        isWeak = isWeakFor(here.score < rules.weak && there.score < rules.weak, now)
        let isLongEnough = now - both.since >= rules.overlap
        switch both.goal {
        case .improve:
            if there.isReady, isLongEnough, there.score >= rules.good { return move(to: other, .better, now) }
            if bad {
                self.both?.goal = .help
            } else if there.isFlowing, now - both.since > .seconds(5) || there.score < rules.weak {
                // It only looked good.
                proof = min(proof * 2, rules.longestProof)
                strongSince = nil
                stopHelp(now)
            }
        case .help:
            let reason = isStalled(here) ? WayReason.otherStalled : .otherWeak
            let rested = movedAt.map { now - $0 >= rules.shortRest } ?? true
            if there.isReady, isLongEnough, !isStalled(there) {
                let forced = both.badSince.map { now - $0 >= rules.overlap } ?? false
                if forced, rested || isStalled(here), there.score >= here.score + rules.margin {
                    return move(to: other, isWeak ? .bothWeak : reason, now)
                }
                // Nothing fails yet, but it is going down.
                if rested, here.predicted < rules.expectedWeak, there.predicted >= rules.good { return move(to: other, reason, now) }
            }
            if let since = both.goodSince, now - since >= rules.recovered {
                stopHelp(now)
            } else if now - both.since >= rules.longHelp, !isWeak {
                if there.isReady, rested, there.score >= here.score + rules.margin { return move(to: other, .otherWeak, now) }
                if here.score >= rules.weak { stopHelp(now) }
            }
        }
        return decision(nil)
    }

    // MARK: - Internals

    private func decision(_ moved: WayReason?, opens: TransportKind? = nil) -> Decision {
        let flowing: Set<TransportKind> = both == nil ? [primary] : [.tcp, .ble]
        return Decision(primary: primary, flowing: flowing, opens: opens, moved: moved, isWeak: isWeak)
    }

    private mutating func move(to kind: TransportKind, _ reason: WayReason, _ now: Duration) -> Decision {
        if primary == preferred, let returnedAt, now - returnedAt < rules.mistake { proof = min(proof * 2, rules.longestProof) }
        if kind == preferred { returnedAt = now }
        primary = kind
        movedAt = now
        both = isWeak && reason != .otherLost ? Both(since: now, goal: .help) : nil
        strongSince = nil
        helpEndedAt = nil
        if reason == .otherLost {
            isWeak = false
            weakSince = nil
        }
        return decision(reason)
    }

    private mutating func stopHelp(_ now: Duration) {
        both = nil
        helpEndedAt = now
    }

    private func isStalled(_ sample: WaySample) -> Bool {
        if let silence = sample.silence, silence >= rules.stall { return true }
        return sample.waiting >= rules.stall || sample.unacknowledged >= rules.pileUp
    }

    private func isWeakening(_ sample: WaySample) -> Bool { sample.score < rules.weak || sample.predicted < rules.expectedWeak }

    private mutating func isWeakFor(_ weak: Bool, _ now: Duration) -> Bool {
        weakSince = weak ? weakSince ?? now : nil
        return weakSince.map { now - $0 >= rules.bothWeak } ?? false
    }

    /// How long the preferred way has been strong while the sound is elsewhere.
    private mutating func note(_ mine: Way, _ second: Way, _ now: Duration) {
        guard primary != preferred, second.isPossible, second.sample.score >= rules.strong else { return strongSince = nil }
        strongSince = strongSince ?? now
    }

    private func wantsReturn(to other: TransportKind, _ here: WaySample, _ now: Duration) -> Bool {
        guard other == preferred, !isSaving, let strongSince, now - strongSince >= proof else { return false }
        return movedAt.map { now - $0 >= rules.rest } ?? true
    }

    private mutating func opens(_ other: TransportKind, _ mine: Way, _ second: Way, _ now: Duration) -> TransportKind? {
        guard second.isPossible, now - began >= rules.standbyAfter || isStalled(mine.sample) || isWeakening(mine.sample) else { return nil }
        guard !isSaving || isStalled(mine.sample) || mine.sample.score < rules.good || mine.sample.predicted < rules.weak else { return nil }
        if let lastOpening, now - lastOpening < openingPause { return nil }
        lastOpening = now
        return other
    }
}
