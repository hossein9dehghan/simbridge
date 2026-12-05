import Foundation
import Security
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

@Suite("Pairing", .timeLimit(.minutes(2)))
struct PairingTests {
    private func unpaired(_ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in })
        async throws -> (World, FakePhone, UUID) {
        let world = World(nil)
        let phone = FakePhone {
            $0.paired = []
            $0.secret = Fixed.pairingSecret
            change(&$0)
        }
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.unpaired)
        return (world, phone, id)
    }

    @Test func overBLE() async throws {
        let (world, phone, id) = try await unpaired()
        // Nothing touches Bluetooth, and so no permission prompt appears, before pairing starts.
        #expect(world.central.log.isEmpty)
        try await world.client.pair(with: Fixture.offer.url)
        #expect(phone.modes == [1])
        await world.reaches(.connected(.ble))
        #expect(await world.client.isPaired)
        #expect(await world.client.state.isPairing == false)
        let record = try #require(world.storage.record)
        #expect(record.confirmed && record.peripheralID == id && record.deviceID == Fixture.deviceID)
        // The pairing secret is not stored.
        let stored = try PropertyListEncoder().encode(record)
        #expect(stored.range(of: Fixed.pairingSecret) == nil)
        // Every later connection is a resume.
        world.central.dropLink(id)
        await world.advance(upTo: .seconds(5)) { phone.modes == [1, 2] }
        await #expect(throws: LinkError.alreadyPaired) { try await world.client.pair(with: Fixture.offer.url) }
    }

    @Test func overTCP() async throws {
        let world = World(nil)
        let server = try await TCPPhone(FakePhone {
            $0.paired = []
            $0.secret = Fixed.pairingSecret
        })
        world.browser.show([server.service()])
        try await world.client.start()
        try await world.client.pair(with: Fixture.offer.url)
        #expect(server.phone.modes == [1] && server.phone.prefaces == [.control])
        await world.reaches(.connected(.tcp))
    }

    /// A second handshake with the secret would count as a failed pairing on the phone.
    @Test func onlyOneHandshakeUsesTheSecret() async throws {
        for _ in 0..<5 {
            let world = World(nil)
            let phone = FakePhone {
                $0.paired = []
                $0.secret = Fixed.pairingSecret
            }
            _ = world.central.add(phone)
            let server = try await TCPPhone(phone)
            world.browser.show([server.service()])
            try await world.client.start()
            try await world.client.pair(with: Fixture.offer.url)
            await world.advance(upTo: .seconds(5)) { await world.client.state.open == [.tcp, .ble] }
            #expect(phone.modes == [1, 2])
            // Bluetooth may have connected, but no other ClientHello was sent.
            #expect(phone.state.withLock { $0.hellos } == 2)
            await world.client.stop()
        }
    }

    @Test(arguments: [
        ("simbridge://pair?v=2&k=a", LinkError.unsupportedPairingCode), ("https://example.com", .invalidPairingCode),
        ("", .invalidPairingCode),
    ]) func badCode(url: String, error: LinkError) async throws {
        let (world, _, _) = try await unpaired()
        await #expect(throws: error) { try await world.client.pair(with: url) }
        #expect(world.storage.record == nil && world.central.log.isEmpty)
    }

    /// Only the phone decides whether a code is too old.
    @Test(arguments: [0, 1, Int64.max]) func expiryOfTheCodeIsNotChecked(expiry: Int64) async throws {
        let (world, phone, _) = try await unpaired()
        let offer = PairingOffer(
            responderStaticKey: Fixture.offer.responderStaticKey, deviceID: Fixture.deviceID,
            pairingSecret: Fixed.pairingSecret, expiry: expiry
        )
        try await world.client.pair(with: offer.url + "&future=1")
        #expect(phone.modes == [1])
    }

    @Test func codeRefusedByThePhone() async throws {
        let (world, phone, _) = try await unpaired { $0.secret = nil }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url, timeout: .seconds(20)) }
        await eventually { await world.client.state.isPairing }
        await world.advance(upTo: .seconds(21)) { await !world.client.state.isPairing }
        await #expect(throws: LinkError.pairingFailed) { try await pairing.value }
        #expect(phone.handshakes == 0 && world.storage.record == nil)
    }

    @Test func wrongSecretFailsAndForgetsEverything() async throws {
        let (world, phone, _) = try await unpaired { $0.secret = Data(count: 16) }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url, timeout: .seconds(20)) }
        await eventually { await world.client.state.isPairing }
        await world.advance(upTo: .seconds(21)) { await !world.client.state.isPairing }
        await #expect(throws: LinkError.pairingFailed) { try await pairing.value }
        #expect(phone.handshakes == 0 && phone.connections > 1)
        #expect(world.storage.record == nil)
        await world.reaches(.unpaired)
        await eventually { world.central.connected.isEmpty && !world.central.isScanning }
    }

    @Test func impostorWithoutTheStaticKey() async throws {
        let (world, phone, _) = try await unpaired { $0.staticKey = SoftwareStaticKey() }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url, timeout: .seconds(5)) }
        await world.advance(upTo: .seconds(6)) {
            let pairing = await world.client.state.isPairing
            return phone.connections > 0 && !pairing
        }
        await #expect(throws: LinkError.pairingFailed) { try await pairing.value }
        #expect(phone.handshakes == 0)
    }

    @Test func timeout() async throws {
        let (world, _, id) = try await unpaired()
        world.central.change(id) { $0.reachable = false }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url, timeout: .seconds(1000)) }
        await eventually { await world.client.state.isPairing }
        await settle()
        world.clock.advance(.seconds(999))
        await settle()
        #expect(await world.client.state.isPairing)
        world.clock.advance(.seconds(1))
        await #expect(throws: LinkError.pairingFailed) { try await pairing.value }
    }

    @Test func cancelAndRepeat() async throws {
        let (world, _, id) = try await unpaired()
        world.central.change(id) { $0.reachable = false }
        let task = Task { try await world.client.pair(with: Fixture.offer.url) }
        await eventually { await world.client.state.isPairing }
        await #expect(throws: LinkError.pairingInProgress) { try await world.client.pair(with: Fixture.offer.url) }
        task.cancel()
        await #expect(throws: LinkError.pairingFailed) { try await task.value }
        #expect(world.storage.record == nil)
        world.central.change(id) { $0.reachable = true }
        try await world.client.pair(with: Fixture.offer.url)
        await world.reaches(.connected(.ble))
    }

    @Test func lostClientFinishedIsNotAPairing() async throws {
        // The phone never stored our key: this side must not believe that it is paired.
        let (world, phone, _) = try await unpaired { $0.dropsClientFinished = true }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url, timeout: .seconds(20)) }
        await eventually { phone.connections >= 1 }
        await world.advance(upTo: .seconds(21)) { await !world.client.state.isPairing }
        await #expect(throws: LinkError.pairingFailed) { try await pairing.value }
        #expect(world.storage.record == nil && phone.modes.isEmpty)
    }

    @Test func connectionLostAfterClientFinishedIsConfirmedByResume() async throws {
        // The phone stored our key, but the link broke before we could know.
        let (world, phone, _) = try await unpaired { $0.closesAfterHandshake = true }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url) }
        await eventually { phone.handshakes == 1 }
        #expect(world.storage.record?.confirmed == false)
        phone.set { $0.closesAfterHandshake = false }
        await world.advance(upTo: .seconds(10)) { phone.modes == [1, 2] }
        await eventually { world.storage.record?.confirmed == true }
        try await pairing.value
    }

    @Test func storageFailures() async throws {
        let (world, _, _) = try await unpaired()
        world.storage.set { $0.saveError = .storage(-1) }
        await #expect(throws: LinkError.storage(-1)) { try await world.client.pair(with: Fixture.offer.url) }
        #expect(await world.client.state.isPairing == false)
        world.storage.set { $0.saveError = nil }
        try await world.client.pair(with: Fixture.offer.url)

        let noKeys = World(nil, keys: SoftwareKeys(fails: true))
        try await noKeys.client.start()
        await #expect(throws: LinkError.secureEnclave) { try await noKeys.client.pair(with: Fixture.offer.url) }
        #expect(noKeys.storage.record == nil)
    }

    @Test func notStarted() async throws {
        let world = World(nil)
        await #expect(throws: LinkError.notConnected) { try await world.client.pair(with: Fixture.offer.url) }
    }

    @Test func unpair() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        try await world.client.unpair()
        await world.reaches(.unpaired)
        #expect(world.storage.record == nil)
        // The phone is told, and closes.
        await eventually { world.central.connected.isEmpty }
        #expect(phone.received.last?.payload == .unpair(SBUnpair()))
        #expect(phone.received.last?.requestID != 0 && phone.received.last?.inReplyTo == 0)
        world.clock.advance(.seconds(60))
        await settle()
        #expect(phone.handshakes == 1)
        // And again, with a new code.
        phone.set { $0.secret = Fixed.pairingSecret }
        let pairing = Task { try await world.client.pair(with: Fixture.offer.url) }
        await world.advance(upTo: .seconds(20)) { await world.phase == .connected(.ble) }
        try await pairing.value
    }

    @Test func unpairTellsThePhoneOnTheActiveSessionOnly() async throws {
        let world = World()
        let phone = FakePhone { $0.ignoresUnpair = true }
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        let pending = Task { try await world.client.request(Fixture.battery(1)) }
        await eventually { phone.received.contains { $0.payload == Fixture.battery(1).payload } }
        try await world.client.unpair()
        await #expect(throws: LinkError.connectionLost) { try await pending.value }
        await #expect(throws: LinkError.notConnected) { try await world.client.send(Fixture.sms("x")) }
        await eventually { phone.received.contains { $0.payload == .unpair(SBUnpair()) } }
        let kinds = phone.state.withLock { state in
            zip(state.received, state.receivedOn).filter { $0.0.payload == .unpair(SBUnpair()) }.map(\.1)
        }
        #expect(kinds == [.tcp])
        await eventually { phone.openKinds == [.tcp] }
        // A phone that does not close in time is left.
        let before = world.envelopes.count
        phone.open(.tcp)?.send(Fixture.battery(99))
        world.clock.advance(.milliseconds(1999))
        await settle()
        #expect(phone.openKinds == [.tcp] && world.envelopes.count == before)
        world.clock.advance(.milliseconds(1))
        await eventually { phone.openKinds.isEmpty }
    }

    @Test func unpairWithoutAConnection() async throws {
        let world = World()
        try await world.client.start()
        try await world.client.unpair()
        #expect(world.storage.record == nil && world.storage.state.withLock { $0.deletes } == 1)
        await world.reaches(.unpaired)
    }

    @Test(arguments: [TransportKind.tcp, .ble]) func unpairedByThePhone(kind: TransportKind) async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        let audio = try await world.client.openAudio()
        var frames = audio.frames.makeAsyncIterator()
        phone.open(kind)?.send(Fixture.received(1))
        // Without a request id, and as a reply to nothing: not an Unpair.
        var unpair = SBEnvelope()
        unpair.unpair = SBUnpair()
        var reply = unpair
        reply.requestID = 5
        reply.inReplyTo = 70
        phone.open(kind)?.send(reply)
        await eventually { world.incoming.count == 1 }
        await settle()
        #expect(world.storage.record != nil)
        phone.open(kind)?.send(unpair)
        await world.reaches(.unpaired)
        #expect(world.storage.record == nil && world.storage.state.withLock { $0.deletes } == 1)
        #expect(await !world.client.isPaired)
        await eventually { phone.openKinds.isEmpty }
        #expect(await frames.next() == nil)
        // Not delivered, and not answered with Unpair.
        #expect(world.envelopes.count == 1)
        #expect(!phone.received.contains { $0.payload == .unpair(SBUnpair()) })
        world.clock.advance(.seconds(60))
        await settle()
        #expect(phone.handshakes == 3)
    }

    @Test func interruptedPairingIsForgottenAtLaunch() async throws {
        var record = Fixture.record
        record.confirmed = false
        let world = World(record)
        try await world.client.start()
        await world.reaches(.unpaired)
        #expect(world.storage.record == nil && world.central.log.isEmpty)
    }

    @Test func lockedDeviceIsNotUnpaired() async throws {
        let world = World()
        _ = world.central.add(FakePhone())
        world.storage.set { $0.loadError = .deviceLocked }
        await world.client.setForeground(false)
        try await world.client.start()
        await world.reaches(.locked)
        #expect(world.storage.record != nil && world.storage.state.withLock { $0.deletes } == 0)
        world.storage.set { $0.loadError = nil }
        await world.advance(upTo: .seconds(20)) { await world.phase == .connected(.ble) }
    }

    @Test func brokenStorageIsReported() async throws {
        let world = World()
        world.storage.set { $0.loadError = .storage(-25) }
        await #expect(throws: LinkError.storage(-25)) { try await world.client.start() }
        let broken = World(PairingRecord(
            responderStaticKey: Data(), deviceID: Data(), staticKeyHandle: Data([1]), confirmed: true
        ))
        await #expect(throws: LinkError.secureEnclave) { try await broken.client.start() }
        #expect(broken.storage.record != nil)
    }
}

@Suite("Keychain", .timeLimit(.minutes(2)))
struct KeychainTests {
    @Test func itemStaysOnThisDeviceAndOpensAfterFirstUnlock() {
        let storage = KeychainPairingStorage()
        let attributes = storage.attributes(for: Data([1]))
        #expect(attributes[kSecAttrAccessible as String] as? String
            == kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
        #expect(attributes[kSecValueData as String] as? Data == Data([1]))
        #expect(storage.identity[kSecClass as String] as? String == kSecClassGenericPassword as String)
        #expect(storage.identity[kSecAttrSynchronizable as String] as? Bool == false)
        #expect(storage.identity[kSecUseDataProtectionKeychain as String] as? Bool == true)
    }

    @Test func lockedIsDistinguished() {
        #expect(KeychainPairingStorage.error(errSecInteractionNotAllowed) == .deviceLocked)
        #expect(KeychainPairingStorage.error(errSecAuthFailed) == .storage(errSecAuthFailed))
    }

    @Test func recordRoundTripAndRedaction() throws {
        var record = Fixture.record
        record.peripheralID = UUID()
        let data = try PropertyListEncoder().encode(record)
        #expect(try PropertyListDecoder().decode(PairingRecord.self, from: data) == record)
        var dumped = ""
        dump(record, to: &dumped)
        #expect(!"\(record)\(dumped)".contains("bytes"))
        #expect("\(record)" == "PairingRecord(redacted)")
    }

    @Test(.enabled(if: SecureEnclaveStaticKey.isUsable)) func secureEnclaveKeyRestores() throws {
        let provider = SecureEnclaveKeyProvider()
        let (key, handle) = try provider.create()
        let restored = try provider.restore(handle: handle)
        #expect(restored.publicKey == key.publicKey)
        let peer = SoftwareStaticKey()
        #expect(try restored.agree(peerPublic: peer.publicKey) == peer.agree(peerPublic: key.publicKey))
    }
}

extension SecureEnclaveStaticKey {
    static var isUsable: Bool { (try? SecureEnclaveStaticKey()) != nil }
}
