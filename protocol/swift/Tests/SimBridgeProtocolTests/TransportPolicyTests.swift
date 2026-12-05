import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Reconnect backoff", .timeLimit(.minutes(2)))
struct BackoffTests {
    @Test func doublesUpToTheMaximum() {
        var backoff = ReconnectBackoff(initial: .seconds(1), maximum: .seconds(10), jitter: 0)
        #expect((0..<6).map { _ in backoff.nextDelay() } == [1, 2, 4, 8, 10, 10].map { .seconds($0) })
        for _ in 0..<200 { #expect(backoff.nextDelay() == .seconds(10)) }
        backoff.reset()
        #expect(backoff.nextDelay() == .seconds(1))
    }

    @Test func jitterOnlyShortens() {
        for random in [0.0, 0.5, 0.999] {
            var backoff = ReconnectBackoff(initial: .seconds(1), maximum: .seconds(10), jitter: 0.2)
            let delay = backoff.nextDelay(random: random)
            #expect(delay <= .seconds(1) && delay >= .milliseconds(800))
            #expect(abs(delay / .seconds(1) - (1 - 0.2 * random)) < 1e-9)
        }
    }

    @Test func firstRetriesMeetTheReconnectGoal() {
        var backoff = ReconnectBackoff()
        let total = backoff.nextDelay(random: 0) + backoff.nextDelay(random: 0) + backoff.nextDelay(random: 0)
        #expect(total < .seconds(5))
    }

    @Test func penaltyBox() {
        var box = PenaltyBox<Int>(template: .init(initial: .seconds(1), maximum: .seconds(4), jitter: 0), capacity: 3)
        #expect(!box.isPenalized(1, now: .zero))
        box.penalize(1, now: .zero)
        #expect(box.isPenalized(1, now: .milliseconds(999)))
        #expect(!box.isPenalized(1, now: .seconds(1)))
        box.penalize(1, now: .seconds(1))
        #expect(box.isPenalized(1, now: .milliseconds(2999)))
        #expect(box.nextExpiry(now: .seconds(2)) == .seconds(3))
        box.forgive(1)
        box.penalize(1, now: .seconds(5))
        #expect(!box.isPenalized(1, now: .seconds(6)))
        // Bounded: strangers cannot grow it.
        for id in 10..<100 { box.penalize(id, now: .seconds(id)) }
        #expect((0..<100).filter { box.isPenalized($0, now: .zero) }.count == 3)
    }
}

@Suite("Transport selection", .timeLimit(.minutes(2)))
struct SelectorTests {
    private func make(tcp: Bool = false, ble: Bool = false) -> TransportSelector {
        var selector = TransportSelector(backoff: .init(initial: .seconds(1), maximum: .seconds(8), jitter: 0))
        selector.setEnabled(true)
        if tcp { selector.setTCPAvailable(true, isNew: true) }
        selector.bleAvailable = ble
        return selector
    }

    @Test func nothingWithoutEnableOrTransport() {
        var selector = TransportSelector()
        selector.bleAvailable = true
        #expect(selector.plan(now: .zero) == .init())
        #expect(make().plan(now: .zero) == .init())
    }

    @Test func bothAreConnected() {
        var selector = make(tcp: true, ble: true)
        #expect(selector.plan(now: .zero) == .init(attempts: [.tcp, .ble]))
        selector.established(.tcp, now: .zero)
        selector.confirmed(.tcp)
        #expect(selector.plan(now: .zero) == .init(attempts: [.ble]))
        selector.established(.ble, now: .zero)
        #expect(selector.plan(now: .zero) == .init())
    }

    @Test func tcpIsActiveOnceThePhoneAcceptedIt() {
        var selector = make(tcp: true, ble: true)
        #expect(selector.active == nil)
        selector.established(.ble, now: .zero)
        #expect(selector.active == nil)
        selector.confirmed(.ble)
        #expect(selector.active == .ble)
        selector.established(.tcp, now: .zero)
        #expect(selector.active == .ble)
        selector.confirmed(.tcp)
        #expect(selector.active == .tcp)
        selector.closed(.tcp, now: .seconds(1))
        #expect(selector.active == .ble)
        selector.closed(.ble, now: .seconds(1))
        #expect(selector.active == nil)
    }

    @Test func confirmationOfAClosedSessionIsIgnored() {
        var selector = make(ble: true)
        selector.confirmed(.ble)
        #expect(selector.active == nil)
        selector.closed(.ble, now: .zero)
        #expect(selector.plan(now: .zero).attempts == [.ble])
    }

    @Test func failureBacksOffOneTransportOnly() {
        var selector = make(tcp: true, ble: true)
        selector.failed(.tcp, now: .seconds(3))
        #expect(selector.plan(now: .seconds(3)) == .init(attempts: [.ble], wakeAt: .seconds(4)))
        #expect(selector.plan(now: .seconds(4)).attempts == [.tcp, .ble])
        selector.failed(.tcp, now: .seconds(4))
        #expect(selector.plan(now: .milliseconds(5999)).attempts == [.ble])
        #expect(selector.plan(now: .seconds(6)).attempts == [.tcp, .ble])
        selector.failed(.ble, now: .seconds(6))
        selector.failed(.tcp, now: .seconds(6))
        #expect(selector.plan(now: .seconds(6)) == .init(attempts: [], wakeAt: .seconds(7)))
    }

    @Test func backgroundClosesTCPOnlyWhenBLEIsReady() {
        var selector = make(tcp: true, ble: true)
        selector.established(.tcp, now: .zero)
        selector.confirmed(.tcp)
        selector.foreground = false
        #expect(selector.plan(now: .zero) == .init(attempts: [.ble]))
        selector.established(.ble, now: .zero)
        #expect(selector.plan(now: .zero) == .init())
        selector.confirmed(.ble)
        #expect(selector.plan(now: .zero) == .init(close: [.tcp]))
        selector.closedLocally(.tcp)
        // Not a failure, and not connected again in the background.
        #expect(selector.plan(now: .zero) == .init())
        selector.foreground = true
        #expect(selector.plan(now: .zero) == .init(attempts: [.tcp]))
    }

    @Test func aCallKeepsTCPInTheBackground() {
        var selector = make(tcp: true, ble: true)
        for kind in TransportKind.allCases {
            selector.established(kind, now: .zero)
            selector.confirmed(kind)
        }
        selector.callActive = true
        selector.foreground = false
        #expect(selector.wantsWifi && selector.plan(now: .zero) == .init())
        selector.callActive = false
        #expect(!selector.wantsWifi && selector.plan(now: .zero) == .init(close: [.tcp]))
    }

    @Test func shortOrUnacceptedTCPSessionsKeepBackingOffStableOnesReset() {
        var selector = make(tcp: true)
        var now = Duration.zero
        var delays: [Duration] = []
        for lived in [9, 9, 60] {
            selector.established(.tcp, now: now)
            // The long one was never accepted by the phone.
            if lived < 10 { selector.confirmed(.tcp) }
            now += .seconds(lived)
            selector.closed(.tcp, now: now)
            let wake = selector.plan(now: now).wakeAt!
            delays.append(wake - now)
            now = wake
        }
        #expect(delays == [1, 2, 4].map { .seconds($0) })
        selector.established(.tcp, now: now)
        selector.confirmed(.tcp)
        now += .seconds(10)
        selector.closed(.tcp, now: now)
        #expect(selector.plan(now: now).wakeAt == now + .seconds(1))
    }

    /// transport.md, "Sleeping phones": a lost Bluetooth connection is looked for at once; only a failed handshake waits, and
    /// only in the foreground.
    @Test(arguments: [true, false]) func bluetoothWaitsOnlyForAFailedHandshakeInTheForeground(foreground: Bool) {
        var selector = make(ble: true)
        selector.foreground = foreground
        for lived in [0, 1, 1000] {
            selector.established(.ble, now: .zero)
            selector.confirmed(.ble)
            selector.closed(.ble, now: .seconds(lived))
            #expect(selector.plan(now: .seconds(lived)).attempts.contains(.ble))
        }
        selector.established(.ble, now: .zero)
        selector.closed(.ble, now: .seconds(1))
        #expect(selector.plan(now: .seconds(1)).attempts.contains(.ble) == !foreground)
        selector.failed(.ble, now: .seconds(1))
        #expect(selector.plan(now: .seconds(1)).attempts.contains(.ble) == !foreground)
        // Going to the background ends the wait.
        selector.foreground = false
        #expect(selector.plan(now: .seconds(1)).attempts.contains(.ble) && selector.plan(now: .seconds(1)).wakeAt == nil)
    }

    @Test func newAdvertisementAndRetryNowClearTheBackoff() {
        var selector = make(tcp: true)
        for _ in 0..<5 { selector.failed(.tcp, now: .zero) }
        #expect(selector.plan(now: .seconds(1)).attempts == [])
        selector.setTCPAvailable(true, isNew: false)
        #expect(selector.plan(now: .seconds(1)).attempts == [])
        selector.setTCPAvailable(true, isNew: true)
        #expect(selector.plan(now: .seconds(1)).attempts == [.tcp])
        selector.failed(.tcp, now: .seconds(1))
        selector.retryNow()
        #expect(selector.plan(now: .seconds(1)).attempts == [.tcp])
    }

    @Test func unavailableTransportsAreCancelled() {
        var selector = make(tcp: true, ble: true)
        selector.setTCPAvailable(false, isNew: false)
        selector.bleAvailable = false
        #expect(selector.plan(now: .seconds(5)) == .init())
        selector.bleAvailable = true
        selector.established(.ble, now: .seconds(5))
        selector.setEnabled(false)
        #expect(selector.plan(now: .seconds(5)) == .init() && selector.active == nil)
    }
}

@Suite("Repeated messages", .timeLimit(.minutes(2)))
struct RepeatFilterTests {
    private func received(_ id: Int64, _ body: String = "x") -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.smsReceived.message.id = id
        envelope.smsReceived.message.body = body
        return envelope
    }
    private func status(_ id: String, _ state: SBSmsStatus.State, request: UInt64 = 0) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.requestID = request
        envelope.smsStatus.clientMessageID = id
        envelope.smsStatus.state = state
        return envelope
    }

    @Test func receivedByID() {
        var filter = RepeatFilter<Int>()
        #expect(filter.receive(received(7), from: 1) == .new(.received(id: 7)))
        // By id, whatever the rest says.
        #expect(filter.receive(received(7, "other"), from: 2) == .waiting)
        #expect(filter.receive(received(8), from: 3) == .new(.received(id: 8)))
        // Every place the message came from gets its Ack, once.
        #expect(filter.acknowledge(.received(id: 7)) == [1, 2])
        #expect(filter.acknowledge(.received(id: 7)) == [])
        #expect(filter.receive(received(7), from: 4) == .stored)
        #expect(filter.acknowledge(.received(id: 8)) == [3])
        #expect(filter.acknowledge(.received(id: 99)) == [])
    }

    @Test func reusedIDIsAnotherMessage() {
        var filter = RepeatFilter<Int>()
        func dated(_ date: UInt64) -> SBEnvelope {
            var envelope = received(7)
            envelope.smsReceived.message.dateMs = date
            return envelope
        }
        #expect(filter.receive(dated(1), from: 1) == .new(.received(id: 7, dateMs: 1)))
        #expect(filter.receive(dated(2), from: 2) == .new(.received(id: 7, dateMs: 2)))
        #expect(filter.receive(dated(1), from: 3) == .waiting)
        #expect(filter.acknowledge(.received(id: 7, dateMs: 1)) == [1, 3])
        #expect(filter.receive(dated(2), from: 4) == .waiting)
        #expect(filter.receive(dated(1), from: 5) == .stored)
    }

    @Test func withoutIDByContent() {
        var filter = RepeatFilter<Int>()
        guard case .new = filter.receive(received(0, "a"), from: 1), case .new = filter.receive(received(0, "b"), from: 1) else {
            Issue.record("lost")
            return
        }
        #expect(filter.receive(received(0, "a"), from: 2) == .waiting)
    }

    @Test func statusByContent() {
        var filter = RepeatFilter<Int>()
        guard case .new(let sent) = filter.receive(status("a", .sent, request: 1), from: 1) else {
            Issue.record("not new")
            return
        }
        // The request id is not content.
        #expect(filter.receive(status("a", .sent, request: 9), from: 2) == .waiting)
        for other in [status("a", .delivered), status("b", .sent)] {
            guard case .new = filter.receive(other, from: 3) else {
                Issue.record("not new")
                return
            }
        }
        #expect(filter.acknowledge(sent) == [1, 2])
        #expect(filter.receive(status("a", .sent), from: 4) == .stored)
    }

    @Test func othersAreOrdinary() {
        var filter = RepeatFilter<Int>()
        var call = SBEnvelope()
        call.callState.callID = "x"
        for _ in 0..<2 {
            #expect(filter.receive(call, from: 1) == .ordinary)
            #expect(filter.receive(SBEnvelope(), from: 1) == .ordinary)
        }
    }

    @Test func boundedOldestFirst() {
        var filter = RepeatFilter<Int>(capacity: 3)
        for id in 1...4 { #expect(filter.receive(received(Int64(id)), from: id) == .new(.received(id: Int64(id)))) }
        #expect(filter.receive(received(4), from: 0) == .waiting)
        #expect(filter.receive(received(2), from: 0) == .waiting)
        #expect(filter.receive(received(1), from: 0) == .new(.received(id: 1)))
    }
}

@Suite("Calls", .timeLimit(.minutes(2)))
struct CallTrackerTests {
    private func state(_ sequence: UInt64, _ state: SBCallState.State, _ id: String = "c") -> SBCallState {
        var call = SBCallState()
        call.callID = id
        call.state = state
        call.sequence = sequence
        return call
    }

    private func snapshot(_ calls: SBCallState...) -> SBCallSnapshot {
        var snapshot = SBCallSnapshot()
        snapshot.calls = calls
        return snapshot
    }

    private let whole: [SBCallState.State] = [.ringing, .active, .holding, .active, .holding, .active, .ended]

    @Test func everyStateOnceFromTwoSessionsInAnyInterleaving() {
        let call = whole.enumerated().map { state(UInt64($0.offset + 1), $0.element) }
        var random = SeededRandom(seed: 3)
        for _ in 0..<200 {
            var tracker = CallTracker()
            var left: [UInt64: ArraySlice<SBCallState>] = [1: call[...], 2: call[...]]
            var got: [SBCallState.State] = []
            while let session = left.filter({ !$0.value.isEmpty }).keys.sorted().randomElement(using: &random) {
                let next = left[session]!.removeFirst()
                if tracker.apply(next, on: session) { got.append(next.state) }
            }
            #expect(got == whole)
            #expect(tracker.live.isEmpty)
        }
    }

    @Test func onlyALargerSequenceCounts() {
        var tracker = CallTracker()
        var got: [Bool] = []
        for next in [state(2, .active), state(1, .ringing), state(2, .holding), state(0, .ended), state(4, .holding), state(3, .active)] {
            got.append(tracker.apply(next, on: 1))
        }
        #expect(got == [true, false, false, false, true, false])
    }

    @Test func nothingAfterTheEnd() {
        var tracker = CallTracker()
        let first = tracker.apply(state(3, .ended), on: 1)
        let later = tracker.apply(state(4, .ringing), on: 1)
        let inSnapshot = tracker.apply(snapshot(state(5, .active)), on: 2)
        #expect(first && !later)
        #expect(inSnapshot == .init())
    }

    @Test func invalidStatesAreIgnoredAndUseNothingUp() {
        var tracker = CallTracker()
        let bad = [
            state(0, .ringing), state(1, .ringing, ""), state(1, .ringing, String(repeating: "x", count: 65)),
            state(9, .unspecified), state(9, .UNRECOGNIZED(77)),
        ].map { tracker.apply($0, on: 1) }
        #expect(!bad.contains(true))
        let good = tracker.apply(state(1, .ringing), on: 1)
        #expect(good)
    }

    @Test func aSnapshotEndsWhatItDoesNotListAndAppliesTheRest() {
        var tracker = CallTracker()
        for id in ["a", "b", "c"] { _ = tracker.apply(state(1, .ringing, id), on: 1) }
        _ = tracker.apply(state(2, .ended, "c"), on: 1)
        let result = tracker.apply(snapshot(state(2, .active, "b"), state(1, .dialing, "d")), on: 2)
        #expect(result.ended == ["a"])
        #expect(result.updated.map(\.callID) == ["b", "d"])
        let empty = tracker.apply(snapshot(), on: 3)
        #expect(empty.ended == ["b", "d"] && empty.updated.isEmpty)
        let again = tracker.apply(snapshot(), on: 4)
        #expect(again == .init())
    }

    @Test func aSnapshotIsNoNewsForWhatIsKnown() {
        var tracker = CallTracker()
        _ = tracker.apply(state(2, .active), on: 1)
        let result = tracker.apply(snapshot(state(2, .active)), on: 2)
        #expect(result == .init())
        #expect(tracker.live == ["c"])
    }

    /// Bluetooth delivers a new call before the snapshot of a Wi-Fi session that was opened just before the call.
    @Test func aCallThatOvertookTheSnapshotComesBack() {
        var tracker = CallTracker()
        _ = tracker.apply(state(1, .ringing), on: 1)
        let result = tracker.apply(snapshot(), on: 2)
        #expect(result.ended == ["c"])
        let late = tracker.apply(state(1, .ringing), on: 1)
        #expect(!late, "the older session may be behind")
        let newer = tracker.apply(state(1, .ringing), on: 2)
        #expect(newer)
        let end = tracker.apply(state(2, .ended), on: 1)
        #expect(end && tracker.live.isEmpty)
    }

    @Test func aCallThatEndedWhileAwayDoesNotComeBackFromAnOldSession() {
        var tracker = CallTracker()
        _ = tracker.apply(state(1, .ringing), on: 1)
        _ = tracker.apply(snapshot(), on: 2)
        let states = [state(2, .active), state(3, .ended)].map { tracker.apply($0, on: 1) }
        #expect(states == [false, false])
        let onTheSame = tracker.apply(state(3, .ended), on: 2)
        #expect(!onTheSame, "it is over here already")
        let old = tracker.apply(snapshot(state(2, .active)), on: 1)
        #expect(old.updated.isEmpty)
        let late = tracker.apply(snapshot(state(2, .active)), on: 3)
        #expect(late.updated.count == 1)
    }

    @Test func aForgottenCallIsNewsAgain() {
        var tracker = CallTracker()
        _ = tracker.apply(state(2, .active), on: 1)
        tracker.forget("c")
        tracker.forget("unknown")
        #expect(tracker.live.isEmpty)
        let result = tracker.apply(snapshot(state(2, .active)), on: 2)
        #expect(result.updated.count == 1)
    }

    @Test func boundedEndedCallsFirst() {
        var tracker = CallTracker()
        _ = tracker.apply(state(1, .active, "live"), on: 1)
        for id in 0..<200 {
            _ = tracker.apply(state(1, .ringing, "\(id)"), on: 1)
            _ = tracker.apply(state(2, .ended, "\(id)"), on: 1)
        }
        #expect(tracker.live == ["live"])
        let repeated = tracker.apply(state(1, .ringing, "199"), on: 2)
        #expect(!repeated)
        for id in 0..<200 { _ = tracker.apply(state(1, .ringing, "x\(id)"), on: 1) }
        #expect(tracker.live.count == 64)
    }
}
