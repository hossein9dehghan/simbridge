import Foundation
import Testing
@testable import SimBridgeProtocol

/// What the rules of "Two ways" make of situations, against what version 1 does in the same ones. Two minutes of a call each.
struct Situation: Sendable, CustomTestStringConvertible {
    var name: String
    var conditions: WayConditions
    var start: TransportKind?
    /// Most that is allowed: ms without sound at once, moves, % of frames lost.
    var hole: Int
    var moves: ClosedRange<Int>
    var lost: Double

    var testDescription: String { name }

    private static func ramp(_ t: Double, _ from: Double, _ to: Double, _ a: Double, _ b: Double) -> Double {
        t <= from ? a : t >= to ? b : a + (b - a) * (t - from) / (to - from)
    }

    static let all: [Situation] = [
        Situation(name: "home, good Wi-Fi", conditions: .init(), hole: 40, moves: 0...0, lost: 0.5),
        Situation(name: "Bluetooth only (guest network, VPN)", conditions: .init(hasWifi: { _ in false }), hole: 120, moves: 0...0, lost: 0.5),
        Situation(
            name: "congested Wi-Fi: 60 ms jitter, stalls of 0.6 s every 7 s",
            conditions: .init(wifi: { $0.truncatingRemainder(dividingBy: 7) > 6.4 ? 0 : 1 }, wifiJitter: { _ in 60 }), hole: 360, moves: 0...3, lost: 2
        ),
        Situation(
            name: "walking out of Wi-Fi range in 15 s", conditions: .init(wifi: { ramp($0, 30, 45, 1, 0) }), hole: 260, moves: 1...1, lost: 1
        ),
        Situation(
            name: "running out of it in 3 s", conditions: .init(wifi: { ramp($0, 30, 33, 1, 0) }), hole: 420, moves: 1...1, lost: 1
        ),
        Situation(
            name: "out and back again", conditions: .init(wifi: { $0 < 60 ? ramp($0, 30, 45, 1, 0) : ramp($0, 60, 75, 0, 1) }), hole: 260, moves: 2...2, lost: 1
        ),
        Situation(
            name: "Bluetooth weak, Wi-Fi fine (two rooms)", conditions: .init(ble: { _ in 0.15 }), hole: 60, moves: 0...0, lost: 0.5
        ),
        Situation(
            name: "on Bluetooth, and the phone stays behind; Wi-Fi comes at 20 s",
            conditions: .init(ble: { ramp($0, 24, 40, 1, 0) }, hasWifi: { $0 > 20 }), start: .ble, hole: 200, moves: 1...1, lost: 1
        ),
        Situation(name: "Wi-Fi gone without a word", conditions: .init(wifi: { $0 < 30 ? 1 : 0 }), hole: 300, moves: 1...1, lost: 1),
        Situation(name: "Wi-Fi closed (Android switches it off)", conditions: .init(hasWifi: { $0 < 30 }), hole: 160, moves: 1...1, lost: 1),
        Situation(
            name: "hotspot starts: Wi-Fi gone at 30 s, another at 45 s", conditions: .init(hasWifi: { $0 < 30 || $0 > 45 }), hole: 160, moves: 2...2, lost: 1
        ),
        Situation(
            name: "Wi-Fi 4 s there, 4 s gone, all the time", conditions: .init(wifi: { $0.truncatingRemainder(dividingBy: 8) < 4 ? 1 : 0 }),
            hole: 400, moves: 1...4, lost: 3
        ),
        Situation(
            name: "both bad: far Wi-Fi with jitter, Bluetooth through a wall",
            conditions: .init(wifi: { 0.22 + 0.05 * sin($0) }, ble: { 0.3 + 0.05 * cos($0) }, wifiJitter: { _ in 25 }), hole: 900, moves: 0...6, lost: 12
        ),
        Situation(
            name: "Wi-Fi has 200 kbit/s (PCM does not fit)", conditions: .init(wifiRate: { $0 < 20 ? 20_000 : 200 }), hole: 400, moves: 1...1, lost: 2
        ),
    ]
}

/// SIMBRIDGE_WAYLOG=<part of a name> shows what is decided, second by second.
@Suite("Two ways, in words", .enabled(if: ProcessInfo.processInfo.environment["SIMBRIDGE_WAYLOG"] != nil))
struct WayLog {
    @Test func log() {
        let wanted = ProcessInfo.processInfo.environment["SIMBRIDGE_WAYLOG"] ?? ""
        for s in Situation.all where s.name.contains(wanted) { _ = WayModel.run(.twoWays, s.conditions, start: s.start, log: true) }
    }
}

@Suite("Two ways, in a model", .timeLimit(.minutes(5)))
struct WaySimulationTests {
    /// SIMBRIDGE_WAYSEEDS=20 for a table with more runs.
    private static let seeds = UInt64(ProcessInfo.processInfo.environment["SIMBRIDGE_WAYSEEDS"] ?? "") ?? 3

    @Test(arguments: Situation.all)
    func againstToday(_ situation: Situation) {
        var today: [WayResult] = [], new: [WayResult] = []
        for seed in 1...Self.seeds {
            today.append(WayModel.run(.today, situation.conditions, seed: seed, start: situation.start))
            new.append(WayModel.run(.twoWays, situation.conditions, seed: seed, start: situation.start))
        }
        print("WAYS \(situation.name)\n   v1   \(WayResult.row(today))\n   two  \(WayResult.row(new))  \(new[0].moves.map { "\(Int($0.at)) s \($0.to) \($0.why?.rawValue ?? "")" })")
        for result in new {
            #expect(max(result.here.longestHole, result.there.longestHole) * 20 <= situation.hole)
            #expect(situation.moves.contains(result.moves.count))
            #expect(max(result.here.lost, result.there.lost) <= situation.lost)
        }
    }
}
