import Foundation
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// transport.md, "Sleeping phones", with a process that iOS suspends: no timer fires, and only a callback of the Bluetooth
/// system gives it about 10 s. `AwakeClock` is the real one, on a simulated clock.
@Suite("Sleeping phones", .timeLimit(.minutes(3)))
struct SleepingTests {
    /// An app in the background, connected over Bluetooth, and then suspended.
    private final class Sleeper {
        let world: World
        let phone: FakePhone
        var id: UUID

        init(_ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in }, storage: MemoryStorage? = nil) async throws {
            world = World(sleepy: true, storage: storage)
            phone = FakePhone(change)
            id = world.central.add(phone)
        }

        func connect() async throws {
            try await world.client.start()
            await world.client.setForeground(false)
            await world.advance(upTo: .seconds(10)) { await world.phase == .connected(.ble) }
            await suspend()
        }

        /// Whatever still runs comes to rest, and then nothing runs any more.
        func suspend() async {
            await run(.seconds(2))
            world.central.forgetCallbacks()
        }

        /// Time without this process.
        func sleep(_ time: Duration) { world.clock.jump(time) }

        /// The same, and the system's own delays are over.
        func sleepAndElapse(_ time: Duration) async {
            world.clock.jump(time)
            await woken { world.central.elapse() }
        }

        /// Time with it. Timers fire, one tick after the other.
        func run(_ time: Duration) async {
            var passed = Duration.zero
            while passed < time {
                world.clock.advance(.milliseconds(500))
                passed += .milliseconds(500)
                await settle()
            }
        }

        /// iOS wakes the app for this, for 10 s.
        func woken(by event: () -> Void) async {
            event()
            // The callback itself, before any time passes.
            await settle()
            await run(.seconds(10))
        }

        var isConnected: Bool { get async { await world.phase == .connected(.ble) } }
        /// The phone stays the same and takes another address: for iOS it is another peripheral.
        func rotate(reachable: Bool = true) {
            let old = id
            world.central.change(old) { $0.reachable = false; $0.advertises = false }
            id = world.central.add(phone) { $0.reachable = reachable; $0.advertises = reachable }
        }
        func leave() { world.central.change(id) { $0.reachable = false; $0.advertises = false } }
        func comeBack() {
            world.central.change(id) { $0.advertises = true; $0.reachable = true }
            world.central.appear(id)
        }
        func text(_ n: Int64) async {
            let before = world.incoming.count
            phone.send(Fixture.received(n, "text \(n)", requestID: 100 + UInt64(n)))
            await eventually("text \(n)") { world.incoming.count == before + 1 }
            await world.incoming.last?.acknowledge()
            await eventually("ack \(n)") { phone.acks().contains { $0.inReplyTo == 100 + UInt64(n) } }
        }
    }

    // MARK: Loss

    /// The whole reason why texts did not come: everything needed is asked of iOS inside the callback, and nothing waits.
    @Test func aLossWhileSuspended() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.sleep(.seconds(3 * 3600))
        sleeper.leave()
        // Only the callback: not one tick of any clock.
        sleeper.world.central.dropLink(sleeper.id, .timeout)
        await eventually("in the callback") { !sleeper.world.central.asked(in: "disconnected").isEmpty }
        let asked = sleeper.world.central.asked(in: "disconnected")
        #expect(asked.contains("scan") && asked.contains("connect"), "\(asked)")
        #expect(sleeper.world.central.isScanning && sleeper.world.central.pending == [sleeper.id])
        // Suspended at once. Nothing more happens for hours, and the phone comes back.
        sleeper.sleep(.seconds(5 * 3600))
        await sleeper.woken { sleeper.comeBack() }
        #expect(await sleeper.isConnected)
        await sleeper.text(1)
        #expect(sleeper.world.history.contains(.disconnected(.timeout)))
    }

    @Test func theAddressRotates() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        for round in 1...4 {
            sleeper.sleep(.seconds(900))
            let old = sleeper.id
            await sleeper.woken {
                sleeper.rotate(reachable: false)
                sleeper.world.central.dropLink(old, .timeout)
            }
            #expect(await !sleeper.isConnected)
            // The pending connection to the old identifier never completes; only the open scan finds the new one.
            #expect(sleeper.world.central.isScanning && sleeper.world.central.pending.contains(old))
            sleeper.sleep(.seconds(600))
            await sleeper.woken { sleeper.comeBack() }
            #expect(await sleeper.isConnected, "round \(round)")
            #expect(sleeper.world.central.connected == [sleeper.id])
            await sleeper.text(Int64(round))
            await sleeper.suspend()
            #expect(!sleeper.world.central.isScanning && sleeper.world.central.pending.isEmpty, "nothing is left open while connected")
        }
    }

    @Test func outOfRangeForHoursAgainAndAgain() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        for hours in [1, 9, 30] {
            sleeper.leave()
            await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
            sleeper.sleep(.seconds(hours * 3600))
            #expect(sleeper.world.central.isScanning && !sleeper.world.central.pending.isEmpty)
            await sleeper.woken { sleeper.comeBack() }
            #expect(await sleeper.isConnected, "after \(hours) h")
            await sleeper.text(Int64(hours))
            await sleeper.suspend()
        }
    }

    /// The second loss comes while the first is being repaired.
    @Test func twoLossesInARow() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.sleep(.seconds(3600))
        sleeper.world.central.dropLink(sleeper.id, .timeout)
        await settle()
        sleeper.world.central.dropLink(sleeper.id, .timeout)
        await settle()
        sleeper.world.central.dropLink(sleeper.id, .remote)
        await sleeper.run(.seconds(10))
        #expect(await sleeper.isConnected)
        await sleeper.text(1)
        // And with time in between, each in its own callback.
        for round in 2...4 {
            sleeper.sleep(.seconds(60))
            await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
            #expect(await sleeper.isConnected)
            await sleeper.text(Int64(round))
        }
    }

    /// iOS reports a peripheral once in a scan, so every loss needs a new one.
    @Test func everyLossBeginsANewScan() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        for _ in 0..<3 {
            let scans = sleeper.world.central.log.count { $0 == "scan" }
            sleeper.world.central.forgetCallbacks()
            await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
            #expect(sleeper.world.central.asked(in: "disconnected").contains("scan"))
            #expect(sleeper.world.central.log.count { $0 == "scan" } > scans)
            #expect(await sleeper.isConnected)
        }
    }

    // MARK: Failed handshakes

    /// The phone does not answer. After the handshake time, which counts only while the app runs, the connection is given up
    /// and asked for again: first at once, later the system waits, never this process.
    @Test func aHandshakeFailsWhileSuspended() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.phone.set { $0.silent = true }
        await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
        for _ in 0..<8 {
            // Suspended in the middle; the phone closes after its own 10 s, which wakes the app.
            await sleeper.sleepAndElapse(.seconds(60))
            await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .remote) }
            #expect(sleeper.world.central.isScanning || !sleeper.world.central.connected.isEmpty)
        }
        let delays = sleeper.world.central.delays.compactMap { $0 }
        #expect(!delays.isEmpty && delays.allSatisfy { $0 > .zero && $0 <= .seconds(60) }, "\(delays)")
        #expect(sleeper.world.central.delays.count < 40, "no hot loop")
        sleeper.phone.set { $0.silent = false }
        await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .remote) }
        await sleeper.sleepAndElapse(.seconds(60))
        #expect(await sleeper.isConnected)
        await sleeper.text(1)
        // Forgiven: the next loss is followed at once.
        sleeper.world.central.state.withLock { $0.delays = [] }
        await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
        #expect(sleeper.world.central.delays.allSatisfy { $0 == nil })
        #expect(await sleeper.isConnected)
    }

    /// A stranger's phone fails every time; ours is still found.
    @Test func strangersNearby() async throws {
        let sleeper = try await Sleeper()
        let stranger = sleeper.world.central.add(FakePhone { $0.staticKey = SoftwareStaticKey() })
        try await sleeper.connect()
        sleeper.leave()
        await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
        for _ in 0..<5 { await sleeper.woken { sleeper.world.central.appear(stranger) } }
        #expect(sleeper.world.central.connects(stranger) < 30, "\(sleeper.world.central.connects(stranger))")
        sleeper.sleep(.seconds(3600))
        await sleeper.woken { sleeper.comeBack() }
        #expect(await sleeper.isConnected)
    }

    // MARK: Bluetooth, restoration

    @Test func bluetoothOffAndOn() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        await sleeper.woken { sleeper.world.central.setPower(false) }
        sleeper.sleep(.seconds(7200))
        sleeper.world.central.forgetCallbacks()
        sleeper.world.central.setPower(true)
        await eventually("in the callback") { !sleeper.world.central.asked(in: "availability").isEmpty }
        let asked = sleeper.world.central.asked(in: "availability")
        #expect(asked.contains("scan") && asked.contains("connect"), "\(asked)")
        await sleeper.run(.seconds(10))
        #expect(await sleeper.isConnected)
        await sleeper.text(1)
    }

    /// iOS ended the app and starts it for Bluetooth: a connection that was up, one that was pending, or a scan result.
    @Test(arguments: ["connected", "pending", "gone"]) func restoredAfterTermination(what: String) async throws {
        let first = try await Sleeper()
        try await first.connect()
        let storage = MemoryStorage(first.world.storage.record)
        let next = try await Sleeper(storage: storage)
        let id = try #require(storage.record?.peripheralID)
        // The same peripheral, as iOS knows it.
        next.world.central.rename(next.id, to: id)
        next.id = id
        switch what {
        case "connected": next.world.central.restoreConnected(id)
        case "pending": next.world.central.restorePending(id)
        default: next.leave()
        }
        try await next.world.client.start()
        await next.world.client.setForeground(false)
        if what == "gone" {
            await next.run(.seconds(5))
            #expect(next.world.central.isScanning && next.world.central.pending == [id])
            next.sleep(.seconds(3600))
            await next.woken { next.comeBack() }
        } else {
            await next.woken {}
            #expect(next.world.history.contains(.restored))
        }
        #expect(await next.isConnected, "\(what)")
        #expect(next.phone.links.count { $0.isOpen() } == 1)
        await next.text(1)
    }

    // MARK: Deadlines

    /// Woken long after every deadline: what arrived is handled, and nothing is closed before or after.
    @Test func longAfterTheOldIdleLimit() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        let asked = Task { [client = sleeper.world.client] in try await client.request(Fixture.sms("mute"), timeout: .seconds(60)) }
        sleeper.phone.set { $0.muteAfterHandshake = true }
        await settle()
        for hours in [1, 20] {
            sleeper.sleep(.seconds(hours * 3600))
            sleeper.phone.send(Fixture.received(Int64(hours), "x", requestID: UInt64(hours)))
            await eventually("delivered") { sleeper.world.envelopes.contains { $0.smsReceived.message.id == Int64(hours) } }
            #expect(await sleeper.isConnected)
            #expect(sleeper.phone.handshakes == 1 && sleeper.phone.links.last?.isOpen() == true)
        }
        // A request's time counts only while the app runs, too.
        asked.cancel()
        _ = await asked.result
    }

    @Test func suspendedTimeIsNoTime() async throws {
        let raw = ManualClock()
        let clock = AwakeClock(raw)
        let start = clock.now
        for _ in 0..<20 {
            raw.advance(.milliseconds(500))
            await settle()
            _ = clock.now
        }
        #expect(clock.now - start == .seconds(10))
        let fired = OSAllocatedUnfairLock(initialState: false)
        let sleeper = Task {
            try await clock.sleep(until: start + .seconds(20))
            fired.withLock { $0 = true }
        }
        await settle()
        raw.jump(.seconds(8 * 3600))
        // Awake: the raw timer is due at once, and nothing is.
        raw.advance(.milliseconds(1))
        await settle()
        #expect(!fired.withLock { $0 })
        #expect(clock.now - start < .seconds(12) && clock.now - start >= .seconds(10))
        for _ in 0..<22 {
            raw.advance(.milliseconds(500))
            await settle()
            _ = clock.now
        }
        await eventually { fired.withLock { $0 } }
        try await sleeper.value
        var wakes = clock.wakes.makeAsyncIterator()
        let slept = try #require(await wakes.next())
        #expect(slept > .seconds(8 * 3600 - 3) && slept <= .seconds(8 * 3600 + 1))
        // Cancelled sleeps end.
        let cancelled = Task { try await clock.sleep(until: clock.now + .seconds(100)) }
        cancelled.cancel()
        await #expect(throws: CancellationError.self) { try await cancelled.value }
    }

    // MARK: A dead session on a living connection (the field bug of 2026-11-23)

    /// The phone says so: replaced inside the wake, cancelled in the callback itself.
    @Test func aReset() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.sleep(.seconds(89 * 60))
        let link = try #require(sleeper.phone.links.last)
        sleeper.phone.endSessionsQuietly()
        link.sendRaw(Data([0]))
        await eventually("in the callbacks") {
            sleeper.world.central.asked(in: "notification").contains("cancel") && sleeper.world.central.asked(in: "disconnected").contains("connect")
        }
        await sleeper.run(.seconds(10))
        #expect(await sleeper.isConnected)
        #expect(sleeper.phone.handshakes == 2 && sleeper.world.history.contains(.sessionClosed(.ble, .reset)), "\(sleeper.phone.handshakes) \(sleeper.world.history)")
        await sleeper.text(1)
    }

    /// A phone that cannot say so: the first write that fails.
    @Test func aWriteError() async throws {
        let sleeper = try await Sleeper { $0.refusesDead = true }
        try await sleeper.connect()
        sleeper.sleep(.seconds(89 * 60))
        sleeper.phone.endSessionsQuietly()
        await #expect(throws: LinkError.connectionLost) { try await sleeper.world.client.request(Fixture.sms("x"), timeout: .seconds(60)) }
        await sleeper.run(.seconds(10))
        #expect(await sleeper.isConnected)
        await sleeper.text(1)
    }

    /// Nothing says so: any run of the app asks, and replaces the session after 5 s without an answer.
    @Test(arguments: ["foreground", "verify", "refresh", "wake"]) func silentlyDead(how: String) async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.phone.endSessionsQuietly()
        sleeper.sleep(.seconds(89 * 60))
        var refreshed: Task<Bool, Never>?
        switch how {
        case "foreground": await sleeper.world.client.setForeground(true)
        case "verify": Task { [client = sleeper.world.client] in await client.verify() }
        case "refresh": refreshed = Task { [client = sleeper.world.client] in await client.refreshConnection(within: .seconds(20)) }
        default: break
        }
        await settle()
        // "wake": the clock alone notices that the app had been suspended.
        await sleeper.run(.seconds(4))
        #expect(sleeper.phone.handshakes == 1)
        await sleeper.run(.seconds(6))
        #expect(await sleeper.isConnected)
        #expect(sleeper.phone.handshakes == 2 && sleeper.world.history.contains(.sessionClosed(.ble, .unresponsive)))
        #expect(sleeper.world.history.contains(.checked(.ble, answered: false)))
        if let refreshed {
            await sleeper.run(.seconds(1))
            #expect(await refreshed.value)
        }
        await sleeper.text(1)
    }

    /// A living session is asked and kept.
    @Test func aLivingSessionIsKept() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        for _ in 0..<3 {
            sleeper.sleep(.seconds(3600))
            await sleeper.run(.seconds(8))
            await sleeper.world.client.verify()
        }
        #expect(sleeper.phone.handshakes == 1 && sleeper.world.history.contains(.checked(.ble, answered: true)))
        #expect(sleeper.world.history.contains { if case .woken(let after) = $0 { after > .seconds(3000) } else { false } })
    }

    /// Nobody is left without a chance when the app runs and finds nothing.
    @Test func refreshGivesUp() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        sleeper.leave()
        await sleeper.woken { sleeper.world.central.dropLink(sleeper.id, .timeout) }
        let refreshed = Task { [client = sleeper.world.client] in await client.refreshConnection(within: .seconds(20)) }
        await sleeper.run(.seconds(22))
        #expect(await refreshed.value == false)
        #expect(sleeper.world.central.isScanning)
    }

    /// A loss right after the handshake, before anything else has reached the connector, is no failed handshake: nothing waits
    /// for a timer (the clock stands still here).
    @Test func aLossRightAfterTheHandshakeIsNoFailure() async throws {
        let central = FakeCentral(), clock = ManualClock()
        let connector = BLEConnector(central: central, clock: clock)
        let id = central.add(FakePhone { $0.silent = true })
        await connector.start()
        for _ in 1...3 {
            let transport = try await connector.connect()
            transport.authenticated()
            central.dropLink(id)
        }
        _ = try await connector.connect()
    }

    /// The other order: the loss is known before the handshake's success, which then ends the waiting.
    @Test func aLateSuccessEndsTheWaiting() async throws {
        let central = FakeCentral(), clock = ManualClock()
        let connector = BLEConnector(central: central, clock: clock)
        let id = central.add(FakePhone { $0.silent = true })
        await connector.start()
        let transport = try await connector.connect()
        central.dropLink(id)
        await settle()
        #expect(central.connected.isEmpty, "a failed handshake waits")
        await connector.forgive(transport.candidate)
        _ = try await connector.connect()
        // And it says nothing about the connection that came after: should that one fail, it counts.
        central.dropLink(id)
        await settle()
        #expect(central.connected.isEmpty)
    }

    /// The next connection to the same peripheral is up before the old session has sent its last: that must not end up in it.
    @Test func anOldSessionNeverWritesIntoTheNextConnection() async throws {
        let central = FakeCentral(), clock = ManualClock()
        let connector = BLEConnector(central: central, clock: clock)
        // It does not mind what it gets.
        let id = central.add(FakePhone { $0.silent = true })
        await connector.start()
        let old = try await connector.connect()
        old.authenticated()
        await connector.forgive(old.candidate)
        try await old.write(Data([0x80]))
        central.dropLink(id)
        let new = try await connector.connect()
        await #expect(throws: LinkError.transport) { try await old.write(Data([0x81])) }
        try await new.write(Data([0x82]))
        #expect(central.state.withLock { $0.writes } == [Data([0x80]), Data([0x82])])
        // Nor does its end end the new one.
        old.close()
        await settle()
        try await new.write(Data([0x83]))
    }

    @Test func historyHasNothingPrivate() async throws {
        let sleeper = try await Sleeper()
        try await sleeper.connect()
        await sleeper.text(1)
        #expect(sleeper.world.history.contains(.connected) && sleeper.world.history.contains(.sessionOpened(.ble)) && sleeper.world.history.contains(.bluetoothOn))
        #expect(!"\(sleeper.world.history)".contains("text") && !"\(sleeper.world.history)".contains(sleeper.id.uuidString))
    }
}
