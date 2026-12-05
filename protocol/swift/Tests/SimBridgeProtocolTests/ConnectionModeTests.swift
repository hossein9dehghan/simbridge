import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Connection mode, pure", .timeLimit(.minutes(2)))
struct ConnectionModeTests {
    private func selector(_ mode: ConnectionMode, foreground: Bool = true, call: Bool = false) -> TransportSelector {
        var selector = TransportSelector()
        selector.mode = mode
        selector.foreground = foreground
        selector.callActive = call
        selector.bleAvailable = true
        selector.setTCPAvailable(true, isNew: true)
        selector.setEnabled(true)
        return selector
    }

    private static let cases: [(ConnectionMode, Bool, Bool, Set<TransportKind>)] = [
        (.automatic, true, false, [.tcp, .ble]), (.automatic, false, false, [.ble]), (.automatic, false, true, [.tcp, .ble]),
        (.bluetoothOnly, true, false, [.ble]), (.bluetoothOnly, false, true, [.ble]), (.bluetoothOnly, true, true, [.ble]),
        (.wifiOnly, true, false, [.tcp]), (.wifiOnly, false, false, []), (.wifiOnly, false, true, [.tcp]),
    ]

    @Test(arguments: cases)
    func whatIsConnected(mode: ConnectionMode, foreground: Bool, call: Bool, kinds: Set<TransportKind>) {
        let selector = selector(mode, foreground: foreground, call: call)
        #expect(selector.plan(now: .zero).attempts == kinds && selector.plan(now: .zero).close.isEmpty)
        #expect(selector.wantsWifi == kinds.contains(.tcp) && selector.wantsBluetooth == (mode != .wifiOnly))
    }

    /// Every change of the mode with both sessions open: what is not allowed goes, and nothing else.
    @Test(arguments: ConnectionMode.allCases, ConnectionMode.allCases)
    func changes(from: ConnectionMode, to: ConnectionMode) {
        var selector = selector(from)
        let open = TransportKind.allCases.filter(from.allows)
        for kind in open {
            selector.established(kind, now: .zero)
            selector.confirmed(kind)
        }
        selector.mode = to
        let plan = selector.plan(now: .seconds(1))
        #expect(plan.close == Set(open.filter { !to.allows($0) }))
        #expect(plan.attempts == Set(TransportKind.allCases.filter { to.allows($0) && !open.contains($0) }))
        for kind in plan.close { selector.closedLocally(kind) }
        #expect(selector.active.map(to.allows) ?? true)
        #expect(selector.plan(now: .seconds(1)).close.isEmpty)
    }

    /// There is nothing to hand over to: the socket stays until iOS takes it.
    @Test func wifiOnlyKeepsItsSessionInTheBackground() {
        var selector = selector(.wifiOnly)
        selector.established(.tcp, now: .zero)
        selector.confirmed(.tcp)
        selector.foreground = false
        #expect(selector.plan(now: .seconds(1)) == .init())
        selector.closed(.tcp, now: .seconds(2), random: 0)
        #expect(selector.plan(now: .seconds(99)).attempts.isEmpty)
    }

    @Test func anUnconfirmedSessionIsClosedToo() {
        var selector = selector(.automatic)
        selector.established(.tcp, now: .zero)
        selector.mode = .bluetoothOnly
        #expect(selector.plan(now: .zero).close == [.tcp] && selector.confirmed.isEmpty)
    }

    @Test func aChangedNetworkForgetsTheWait() {
        var selector = selector(.wifiOnly)
        selector.failed(.tcp, now: .zero, random: 0)
        #expect(selector.plan(now: .milliseconds(1)).attempts.isEmpty)
        selector.retryNow(.tcp)
        #expect(selector.plan(now: .milliseconds(1)).attempts == [.tcp])
    }
}

@Suite("Wi-Fi diagnosis", .timeLimit(.minutes(2)))
struct WifiDiagnosisTests {
    private let wifi = NetworkPath(isOnWifi: true, interfaces: ["en0"])

    private func searching(_ path: NetworkPath?) -> WifiDiagnosis {
        var diagnosis = WifiDiagnosis()
        if let path { diagnosis.changed(path, now: .zero) }
        diagnosis.searching(true, now: .zero)
        return diagnosis
    }

    @Test func nothingIsSaidWithoutObservation() {
        var diagnosis = WifiDiagnosis()
        #expect(diagnosis.problem(isOpen: false, now: .seconds(99)) == nil && diagnosis.wakeAt(now: .zero) == nil)
        // It looks, but what this iPhone is connected to is not known.
        diagnosis = searching(nil)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(99)) == nil)
        // It is found and nothing failed.
        diagnosis = searching(wifi)
        diagnosis.found(true, isNew: true, now: .seconds(1))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(99)) == nil && diagnosis.wakeAt(now: .seconds(2)) == nil)
    }

    @Test func notFoundTakesTime() {
        var diagnosis = searching(wifi)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(7)) == nil && diagnosis.wakeAt(now: .seconds(7)) == .seconds(8))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(8)) == .notFound && diagnosis.wakeAt(now: .seconds(8)) == nil)
        #expect(diagnosis.problem(isOpen: true, now: .seconds(8)) == nil)
        // Another Wi-Fi: it begins again.
        diagnosis.changed(NetworkPath(isOnWifi: true, interfaces: ["en0", "x"]), now: .seconds(20))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(27)) == nil)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(28)) == .notFound)
        // The same again changes nothing.
        diagnosis.changed(NetworkPath(isOnWifi: true, interfaces: ["en0", "x"]), now: .seconds(40))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(40)) == .notFound)
        // It was there and went away.
        diagnosis.found(true, isNew: true, now: .seconds(41))
        diagnosis.found(false, isNew: false, now: .seconds(50))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(51)) == nil)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(58)) == .notFound)
        // Not looked for any more (background, denied): nothing can be said.
        diagnosis.searching(false, now: .seconds(59))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(99)) == nil)
    }

    @Test func withoutWifi() {
        let diagnosis = searching(NetworkPath(isOnWifi: false, interfaces: ["pdp_ip0"]))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(8)) == .notOnWifi)
        // The hotspot of this iPhone: no Wi-Fi of its own, and the phone shows up all the same.
        var host = diagnosis
        host.found(true, isNew: true, now: .seconds(9))
        #expect(host.problem(isOpen: false, now: .seconds(30)) == nil)
    }

    @Test func foundButOutOfReach() {
        var diagnosis = searching(wifi)
        diagnosis.found(true, isNew: true, now: .seconds(1))
        diagnosis.failed(.noAnswer)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(12)) == nil, "once may be chance")
        diagnosis.failed(.noAnswer)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(30)) == .unreachable)
        // It was reached: what came before says nothing.
        diagnosis.connected()
        diagnosis.failed(.noAnswer)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(40)) == nil)
        // Refused means that it was reached.
        diagnosis.failed(.refused)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(41)) == nil)
        diagnosis.failed(.refused)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(42)) == .refused)
        diagnosis.failed(.other)
        #expect(diagnosis.problem(isOpen: false, now: .seconds(43)) == nil)
        // A new advertisement is a new chance.
        diagnosis.failed(.noAnswer)
        diagnosis.failed(.noAnswer)
        diagnosis.found(true, isNew: true, now: .seconds(44))
        #expect(diagnosis.problem(isOpen: false, now: .seconds(45)) == nil)
    }

    @Test func tunnel() {
        var diagnosis = searching(wifi)
        #expect(!diagnosis.hasTunnel)
        diagnosis.changed(NetworkPath(isOnWifi: true, hasTunnel: true, interfaces: ["utun4", "en0"]), now: .seconds(1))
        #expect(diagnosis.hasTunnel && diagnosis.problem(isOpen: false, now: .seconds(2)) == nil, "a VPN alone is no problem")
    }
}
