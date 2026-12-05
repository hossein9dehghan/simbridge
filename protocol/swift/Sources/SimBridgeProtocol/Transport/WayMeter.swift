import Foundation

/// How good one way to the phone is now, from what passes over it anyway and a Ping now and then. Pure: the caller passes the
/// time in. What cannot be seen is not guessed: it then counts neither for nor against a way.
public struct WayMeter: Sendable {
    /// What is kept of frames and frames' troubles.
    static let window: Duration = .seconds(2)
    /// Of the score, for where it goes.
    static let trendWindow: Duration = .seconds(3)
    /// A break counts for this long.
    static let memory: Duration = .seconds(600)

    private struct Arrival: Sendable {
        let at: Duration
        /// Of arrival, against the moment that its index stands for.
        let delay: Duration
    }

    public let kind: TransportKind

    // From control.
    private var rtt: Duration?
    private var rttAt: Duration = .zero
    private var missedPings = 0
    private var rssi: Double?
    private var breaks: [Duration] = []

    // Of the sound connection that is open.
    private var arrivals: [Arrival] = []
    /// When it began to flow, nil while it does not.
    private var flowingSince: Duration?
    private var lastArrival: Duration?
    private var inTimeInARow = 0
    private var waiting: Duration = .zero
    private var unacknowledged: Duration = .zero
    private var dropped = 0
    private var drops: [(at: Duration, count: Int)] = []
    private var lates: [(at: Duration, count: Int)] = []
    private var report: AudioReport?
    private var reportAt: Duration?
    private var lateInLastReport = 0
    private var lag: Duration?
    private var sentSinceFlow = false
    private var scores: [(at: Duration, value: Double)] = []

    public init(kind: TransportKind) { self.kind = kind }

    // MARK: What happens

    /// The phone answered a Ping after this long; nil: not in time.
    public mutating func pinged(_ time: Duration?, now: Duration) {
        rttAt = now
        guard let time else {
            missedPings += 1
            return
        }
        missedPings = 0
        // Worse counts sooner than better.
        rtt = rtt.map { time > $0 ? ($0 + time) / 2 : ($0 * 3 + time) / 4 } ?? time
    }

    /// Of the Bluetooth connection, in dBm. Wi-Fi's is not told to apps on iOS.
    public mutating func signal(_ dBm: Int, now: Duration) {
        // 127 means "cannot be read".
        guard (-127 ... -1).contains(dBm) else { return }
        rssi = rssi.map { $0 * 0.6 + Double(dBm) * 0.4 } ?? Double(dBm)
    }

    /// It broke while it was used.
    public mutating func broke(now: Duration) {
        breaks.append(now)
        breaks.removeAll { now - $0 > Self.memory }
    }

    /// Another network: what was learnt of this one says nothing.
    public mutating func forget() {
        breaks = []
        rtt = nil
        missedPings = 0
        scores = []
    }

    /// A new sound connection on this way, or none any more.
    public mutating func opened() {
        arrivals = []
        flowingSince = nil
        lastArrival = nil
        inTimeInARow = 0
        waiting = .zero
        unacknowledged = .zero
        dropped = 0
        drops = []
        lates = []
        report = nil
        reportAt = nil
        lateInLastReport = 0
        lag = nil
    }

    /// Both sides send on it from now on, or not any more.
    public mutating func flows(_ on: Bool, now: Duration) {
        guard on != (flowingSince != nil) else { return }
        flowingSince = on ? now : nil
        arrivals = []
        lastArrival = nil
        inTimeInARow = 0
        report = nil
        reportAt = nil
        lateInLastReport = 0
        lag = nil
        waiting = .zero
        unacknowledged = .zero
        sentSinceFlow = false
        scores = []
    }

    public mutating func arrived(index: UInt32, inTime: Bool, now: Duration) {
        // What was on its way when it stopped says nothing.
        guard flowingSince != nil else { return }
        lastArrival = now
        arrivals.append(Arrival(at: now, delay: now - .milliseconds(20) * Int(index)))
        if let first = arrivals.first, now - first.at > Self.window { arrivals.removeAll { now - $0.at > Self.window } }
        inTimeInARow = inTime ? inTimeInARow + 1 : 0
        if !inTime { lates.append((now, 1)) }
    }

    /// - Parameters:
    ///   - waiting: How long the oldest frame waits that this side has not handed over.
    ///   - unacknowledged: How much sound is on its way, as far as the transport tells.
    ///   - dropped: Frames given up since the connection opened.
    public mutating func sending(waiting: Duration, unacknowledged: Duration = .zero, dropped: Int, sent: Bool, now: Duration) {
        self.waiting = waiting
        self.unacknowledged = unacknowledged
        if sent { sentSinceFlow = true }
        if dropped > self.dropped { drops.append((now, dropped - self.dropped)) }
        self.dropped = dropped
    }

    /// - Parameter index: What this side sends now.
    public mutating func reported(_ new: AudioReport, index: UInt32?, now: Duration) {
        if let report {
            lateInLastReport = Int(new.late &- report.late)
            if lateInLastReport > 0 { lates.append((now, lateInLastReport)) }
        } else {
            lateInLastReport = Int(new.late)
        }
        report = new
        reportAt = now
        // Includes the way of the report itself.
        lag = new.last.flatMap { last in index.map { $0 > last ? .milliseconds(20) * Int($0 - last) : .zero } }
    }

    // MARK: What it means

    /// How long nothing has come while it flows, whoever is the reason. Nil while it does not flow.
    public func silence(_ now: Duration) -> Duration? { flowingSince.map { now - max(lastArrival ?? $0, $0) } }

    /// - Parameter speaks: The phone is known to send sound now (on some way).
    public mutating func sample(speaks: Bool, now: Duration) -> WaySample {
        arrivals.removeAll { now - $0.at > Self.window }
        drops.removeAll { now - $0.at > Self.window }
        lates.removeAll { now - $0.at > Self.window }
        breaks.removeAll { now - $0 > Self.memory }
        var sample = WaySample()
        sample.isFlowing = flowingSince != nil
        sample.roundTrip = rtt
        sample.missedPings = missedPings
        sample.signal = rssi.map { Int($0.rounded()) }
        sample.breaks = breaks.count
        sample.waiting = waiting
        sample.unacknowledged = unacknowledged
        sample.dropped = drops.reduce(0) { $0 + $1.count }
        sample.late = lates.reduce(0) { $0 + $1.count }
        sample.lag = reportAt.map { now - $0 < .seconds(2) } == true ? lag : nil
        if arrivals.count >= 10 {
            let delays = arrivals.map(\.delay).sorted()
            // Nearly the latest: what is heard of it is the worst moment.
            sample.jitter = delays[delays.count - 1 - delays.count / 50] - delays[0]
        }
        if let flowingSince, speaks { sample.silence = now - max(lastArrival ?? flowingSince, flowingSince) }
        sample.isReady = isReady(now: now)
        let score = sample.immediateScore
        if scores.last.map({ now - $0.at >= .milliseconds(200) }) ?? true { scores.append((now, score)) }
        scores.removeAll { now - $0.at > Self.trendWindow }
        sample.score = score
        sample.predicted = predicted(score)
        return sample
    }

    /// Enough has come in time, here and, as far as it says so, at the phone, that this way alone would do.
    private func isReady(now: Duration) -> Bool {
        guard let flowingSince, now - flowingSince >= .milliseconds(300), inTimeInARow >= 12 else { return false }
        guard sentSinceFlow else { return true }
        // A phone that does not report, or that is quiet about it, is believed after a moment.
        guard let report, let reportAt, now - reportAt < .seconds(2) else { return now - flowingSince >= .milliseconds(1500) }
        return report.received > 0 && lateInLastReport == 0
    }

    /// In two seconds, if it goes on as in the last three. Only for the worse.
    private func predicted(_ score: Double) -> Double {
        guard scores.count >= 6, let first = scores.first, let last = scores.last, last.at - first.at >= .seconds(1) else { return score }
        let times = scores.map { $0.at / .seconds(1) }, values = scores.map(\.value)
        let meanTime = times.reduce(0, +) / Double(times.count), meanValue = values.reduce(0, +) / Double(values.count)
        let spread = zip(times, times).reduce(0) { $0 + ($1.0 - meanTime) * ($1.1 - meanTime) }
        guard spread > 0 else { return score }
        let slope = zip(times, values).reduce(0) { $0 + ($1.0 - meanTime) * ($1.1 - meanValue) } / spread
        return max(0, score + min(0, slope) * 2)
    }
}

/// One look at a way.
public struct WaySample: Sendable, Equatable {
    /// 0 to 100: how well it carries sound now.
    public var score = 0.0
    /// The same in two seconds, if it goes on like that. Never larger than `score`.
    public var predicted = 0.0
    public var roundTrip: Duration?
    public var missedPings = 0
    /// How unevenly frames came in the last 2 s.
    public var jitter: Duration?
    /// Frames too late, here or at the phone, in the last 2 s.
    public var late = 0
    public var dropped = 0
    /// How long the oldest frame waits to be sent.
    public var waiting: Duration = .zero
    /// How much sound the phone has not acknowledged, as far as the transport tells.
    public var unacknowledged: Duration = .zero
    /// How far behind what the phone has is.
    public var lag: Duration?
    /// Since when nothing has come although the phone speaks and this way flows.
    public var silence: Duration?
    /// dBm, Bluetooth only.
    public var signal: Int?
    /// In the last 10 minutes.
    public var breaks = 0
    public var isFlowing = false
    /// It could carry the sound alone.
    public var isReady = false

    public init() {}

    /// The test phone's sound comes in groups of 60 ms: that much is not jitter.
    static let groups: Duration = .milliseconds(60)

    /// What each thing that is known takes away.
    var immediateScore: Double {
        func loss(_ value: Duration?, from: Double, to: Double, _ most: Double) -> Double {
            value.map { Self.ramp($0 / .milliseconds(1), from, to) * most } ?? 0
        }
        var score = 100.0
        score -= loss(roundTrip, from: 120, to: 800, 45)
        score -= Double(min(missedPings, 3)) * 20
        score -= loss(jitter, from: 90, to: 300, 45)
        score -= loss(waiting, from: 60, to: 300, 50)
        score -= loss(unacknowledged, from: 100, to: 300, 60)
        score -= loss(lag, from: 200, to: 600, 40)
        score -= loss(silence, from: 120, to: 500, 70)
        score -= Self.ramp(Double(late + dropped), 0, 20) * 50
        if let signal { score -= Self.ramp(Double(-signal), 82, 100) * 45 }
        score -= Double(min(breaks, 4)) * 6
        return max(0, score)
    }

    static func ramp(_ value: Double, _ from: Double, _ to: Double) -> Double { min(1, max(0, (value - from) / (to - from))) }

    public var level: WayLevel { WayLevel(score: score) }
}

/// For people.
public enum WayLevel: String, Sendable, Hashable, CaseIterable, Comparable {
    case bad, weak, fair, strong

    init(score: Double) {
        self = switch score {
        case 75...: .strong
        case 50..<75: .fair
        case 30..<50: .weak
        default: .bad
        }
    }

    public static func < (a: WayLevel, b: WayLevel) -> Bool { allCases.firstIndex(of: a)! < allCases.firstIndex(of: b)! }
}
