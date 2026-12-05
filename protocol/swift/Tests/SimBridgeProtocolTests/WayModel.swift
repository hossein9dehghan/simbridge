import Foundation
@testable import SimBridgeProtocol

/// A model of two ways between two phones, in virtual time: a Wi-Fi that loses, delays and stalls, and a Bluetooth connection with
/// events, retries and a full buffer. It is a model: what it is good for is to compare rules under the same conditions.
struct WayConditions: Sendable {
    /// 1: next to each other; 0: nothing passes. Time in seconds.
    var wifi: @Sendable (Double) -> Double = { _ in 1 }
    var ble: @Sendable (Double) -> Double = { _ in 1 }
    /// Mean of what others on the Wi-Fi add to each packet, in ms.
    var wifiJitter: @Sendable (Double) -> Double = { _ in 4 }
    /// kbit/s that the Wi-Fi has for us.
    var wifiRate: @Sendable (Double) -> Double = { _ in 20_000 }
    /// The Wi-Fi's connections are there.
    var hasWifi: @Sendable (Double) -> Bool = { _ in true }
    var hasBLE: @Sendable (Double) -> Bool = { _ in true }
}

/// One direction of one connection. Reliable and in order, like TCP and L2CAP.
struct ModelPipe {
    struct Packet {
        var bytes: Int
        var payload: Payload
        var queuedAt: Double
    }
    enum Payload { case frame(Int), flow(Bool), report(AudioReport), ping(Int), pong(Int) }

    let kind: TransportKind
    /// Frames that wait here may be dropped, the oldest first.
    var queue: [Packet] = []
    var sent: [Packet] = []
    var arriving: [(at: Double, Payload)] = []
    var dropped = 0
    private var freeAt = 0.0
    private var lastArrival = 0.0
    private var losses = 0
    private var nextEvent = 0.0
    private var eventBytes = 0

    init(kind: TransportKind) { self.kind = kind }

    mutating func offer(_ payload: Payload, bytes: Int, now: Double, limit: Int = 5) {
        let packet = Packet(bytes: bytes, payload: payload, queuedAt: now)
        guard case .frame = payload else {
            sent.append(packet)
            return
        }
        queue.append(packet)
        if queue.count > limit {
            queue.removeFirst()
            dropped += 1
        }
    }

    /// How long the oldest frame has waited.
    func waiting(_ now: Double) -> Double {
        // The real one sees the frame that the socket does not take.
        guard let blocked else { return 0 }
        return now - blocked
    }
    private var blocked: Double?

    mutating func step(_ c: WayConditions, now: Double, dice: inout Dice) -> [Payload] {
        // TCP: ten frames not acknowledged; L2CAP: what the channel's buffer takes (4 kB).
        let room = kind == .tcp ? 10 * 690 : 4096
        while let first = queue.first, sent.reduce(0, { $0 + $1.bytes }) + first.bytes <= room { sent.append(queue.removeFirst()) }
        blocked = queue.isEmpty ? nil : blocked ?? now
        let seconds = now / 1000
        switch kind {
        case .tcp: wifi(c, now, seconds, &dice)
        case .ble: ble(c, now, seconds, &dice)
        }
        let due = arriving.filter { $0.at <= now }.map(\.1)
        arriving.removeAll { $0.at <= now }
        return due
    }

    private mutating func wifi(_ c: WayConditions, _ now: Double, _ seconds: Double, _ dice: inout Dice) {
        let q = c.wifi(seconds)
        while freeAt <= now, let first = sent.first {
            guard q > 0.02 else { return freeAt = now + 5 }
            // Far away the radio takes slower rates, and repeats.
            let slow = 1 + 12 * max(0, 0.6 - q)
            let loss = q >= 0.5 ? 0.0 : pow((0.5 - q) / 0.5, 1.5) * 0.7
            freeAt = max(freeAt, now) + Double(first.bytes * 8) / c.wifiRate(seconds) * slow
            if Double.random(in: 0..<1, using: &dice) < loss {
                losses += 1
                // Found by the next packets' acknowledgements, and later only by a timer.
                freeAt += min(400, 40 * pow(1.7, Double(losses)))
                continue
            }
            losses = 0
            sent.removeFirst()
            let jitter = -log(Double.random(in: 0.0001..<1, using: &dice)) * c.wifiJitter(seconds) * (1 + 3 * max(0, 0.6 - q))
            lastArrival = max(lastArrival, freeAt + 4 + jitter)
            arriving.append((lastArrival, first.payload))
        }
    }

    private mutating func ble(_ c: WayConditions, _ now: Double, _ seconds: Double, _ dice: inout Dice) {
        guard now >= nextEvent else { return }
        nextEvent = now + 30
        let q = c.ble(seconds)
        guard q > 0.02 else { return }
        let loss = q >= 0.6 ? 0.02 : 0.02 + (0.6 - q) / 0.6 * 0.75
        // Four link layer packets of 251 bytes in one event.
        for _ in 0..<4 {
            guard !sent.isEmpty else { break }
            if Double.random(in: 0..<1, using: &dice) < loss { break }
            eventBytes += 245
            while let first = sent.first, eventBytes >= first.bytes {
                eventBytes -= first.bytes
                sent.removeFirst()
                arriving.append((now + 8, first.payload))
            }
            if sent.isEmpty { eventBytes = 0 }
        }
    }
}

/// What both people heard.
struct WayResult {
    struct Side {
        var played = 0
        var captured = 0
        var delays: [Double] = []
        var hole = 0
        var longestHole = 0
        var concealed = 0

        mutating func heard(_ index: Int?, at now: Double) {
            guard let index else {
                guard played > 0 else { return }
                hole += 1
                concealed += 1
                longestHole = max(longestHole, hole)
                return
            }
            played += 1
            hole = 0
            delays.append(now + 20 - Double((index + 1) * 20))
        }
        var lost: Double { 100 * Double(captured - played) / Double(max(1, captured)) }
        var delay: Double { delays.isEmpty ? 0 : delays.reduce(0, +) / Double(delays.count) }
    }
    var here = Side()
    var there = Side()
    var moves: [(at: Double, to: TransportKind, why: WayReason?)] = []
    var doubled = 0.0
    var weak = 0.0

    /// Of several runs: the longest hole of any, and means.
    static func row(_ runs: [WayResult]) -> String {
        func mean(_ value: (WayResult) -> Double) -> Double { runs.map(value).reduce(0, +) / Double(runs.count) }
        let holes = runs.map { max($0.here.longestHole, $0.there.longestHole) * 20 }.sorted()
        let moves = runs.map(\.moves.count)
        return String(
            format: "hole %5d ms (median %5d)  lost %5.1f %%  made up %5.1f s  delay %4.0f/%4.0f ms  moves %d...%d  doubled %4.1f %%",
            holes.last!, holes[holes.count / 2], mean { max($0.here.lost, $0.there.lost) }, mean { Double($0.here.concealed + $0.there.concealed) / 50 },
            mean(\.here.delay), mean(\.there.delay), moves.min()!, moves.max()!, mean(\.doubled) * 100
        )
    }
}

/// Runs a call with the rules of today, or with the real meter, chooser and jitter buffer on two ways.
struct WayModel {
    enum Rules { case today, twoWays }

    private struct Leg {
        var up: ModelPipe
        var down: ModelPipe
        var isOpen = false
        var flowsHere = false
        var flowsThere = false
        /// What each side sent last there.
        var lastUp = -1
        var lastDown = -1
        var received: UInt32 = 0
        var late: UInt32 = 0
        var lastIn: UInt32?
        init(_ kind: TransportKind) {
            up = ModelPipe(kind: kind)
            down = ModelPipe(kind: kind)
        }
    }

    static func run(_ rules: Rules, _ c: WayConditions, seconds: Int = 120, seed: UInt64 = 1, start: TransportKind? = nil, log: Bool = false) -> WayResult {
        var dice = Dice(seed)
        var result = WayResult()
        var legs: [TransportKind: Leg] = [.tcp: Leg(.tcp), .ble: Leg(.ble)]
        var controlUp: [TransportKind: ModelPipe] = [.tcp: ModelPipe(kind: .tcp), .ble: ModelPipe(kind: .ble)]
        var controlDown = controlUp
        var pings: [Int: (kind: TransportKind, at: Double)] = [:]
        var nextPing = 0
        var here = JitterBuffer(), there = JitterBuffer()
        var meters: [TransportKind: WayMeter] = [.tcp: WayMeter(kind: .tcp), .ble: WayMeter(kind: .ble)]
        func has(_ kind: TransportKind, _ s: Double) -> Bool { kind == .tcp ? c.hasWifi(s) : c.hasBLE(s) }
        var primary = start ?? (has(.tcp, 0) ? .tcp : .ble)
        legs[primary]!.isOpen = true
        legs[primary]!.flowsHere = true
        legs[primary]!.flowsThere = true
        meters[primary]!.flows(true, now: .zero)
        var chooser = WayChooser(primary: primary, now: .zero)
        var opening: (kind: TransportKind, at: Double)?
        var sentUp = 0, sentDown = 0
        var recentUp: [Int] = [], recentDown: [Int] = []
        var lastSpoke: Double?
        var lastHeard = 0.0
        var asked: Double?
        var todayReopensAt: Double?
        var doubledTicks = 0, ticks = 0, weakTicks = 0
        func bytes(_ kind: TransportKind) -> Int { kind == .tcp ? 674 : AirModel.record }

        for now in stride(from: 0.0, to: Double(seconds) * 1000, by: 5) {
            let s = now / 1000, t = Duration.milliseconds(now)
            // The phone's capture: three frames every 60 ms. Ours: one every 20 ms.
            if now.truncatingRemainder(dividingBy: 60) == 0, now > 0 {
                for _ in 0..<3 {
                    result.here.captured += 1
                    recentDown.append(sentDown)
                    if recentDown.count > 8 { recentDown.removeFirst() }
                    for kind in TransportKind.allCases where legs[kind]!.isOpen && legs[kind]!.flowsThere {
                        legs[kind]!.down.offer(.frame(sentDown), bytes: bytes(kind), now: now)
                        legs[kind]!.lastDown = sentDown
                    }
                    sentDown += 1
                }
            }
            if now.truncatingRemainder(dividingBy: 20) == 0, now > 0 {
                result.there.captured += 1
                recentUp.append(sentUp)
                if recentUp.count > 8 { recentUp.removeFirst() }
                for kind in TransportKind.allCases where legs[kind]!.isOpen && legs[kind]!.flowsHere {
                    legs[kind]!.up.offer(.frame(sentUp), bytes: bytes(kind), now: now)
                    legs[kind]!.lastUp = sentUp
                }
                sentUp += 1
            }
            func flowsThere(_ kind: TransportKind, _ on: Bool) {
                if on, !legs[kind]!.flowsThere {
                    for index in recentDown where index > legs[kind]!.lastDown {
                        legs[kind]!.down.offer(.frame(index), bytes: bytes(kind), now: now, limit: 8)
                        legs[kind]!.lastDown = index
                    }
                }
                legs[kind]!.flowsThere = on
            }
            func flowsHere(_ kind: TransportKind, _ on: Bool) {
                guard on != legs[kind]!.flowsHere else { return }
                if on {
                    for index in recentUp where index > legs[kind]!.lastUp {
                        legs[kind]!.up.offer(.frame(index), bytes: bytes(kind), now: now, limit: 8)
                        legs[kind]!.lastUp = index
                    }
                } else {
                    legs[kind]!.up.queue = []
                }
                legs[kind]!.flowsHere = on
                meters[kind]!.flows(on, now: t)
            }
            for kind in TransportKind.allCases {
                // The connection is gone, and both sides know it.
                if legs[kind]!.isOpen, !has(kind, s) {
                    legs[kind] = Leg(kind)
                    meters[kind]!.opened()
                    meters[kind]!.broke(now: t)
                    if rules == .twoWays {
                        for other in TransportKind.allCases where legs[other]!.isOpen { flowsThere(other, true) }
                    }
                }
                if !has(kind, s) {
                    controlUp[kind] = ModelPipe(kind: kind)
                    controlDown[kind] = ModelPipe(kind: kind)
                    pings = pings.filter { $0.value.kind != kind }
                }
                for payload in legs[kind]!.down.step(c, now: now, dice: &dice) {
                    switch payload {
                    case .frame(let index):
                        let inTime = here.insert(Self.data(index), index: UInt32(index), way: kind == .tcp ? 0 : 1, now: t)
                        meters[kind]!.arrived(index: UInt32(index), inTime: inTime, now: t)
                        lastSpoke = now
                        lastHeard = now
                        if rules == .twoWays, !legs[kind]!.flowsHere, meters[primary]!.silence(t).map({ $0 > .milliseconds(100) }) ?? true { flowsHere(kind, true) }
                    case .report(let report): meters[kind]!.reported(report, index: UInt32(max(0, sentUp - 1)), now: t)
                    default: break
                    }
                }
                for payload in legs[kind]!.up.step(c, now: now, dice: &dice) {
                    switch payload {
                    case .frame(let index):
                        legs[kind]!.received += 1
                        legs[kind]!.lastIn = UInt32(index)
                        if !there.insert(Self.data(index), index: UInt32(index), way: kind == .tcp ? 0 : 1, now: t) { legs[kind]!.late += 1 }
                    case .flow(let on): flowsThere(kind, on)
                    default: break
                    }
                }
                for payload in controlUp[kind]!.step(c, now: now, dice: &dice) {
                    if case .ping(let id) = payload { controlDown[kind]!.offer(.pong(id), bytes: 60, now: now) }
                }
                for payload in controlDown[kind]!.step(c, now: now, dice: &dice) {
                    if case .pong(let id) = payload, let ping = pings.removeValue(forKey: id) {
                        meters[kind]!.pinged(.milliseconds(now - ping.at), now: t)
                        if ping.at == asked { asked = nil }
                    }
                }
                if rules == .twoWays, legs[kind]!.isOpen, legs[kind]!.flowsThere, now.truncatingRemainder(dividingBy: 500) == 0 {
                    legs[kind]!.down.offer(.report(AudioReport(last: legs[kind]!.lastIn, received: legs[kind]!.received, late: legs[kind]!.late)), bytes: 46, now: now)
                }
            }
            func ping(_ kind: TransportKind) {
                nextPing += 1
                pings[nextPing] = (kind, now)
                controlUp[kind]!.offer(.ping(nextPing), bytes: 60, now: now)
            }
            switch rules {
            case .today:
                let other: TransportKind = primary == .tcp ? .ble : .tcp
                if let at = todayReopensAt {
                    if now >= at {
                        todayReopensAt = nil
                        if has(primary, s) {
                            legs[primary]!.isOpen = true
                            legs[primary]!.flowsHere = true
                            legs[primary]!.flowsThere = true
                            // A new connection begins with index 0 and an empty buffer.
                            here = JitterBuffer()
                            there = JitterBuffer()
                            lastHeard = now
                            result.moves.append((s, primary, nil))
                        }
                    }
                } else if !legs[primary]!.isOpen {
                    if has(other, s) { primary = other }
                    // Until the phone agreed: an L2CAP channel or a TCP connection, the handshake and START.
                    todayReopensAt = now + (primary == .ble ? 280 : 90)
                } else if now - lastHeard >= 500, has(other, s) {
                    if let at = asked {
                        if now - at >= 1000 {
                            legs[primary] = Leg(primary)
                            asked = nil
                        }
                    } else if now - lastHeard < 520 || Int(now - lastHeard) % 2000 < 5 {
                        ping(primary)
                        asked = now
                    }
                } else if now - lastHeard < 500 {
                    asked = nil
                }
            case .twoWays:
                guard Int(now) % 50 == 0 else { break }
                if Int(now) % 2000 == 0 { for kind in TransportKind.allCases where has(kind, s) { ping(kind) } }
                for (id, value) in pings where now - value.at >= 1500 {
                    meters[value.kind]!.pinged(nil, now: t)
                    pings[id] = nil
                }
                if let open = opening, now >= open.at {
                    opening = nil
                    let works = has(open.kind, s) && (open.kind == .tcp ? c.wifi(s) : c.ble(s)) > 0.1
                    if works {
                        legs[open.kind] = Leg(open.kind)
                        legs[open.kind]!.isOpen = true
                        meters[open.kind]!.opened()
                    }
                    chooser.opened(works)
                }
                var ways: [TransportKind: WayChooser.Way] = [:]
                let speaks = lastSpoke.map { now - $0 < 3000 } ?? false
                for kind in TransportKind.allCases {
                    let onTheWay = kind == .tcp ? legs[kind]!.up.sent.count { if case .frame = $0.payload { true } else { false } } : 0
                    meters[kind]!.sending(waiting: .milliseconds(legs[kind]!.up.waiting(now)), unacknowledged: .milliseconds(20 * onTheWay), dropped: legs[kind]!.up.dropped, sent: legs[kind]!.received > 0, now: t)
                    ways[kind] = .init(sample: meters[kind]!.sample(speaks: speaks, now: t), isOpen: legs[kind]!.isOpen, isPossible: has(kind, s) && opening == nil)
                }
                let decision = chooser.decide(ways, now: t)
                if let kind = decision.opens { opening = (kind, now + (kind == .ble ? 280 : 90)) }
                if let why = decision.moved {
                    result.moves.append((s, decision.primary, why))
                    if log { print("  \(s) s: \(decision.primary) \(why) tcp \(Int(ways[.tcp]!.sample.score)) ble \(Int(ways[.ble]!.sample.score))") }
                }
                if log, Int(now) % 1000 == 0 {
                    print("  \(s): \(primary) \(decision.flowing.count) tcp \(Int(ways[.tcp]!.sample.score))/\(Int(ways[.tcp]!.sample.predicted)) \(ways[.tcp]!.sample.isReady) ble \(Int(ways[.ble]!.sample.score))/\(Int(ways[.ble]!.sample.predicted)) \(ways[.ble]!.sample.isReady) targets \(here.target) \(there.target)")
                }
                primary = decision.primary
                here.isPatient = decision.isWeak
                for kind in TransportKind.allCases where legs[kind]!.isOpen {
                    let on = decision.flowing.contains(kind)
                    guard on != legs[kind]!.flowsHere else { continue }
                    flowsHere(kind, on)
                    legs[kind]!.up.offer(.flow(on), bytes: 45, now: now)
                }
                ticks += 1
                if decision.flowing.count > 1 { doubledTicks += 1 }
                if decision.isWeak { weakTicks += 1 }
            }
            if now.truncatingRemainder(dividingBy: 20) == 10 {
                defer {
                    if log, result.here.hole == 5 || result.there.hole == 5 { print("  \(s) s: a hole, here \(result.here.hole) there \(result.there.hole)") }
                    if log, max(result.here.hole, result.there.hole) > 5, Int(now) % 100 == 10 { print("  \(s) s: still, here \(result.here.hole) there \(result.there.hole)") }
                }
                result.here.heard(Self.index(here.pull()), at: now)
                result.there.heard(Self.index(there.pull()), at: now)
            }
        }
        result.doubled = Double(doubledTicks) / Double(max(1, ticks))
        result.weak = Double(weakTicks) / Double(max(1, ticks))
        return result
    }

    private static func data(_ index: Int) -> Data { withUnsafeBytes(of: UInt32(index).bigEndian) { Data($0) } }
    private static func index(_ output: JitterBuffer.Output) -> Int? {
        guard case .frame(let data) = output else { return nil }
        return Int(data.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
    }
}
