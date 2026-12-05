import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

@Suite("BLE link", .timeLimit(.minutes(2)))
struct BLELinkTests {
    @Test(arguments: [20, 23, 182, 512, 1000]) func endToEnd(limit: Int) async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone) { $0.limit = limit }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))

        // transport.md order, nothing written before notifications are on.
        let log = world.central.log.filter { !["scan", "start"].contains($0) }
        #expect(Array(log.prefix(5)) == ["connect", "discover", "readInfo", "notify", "write"])
        #expect(phone.modes == [2])
        #expect(world.central.state.withLock { $0.writes.allSatisfy { $0.count <= min(limit, 512) } })
        #expect(!world.central.isScanning)

        _ = try await world.client.send(Fixture.sms("سلام دنیا"))
        await eventually { phone.texts == ["سلام دنیا"] }
        // Full fragments, never above the limit.
        let reply = try await world.client.request(Fixture.sms(String(repeating: "x", count: 5000)))
        let sizes = world.central.state.withLock { $0.writes.map(\.count) }
        #expect(sizes.max() == min(limit, 512))
        #expect(reply.payload == .ack(SBAck()))
        var call = SBEnvelope()
        call.placeCall.address = "x"
        await #expect(throws: LinkError.remote(.permissionDenied)) { try await world.client.request(call) }

        phone.send(Fixture.battery(81))
        await eventually { world.batteries == [81] }
        // The Ack of the message sent without waiting.
        #expect(world.envelopes.contains { $0.payload == .ack(SBAck()) })
        // Remembered for the next direct reconnect.
        await eventually { world.storage.record?.peripheralID == id }
        await world.client.stop()
        #expect(await world.phase == .stopped)
        await eventually { world.central.connected.isEmpty }
    }

    @Test func largeMessagesBothWays() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone) { $0.limit = 512 }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        let body = String(repeating: "x", count: 65_000)
        _ = try await world.client.send(Fixture.sms(body))
        await eventually { phone.texts.first?.count == 65_000 }
        phone.send(Fixture.received(1, body))
        await eventually { world.envelopes.contains { $0.smsReceived.message.body.count == 65_000 } }
        await #expect(throws: LinkError.messageTooLarge) {
            try await world.client.send(Fixture.sms(String(repeating: "x", count: 1 << 16)))
        }
        // The refused message broke nothing.
        _ = try await world.client.request(Fixture.sms("x"))
    }

    @Test func manyMessagesStayInOrder() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone) { $0.limit = 23 }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        for i in 0..<200 { _ = try await world.client.send(Fixture.sms("\(i)")) }
        await eventually { phone.texts.count == 200 }
        #expect(phone.texts == (0..<200).map(String.init))
        for i in 0..<200 { phone.send(Fixture.battery(UInt32(i))) }
        await eventually { world.batteries.count >= 200 }
        #expect(world.batteries == (0..<200).map(UInt32.init))
    }

    @Test func wrongResponderKeyNeverConnects() async throws {
        let world = World()
        let stranger = FakePhone { $0.staticKey = SoftwareStaticKey() }
        let id = world.central.add(stranger)
        try await world.startBLEOnly()
        await world.advance(upTo: .seconds(30)) { world.central.connects(id) >= 3 }
        #expect(await world.phase != .connected(.ble))
        #expect(stranger.handshakes == 0)
        await #expect(throws: LinkError.notConnected) { try await world.client.send(Fixture.sms("x")) }
    }

    @Test func unknownInitiatorIsClosedWithoutReply() async throws {
        let world = World()
        let phone = FakePhone { $0.paired = [] }
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.advance(upTo: .seconds(30)) { world.central.connects(id) >= 2 }
        #expect(phone.handshakes == 0)
    }

    @Test func findsItsPhoneAmongStrangers() async throws {
        let world = World()
        for _ in 0..<6 { _ = world.central.add(FakePhone { $0.staticKey = SoftwareStaticKey() }) }
        _ = world.central.add(FakePhone { $0.paired = [] })
        _ = world.central.add(FakePhone { $0.silent = true })
        let ours = FakePhone()
        _ = world.central.add(ours)
        try await world.startBLEOnly()
        await world.advance(upTo: .seconds(120)) { await world.phase == .connected(.ble) }
        #expect(ours.handshakes == 1)
        #expect(world.central.state.withLock { $0.maxPending } <= 4)
    }

    @Test func strangersOutOfRangeDoNotBlockTheSlots() async throws {
        let world = World()
        for _ in 0..<8 { _ = world.central.add(FakePhone()) { $0.reachable = false } }
        try await world.startBLEOnly()
        await eventually { world.central.pending.count == 4 }
        let ours = FakePhone()
        _ = world.central.add(ours)
        await world.advance(upTo: .seconds(120)) { await world.phase == .connected(.ble) }
        #expect(world.central.pending.isEmpty)
    }

    enum Defect: CaseIterable { case service, info, infoVersion, notify, connect, smallLimit, write }

    @Test(arguments: Defect.allCases) func brokenPeripheralIsRetriedLater(defect: Defect) async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone) {
            switch defect {
            case .service: $0.completeService = false
            case .info: $0.info = Data([1, 0])
            case .infoVersion: $0.info = Data([2, 0, 0])
            case .notify: $0.notifyFails = true
            case .connect: $0.connectFails = true
            case .smallLimit: $0.limit = 19
            case .write: $0.writeFails = true
            }
        }
        try await world.startBLEOnly()
        await world.advance(upTo: .seconds(30)) { world.central.connects(id) >= 2 }
        #expect(phone.handshakes == 0)
        if defect != .write { #expect(!world.central.log.contains("write")) }
        world.central.change(id) {
            $0 = FakeCentral.Peripheral(phone: $0.phone)
        }
        await world.advance(upTo: .seconds(120)) { await world.phase == .connected(.ble) }
    }

    @Test func handshakeTimeout() async throws {
        let world = World()
        let phone = FakePhone { $0.silent = true }
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connecting(.ble))
        await eventually { world.central.log.contains("write") }
        world.clock.advance(.milliseconds(9999))
        await settle()
        #expect(await world.phase == .connecting(.ble))
        #expect(world.central.connected == [id])
        world.clock.advance(.milliseconds(1))
        await eventually { world.central.connected.isEmpty }
        await world.reaches(.searching)
    }

    @Test func discoveryCountsTowardsTheHandshakeTimeout() async throws {
        let world = World()
        let id = world.central.add(FakePhone()) { $0.discoverHangs = true }
        try await world.startBLEOnly()
        await eventually { world.central.log.contains("discover") }
        await eventually { world.central.state.withLock { $0.hanging[id] != nil } }
        world.clock.advance(.milliseconds(9990))
        await settle()
        #expect(world.central.connected == [id])
        world.clock.advance(.milliseconds(10))
        await eventually { world.central.connected.isEmpty }
        await world.advance(upTo: .seconds(10)) { world.central.connects(id) == 2 }
    }

    /// Bluetooth is never given up for silence, and nothing is sent into it.
    @Test func silenceIsNoLoss() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.set { $0.muteAfterHandshake = true }
        for _ in 0..<60 {
            world.clock.advance(.seconds(30))
            await settle()
        }
        #expect(await world.phase == .connected(.ble))
        #expect(phone.received.count == 1 && phone.links.count == 1)
    }

    @Test func tamperedRecordClosesAndReconnects() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.set { $0.tampersRecords = true }
        await #expect(throws: LinkError.connectionLost) { try await world.client.request(Fixture.sms("x")) }
        phone.set { $0.tampersRecords = false }
        await world.advance(upTo: .seconds(10)) { phone.handshakes == 2 }
        await world.reaches(.connected(.ble))
        _ = try await world.client.request(Fixture.sms("x"))
        #expect(world.envelopes.isEmpty)
    }

    @Test(arguments: [Data(), Data([0x00]), Data([0xff, 0xff, 0xff, 0xff, 0xff, 0xff]), Data(count: 600)])
    func garbageNotificationCloses(chunk: Data) async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.links.last?.sendRaw(chunk)
        await eventually { phone.links.first?.isOpen() == false }
        await eventually("replaced") { phone.handshakes == 2 }
        await world.reaches(.connected(.ble))
    }

    @Test func reconnectsWithinTheGoalAndRequestsFail() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.set { $0.muteAfterHandshake = true }
        let pending = Task { try await world.client.request(Fixture.sms("x"), timeout: .seconds(30)) }
        await settle()
        phone.set { $0.muteAfterHandshake = false }
        world.central.dropLink(id)
        await #expect(throws: LinkError.connectionLost) { try await pending.value }
        let lost = world.clock.now
        await world.opened(.ble, 2)
        #expect(world.clock.now - lost < .seconds(5))
    }

    @Test func notConnectedBeforeThePhoneAnswers() async throws {
        // The phone verified nothing yet, as far as this side can know.
        let world = World()
        let phone = FakePhone { $0.muteAfterHandshake = true }
        _ = world.central.add(phone) {
            $0.info = Data([1, 0, 0x80])
            $0.l2cap = true
        }
        try await world.startBLEOnly()
        await eventually { phone.handshakes == 1 }
        await settle()
        #expect(await world.phase == .connecting(.ble))
        await #expect(throws: LinkError.notConnected) { try await world.client.send(Fixture.sms("x")) }
        await #expect(throws: LinkError.notConnected) { try await world.client.request(Fixture.sms("x")) }
        await #expect(throws: LinkError.notConnected) { try await world.client.openAudio() }
        phone.set { $0.muteAfterHandshake = false }
        // Given up, and made again.
        await world.advance(upTo: .seconds(20)) { await world.phase == .connected(.ble) }
        _ = try await world.client.openAudio()
    }

    @Test func requestTimesOutAndIsCancellable() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.set { $0.muteAfterHandshake = true }
        let pending = Task { try await world.client.request(Fixture.sms("x"), timeout: .seconds(3)) }
        await settle()
        world.clock.advance(.seconds(3))
        await #expect(throws: LinkError.timedOut) { try await pending.value }
        let task = Task { try await world.client.request(Fixture.sms("x")) }
        await settle()
        task.cancel()
        await #expect(throws: CancellationError.self) { try await task.value }
        #expect(await world.phase == .connected(.ble))
    }

    @Test func outOfRangeAndBack() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        world.central.state.withLock { $0.hintsKnown = [id] }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        await eventually { world.storage.record?.peripheralID == id }
        await settle()
        world.central.change(id) { $0.reachable = false; $0.advertises = false }
        world.central.dropLink(id)
        // Pending connect on the remembered peripheral, for as long as it takes.
        await world.advance(upTo: .seconds(10)) { world.central.pending == [id] }
        world.clock.advance(.seconds(3600))
        await settle()
        #expect(world.central.pending == [id])
        world.central.change(id) { $0.reachable = true }
        await world.reaches(.connected(.ble))
    }

    @Test func newAddressIsFoundByScanning() async throws {
        // Android rotates its address without bonding, so the remembered peripheral never comes back.
        let world = World()
        let phone = FakePhone()
        let old = world.central.add(phone)
        world.central.state.withLock { $0.hintsKnown = [old] }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        world.central.change(old) { $0.reachable = false; $0.advertises = false }
        let new = world.central.add(phone)
        world.central.dropLink(old)
        await world.opened(.ble, 2)
        #expect(world.central.connected == [new])
        await eventually { world.storage.record?.peripheralID == new }
    }

    @Test func bluetoothOffAndOn() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        world.central.setPower(false)
        await world.reaches(.searching)
        await eventually { await world.client.state.bluetooth == .poweredOff }
        world.clock.advance(.seconds(60))
        await settle()
        #expect(phone.handshakes == 1)
        world.central.setPower(true)
        await world.advance(upTo: .seconds(5)) { await world.phase == .connected(.ble) }
        #expect(await world.client.state.bluetooth == .ready)
    }

    @Test func unauthorizedBluetoothIsReported() async throws {
        let world = World()
        try await world.startBLEOnly()
        await eventually { await world.client.state.bluetooth == .ready }
        world.central.emit(.availability(.unauthorized))
        await eventually { await world.client.state.bluetooth == .unauthorized }
    }

    @Test func restoredConnectionIsNotReused() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        world.central.restoreConnected(id)
        try await world.startBLEOnly()
        await world.advance(upTo: .seconds(10)) { await world.phase == .connected(.ble) }
        let log = world.central.log
        #expect(try #require(log.firstIndex(of: "cancel")) < #require(log.firstIndex(of: "write")))
        #expect(phone.connections == 2 && phone.handshakes == 1)
    }

    @Test func unexpectedEventsAreHarmless() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        for id in [UUID(), UUID()] {
            world.central.emit(.connected(id))
            world.central.emit(.notification(id, Data([1])))
            world.central.emit(.connectFailed(id))
            world.central.emit(.disconnected(id))
            world.central.emit(.discovered(id))
        }
        _ = try await world.client.request(Fixture.sms("x"))
    }

    @Test func repeatsAreDroppedAndAcknowledged() async throws {
        let world = World()
        let phone = FakePhone { $0.ignoresAcks = true }
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        phone.send(Fixture.received(7, "first", requestID: 11))
        phone.send(Fixture.status("a", .sent, requestID: 12))
        phone.send(Fixture.received(8, "stored late", requestID: 13))
        phone.send(Fixture.battery(1))
        await eventually { world.incoming.count == 4 }
        #expect(world.incoming.map(\.needsAcknowledgement) == [true, true, true, false])
        // Nothing is acknowledged before the app stored it.
        await settle()
        #expect(phone.acks().isEmpty)
        // These two Acks are lost.
        await world.incoming[0].acknowledge()
        await world.incoming[1].acknowledge()
        await world.incoming[3].acknowledge()
        await settle()

        // The session closes and the phone sends again what it thinks is not acknowledged.
        phone.set { $0.ignoresAcks = false }
        world.central.dropLink(id)
        await world.opened(.ble, 2)
        phone.send(Fixture.received(7, "first", requestID: 21))
        phone.send(Fixture.status("a", .sent, requestID: 22))
        phone.send(Fixture.received(8, "stored late", requestID: 23))
        phone.send(Fixture.status("a", .delivered, requestID: 24))
        await eventually { world.incoming.count == 5 }
        #expect(world.envelopes.last?.smsStatus.state == .delivered)
        // Repeats of what is stored are acknowledged at once, the other one when it is stored.
        await eventually { phone.acks().map(\.inReplyTo).sorted() == [21, 22] }
        await world.incoming[2].acknowledge()
        await eventually { phone.acks().map(\.inReplyTo).sorted() == [21, 22, 23] }
        await world.incoming[4].acknowledge()
        await world.incoming[4].acknowledge()
        await eventually { phone.acks().count == 4 }
        await settle()
        #expect(phone.acks().map(\.inReplyTo).sorted() == [21, 22, 23, 24])
        #expect(world.incoming.count == 5)
    }

    @Test func audioOverL2CAP() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone) {
            $0.info = Data([1, 0x01, 0x80])
            $0.l2cap = true
        }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        let audio = try await world.client.openAudio()
        #expect(world.central.log.contains("l2cap 384"))
        try await audio.send(Data([1, 2, 3]))
        var frames = audio.frames.makeAsyncIterator()
        #expect(await frames.next() == Data([1, 2, 3]))
        // Only an answer proves that the phone got ClientFinished.
        #expect(phone.prefaces == [.audio] && phone.modes == [2, 2])
        // Ends with the control session.
        world.central.dropLink(id)
        #expect(await frames.next() == nil)
        await eventually { (try? await audio.send(Data([1]))) == nil }
    }

    @Test func audioUnavailable() async throws {
        let world = World()
        await #expect(throws: LinkError.notConnected) { try await world.client.openAudio() }
        let id = world.central.add(FakePhone())
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio() }
        // A PSM that does not open.
        world.central.change(id) { $0.info = Data([1, 0, 0x80]) }
        world.central.dropLink(id)
        await world.opened(.ble, 2)
        await #expect(throws: LinkError.transport) { try await world.client.openAudio() }
        #expect(await world.phase == .connected(.ble))
    }
}
