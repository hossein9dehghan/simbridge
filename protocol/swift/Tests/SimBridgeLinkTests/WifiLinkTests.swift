import Foundation
import Network
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// Real TCP on the loopback interface; only discovery and time are faked.
@Suite("Wi-Fi link", .timeLimit(.minutes(2)))
struct WifiLinkTests {
    @Test func endToEnd() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        #expect(server.phone.prefaces == [.control] && server.phone.modes == [2])
        #expect(await world.client.state.wifi == .ready)

        _ = try await world.client.request(Fixture.sms("سلام"))
        #expect(server.phone.texts == ["سلام"])
        server.phone.send(Fixture.battery(7))
        await eventually { world.batteries == [7] }

        let body = String(repeating: "x", count: 1_000_000)
        _ = try await world.client.request(Fixture.sms(body))
        server.phone.send(Fixture.received(1, body))
        await eventually { world.envelopes.last?.smsReceived.message.body.count == 1_000_000 }
    }

    @Test func foreignAdvertisementsAreIgnored() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([
            server.service("other", deviceID: Data(count: 16)),
            WifiService(id: "bad", endpoint: server.service().endpoint, txt: ["v": "1"]),
        ])
        try await world.client.start()
        await eventually { world.browser.isRunning }
        await settle()
        world.clock.advance(.seconds(30))
        await settle()
        #expect(server.phone.connections == 0)
        world.browser.show([server.service()])
        await world.reaches(.connected(.tcp))
    }

    @Test func onlyMatchingServicesAreCandidates() async throws {
        let browser = FakeBrowser()
        let connector = WifiConnector(browser: browser, clock: ManualClock())
        let server = try await TCPPhone(FakePhone())
        var updates = connector.updates.makeAsyncIterator()
        await connector.start(deviceID: Fixture.deviceID)
        #expect(await updates.next() == .availability(.ready))
        browser.show([server.service("other", deviceID: Data(count: 16))])
        browser.show([server.service("other", deviceID: Data(count: 16)), server.service("ours")])
        // The foreign one alone is no update.
        #expect(await updates.next() == .matches(available: true, isNew: true))
        let transport = try await connector.connect()
        #expect(transport.candidate == .service("ours"))
        #expect(await updates.next() == .connect(nil))
        transport.close()
        browser.show([server.service("other", deviceID: Data(count: 16))])
        #expect(await updates.next() == .matches(available: false, isNew: false))
        await #expect(throws: LinkError.transport) { try await connector.connect() }
    }

    @Test func copiedAdvertisementDoesNotBlockTheRealPhone() async throws {
        let world = World()
        let impostor = try await TCPPhone(FakePhone { $0.staticKey = SoftwareStaticKey() })
        let real = try await TCPPhone(FakePhone())
        // Same valid TXT record, and it sorts first.
        world.browser.show([impostor.service("0000000000000000"), real.service("ffffffffffffffff")])
        try await world.client.start()
        await world.advance(upTo: .seconds(10)) { await world.phase == .connected(.tcp) }
        #expect(impostor.phone.connections >= 1 && impostor.phone.handshakes == 0)
        #expect(real.phone.handshakes == 1)
    }

    @Test(arguments: [
        Data([0, 0, 4, 1]), Data([0xff, 0xff, 0xff, 0xff]), Data([0, 0, 0, 0]), Data([0, 0, 0, 1, 2]),
    ]) func garbageFromTheServer(greeting: Data) async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone { $0.silent = true }, greeting: greeting)
        world.browser.show([server.service()])
        try await world.client.start()
        // Real sockets: the test's time must not be over before the first one is open.
        await eventually { server.phone.connections >= 1 }
        await world.advance(upTo: .seconds(5)) { server.phone.connections >= 2 }
        #expect(server.phone.handshakes == 0)
    }

    @Test func silentServerTimesOut() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone { $0.silent = true })
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connecting(.tcp))
        world.clock.advance(.milliseconds(9999))
        await settle()
        #expect(await world.phase == .connecting(.tcp))
        world.clock.advance(.milliseconds(1))
        await world.reaches(.searching)
    }

    @Test func refusedConnection() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        let service = server.service()
        server.stop()
        await settle()
        world.browser.show([service])
        _ = world.central.add(FakePhone())
        try await world.client.start()
        // Wi-Fi does not work, so Bluetooth takes over.
        await world.advance(upTo: .seconds(5)) { await world.phase == .connected(.ble) }
    }

    @Test func reconnectsWhenThePhoneCloses() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        server.phone.links.last?.close()
        await world.advance(upTo: .seconds(5), step: .milliseconds(100)) { server.phone.handshakes == 2 }
        await world.reaches(.connected(.tcp))
    }

    @Test func wifiIsActiveAndBluetoothStaysOpen() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        let server = try await TCPPhone(phone)
        try await world.client.start()
        await world.reaches(.connected(.ble))
        _ = try await world.client.request(Fixture.sms("first"))

        world.browser.show([server.service()])
        await world.reaches(.connected(.tcp))
        #expect(await world.client.state.open == [.tcp, .ble])
        #expect(phone.openKinds == [.tcp, .ble] && world.central.connected == [id])
        _ = try await world.client.request(Fixture.sms("second"))
        #expect(phone.kinds(of: "first") == [.ble] && phone.kinds(of: "second") == [.tcp])

        // Only TCP is pinged; the standby needs nothing.
        let before = phone.state.withLock { $0.receivedOn }
        world.clock.advance(.seconds(15))
        await eventually { phone.state.withLock { $0.receivedOn.dropFirst(before.count).contains(.tcp) } }
        await settle()
        #expect(phone.state.withLock { !$0.receivedOn.dropFirst(before.count).contains(.ble) })

        // Wi-Fi goes away: no gap, no new handshake.
        let handshakes = phone.handshakes
        world.browser.show([])
        server.stop()
        await world.reaches(.connected(.ble))
        _ = try await world.client.request(Fixture.sms("third"))
        #expect(phone.kinds(of: "third") == [.ble] && phone.handshakes == handshakes)

        // And back.
        let again = try await TCPPhone(phone)
        world.browser.show([again.service("ffff", nonce: 9)])
        await world.reaches(.connected(.tcp))
        #expect(phone.links.map(\.kind) == [.ble, .tcp, .tcp])
    }

    @Test func losingTheStandbyDoesNotTouchWifi() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        await eventually { await world.client.state.open == [.tcp, .ble] }
        world.central.dropLink(id)
        _ = try await world.client.request(Fixture.sms("x"))
        await world.opened(.ble, 2)
        #expect(await world.client.state.open == [.tcp, .ble])
        #expect(phone.links.map(\.kind).filter { $0 == .tcp }.count == 1)
    }

    @Test func messagesOnTheStandbyAreDeliveredAndAnsweredThere() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        var ping = SBEnvelope()
        ping.requestID = 50
        ping.ping.sentAtMs = 1
        phone.open(.ble)?.send(ping)
        await eventually {
            phone.state.withLock { state in
                zip(state.received, state.receivedOn).contains { $0.inReplyTo == 50 && $1 == .ble }
            }
        }
        // The Ack goes where the message came from, not to the active session.
        phone.open(.ble)?.send(Fixture.received(1, requestID: 51))
        await eventually { world.incoming.count == 1 }
        await world.incoming[0].acknowledge()
        await eventually { phone.acks().count == 1 }
        #expect(phone.acks()[0].kind == .ble && phone.acks()[0].inReplyTo == 51)
        phone.open(.tcp)?.send(Fixture.received(2, requestID: 52))
        await eventually { world.incoming.count == 2 }
        await world.incoming[1].acknowledge()
        await eventually { phone.acks().count == 2 }
        #expect(phone.acks()[1].kind == .tcp && phone.acks()[1].inReplyTo == 52)
        #expect(phone.acks().allSatisfy { $0.requestID != 0 && $0.requestID != $0.inReplyTo })
    }

    @Test func pendingRequestsOfTheLostSessionFail() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        phone.set { $0.muteAfterHandshake = true }
        let pending = Task { try await world.client.request(Fixture.sms("x"), timeout: .seconds(30)) }
        await settle()
        phone.open(.tcp)?.close()
        await #expect(throws: LinkError.connectionLost) { try await pending.value }
        await world.reaches(.connected(.ble))
    }

    @Test func backgroundMovesToBluetoothAndBack() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        await world.client.setForeground(false)
        // Closed on purpose: the phone must not keep sending to a suspended socket.
        await world.reaches(.connected(.ble))
        await eventually { phone.openKinds == [.ble] }
        await eventually { !world.browser.isRunning }
        await world.client.setForeground(true)
        await world.reaches(.connected(.tcp))
        #expect(phone.openKinds == [.tcp, .ble])
    }

    @Test func backgroundWithoutBluetoothKeepsWifiWhileItLasts() async throws {
        let world = World()
        let phone = FakePhone()
        world.central.setPower(false)
        let id = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        await world.client.setForeground(false)
        await settle()
        #expect(await world.phase == .connected(.tcp))
        world.central.setPower(true)
        await world.reaches(.connected(.ble))
        await eventually { phone.openKinds == [.ble] }
        #expect(world.central.connected == [id])
    }

    @Test func aCallKeepsItsTransport() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        // An open audio connection is a call, also without setCallActive.
        let audio = try await world.client.openAudio()
        await world.client.setForeground(false)
        await settle()
        #expect(await world.phase == .connected(.tcp))
        var frames = audio.frames.makeAsyncIterator()
        try await audio.send(Data([1]))
        #expect(await frames.next() == Data([1]))
        await audio.close()
        await world.reaches(.connected(.ble))
        // The same with the explicit call.
        await world.client.setForeground(true)
        await world.reaches(.connected(.tcp))
        await world.client.setCallActive(true)
        await world.client.setForeground(false)
        await settle()
        #expect(await world.phase == .connected(.tcp))
        await world.client.setCallActive(false)
        await world.reaches(.connected(.ble))
    }

    @Test func audioSurvivesUntilTheLastControlSessionCloses() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        let audio = try await world.client.openAudio()
        var frames = audio.frames.makeAsyncIterator()
        func works() async throws {
            try await audio.send(Data([7]))
            #expect(await frames.next() == Data([7]))
        }
        try await works()
        // Control over TCP is replaced: the audio connection stays.
        phone.open(.tcp)?.close()
        await world.reaches(.connected(.ble))
        try await works()
        await world.advance(upTo: .seconds(5)) { await world.phase == .connected(.tcp) }
        try await works()
        // BLE goes, TCP control remains.
        world.central.change(id) { $0.reachable = false }
        world.central.dropLink(id)
        await eventually { await world.client.state.open == [.tcp] }
        try await works()
        // The last one goes.
        world.browser.show([])
        phone.open(.tcp)?.close()
        #expect(await frames.next() == nil)
    }

    /// Nothing that waits for an answer is left without one: pages of the call log and contacts when they are stored or refused, and
    /// everything that nobody handles at once.
    @Test func everyPushIsAnswered() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        var page = SBEnvelope()
        page.callLogPage.entries = [SBCallLogEntry()]
        page.requestID = 31
        phone.send(page)
        var contacts = SBEnvelope()
        contacts.contactsPage.nextToken = "t"
        contacts.requestID = 32
        phone.send(contacts)
        await eventually("delivered") { world.incoming.count == 2 }
        await settle()
        #expect(phone.acks().isEmpty && world.incoming.allSatisfy(\.needsAcknowledgement))
        await world.incoming[0].acknowledge()
        await world.incoming[1].refuse(.unsupported)
        func answers() -> [(UInt64, SBError.Code?)] {
            phone.received.filter { $0.inReplyTo != 0 }.compactMap { envelope in
                switch envelope.payload {
                case .ack: (envelope.inReplyTo, nil)
                case .error(let error): (envelope.inReplyTo, error.code)
                default: nil
                }
            }
        }
        await eventually("answered") { answers().count == 2 }
        #expect(answers().contains { $0 == (31, nil) } && answers().contains { $0 == (32, .unsupported) })
        // A repeat is delivered again: storing it twice changes nothing.
        phone.send(page)
        await eventually("again") { world.incoming.count == 3 }
        // Messages that make no sense in this direction.
        for (n, fill) in ([{ $0.sendSms.body = "x" }, { $0.placeCall.address = "1" }, { $0.callLogSyncRequest.limit = 1 }, { $0.contactsSyncRequest = .init() }, { $0.smsHistoryRequest.limit = 1 }] as [(inout SBEnvelope) -> Void]).enumerated() {
            var envelope = SBEnvelope()
            envelope.requestID = UInt64(50 + n)
            fill(&envelope)
            phone.send(envelope)
        }
        await eventually("all") { answers().filter { $0.1 == .unsupported }.count == 6 }
        #expect(world.incoming.count == 3)
        #expect(await world.phase == .connected(.ble))
    }

    /// rows.md: what the phone says by itself is delivered and needs no answer; what only it answers is refused.
    @Test func whatIsReadAndDeletedThereNeedsNoAnswer() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        for (n, fill) in ([{ $0.phoneAccess.messages = .on }, { $0.rowsState.kind = .sms }, { $0.deleteRows.clientID = "x" }, { $0.rowsCheck.kind = .sms }, { $0.editContact.clientID = "x" }] as [(inout SBEnvelope) -> Void]).enumerated() {
            var envelope = SBEnvelope()
            envelope.requestID = UInt64(50 + n)
            fill(&envelope)
            phone.send(envelope)
        }
        await eventually("refused") { phone.received.count { if case .error(let error) = $0.payload { error.code == .unsupported } else { false } } == 3 }
        await eventually("delivered") { world.incoming.count == 2 }
        await settle()
        #expect(world.incoming.allSatisfy { !$0.needsAcknowledgement } && phone.acks().isEmpty)
        #expect(phone.received.filter { $0.inReplyTo != 0 }.map(\.inReplyTo).sorted().filter { $0 >= 50 } == [52, 53, 54])
    }

    @Test func everySessionHasItsNumber() async throws {
        let world = World()
        let phone = FakePhone()
        let id = world.central.add(phone)
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        let first = try #require(await world.client.state.activeSession)
        world.central.dropLink(id)
        await world.opened(.ble, 2)
        await eventually("another number") { (await world.client.state.activeSession ?? 0) > first }
    }

    @Test func deniedLocalNetworkIsReported() async throws {
        let world = World()
        try await world.client.start()
        await eventually { await world.client.state.wifi == .ready }
        world.browser.report(.denied)
        await eventually { await world.client.state.wifi == .denied }
        #expect(BonjourBrowser.isDenied(.dns(-65570)))
        #expect(!BonjourBrowser.isDenied(.posix(.ECONNREFUSED)))
    }

    @Test func audio() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        let audio = try await world.client.openAudio()
        var frames = audio.frames.makeAsyncIterator()
        for i in 0..<30 {
            let frame = Data(repeating: UInt8(i), count: 80)
            try await audio.send(frame)
            #expect(await frames.next() == frame)
        }
        // Only an answer proves that the phone got ClientFinished.
        #expect(server.phone.prefaces == [.control, .audio] && server.phone.modes == [2, 2])
        server.phone.links.last?.close()
        #expect(await frames.next() == nil)
    }

    @Test func onlyOneAudioConnection() async throws {
        let world = World()
        // This phone does not close the older one, so this side must.
        let server = try await TCPPhone(FakePhone { $0.keepsOldAudio = true })
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        let first = try await world.client.openAudio()
        var firstFrames = first.frames.makeAsyncIterator()
        try await first.send(Data([1]))
        #expect(await firstFrames.next() == Data([1]))
        let second = try await world.client.openAudio()
        #expect(await firstFrames.next() == nil)
        await #expect(throws: LinkError.notConnected) { try await first.send(Data([1])) }
        var frames = second.frames.makeAsyncIterator()
        try await second.send(Data([2]))
        #expect(await frames.next() == Data([2]))
        #expect(server.phone.prefaces == [.control, .audio, .audio])
    }

    @Test func eventsRepeatedOnTheOtherSession() async throws {
        // The session closes before the app stored the message; the phone sends it again on the active one.
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        phone.open(.tcp)?.send(Fixture.received(7, requestID: 31))
        phone.open(.ble)?.send(Fixture.received(7, requestID: 32))
        await eventually { world.incoming.count == 1 }
        await settle()
        await world.incoming[0].acknowledge()
        // Each copy is acknowledged on the session it came on.
        await eventually { phone.acks().count == 2 }
        #expect(Set(phone.acks().map { "\($0.kind) \($0.inReplyTo)" }) == ["tcp 31", "ble 32"])
        #expect(world.incoming.count == 1)
    }

    @Test func callStatesSayWhichSessionTheyCameOn() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await eventually { await world.client.state.open == [.tcp, .ble] }
        func send(_ sequence: UInt64, _ state: SBCallState.State, on kinds: [TransportKind]) async {
            var envelope = SBEnvelope()
            envelope.callState.callID = "c"
            envelope.callState.state = state
            envelope.callState.sequence = sequence
            for kind in kinds { phone.open(kind)?.send(envelope) }
            await settle()
        }
        await send(1, .ringing, on: [.ble, .tcp])
        await send(2, .active, on: [.ble, .tcp])
        await send(3, .holding, on: [.tcp])
        // Wi-Fi ends, Bluetooth catches up and goes on.
        phone.open(.tcp)?.close()
        await world.reaches(.connected(.ble))
        await send(3, .holding, on: [.ble])
        await send(4, .ended, on: [.ble])
        await eventually { world.envelopes.count == 7 }
        #expect(Set(world.incoming.map(\.session)).count == 2)
        #expect(Set(world.incoming.suffix(2).map(\.session)).count == 1)
        var tracker = CallTracker()
        let applied = world.incoming.filter { tracker.apply($0.envelope.callState, on: $0.session) }
        #expect(applied.map(\.envelope.callState.state) == [.ringing, .active, .holding, .ended])
    }

    @Test func aLaterSessionHasALargerNumber() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        try await world.client.start()
        var snapshot = SBEnvelope()
        snapshot.callSnapshot = SBCallSnapshot()
        await world.reaches(.connected(.ble))
        phone.open(.ble)?.send(snapshot)
        await eventually { world.incoming.count == 1 }
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        await eventually { await world.client.state.open == [.tcp, .ble] }
        phone.open(.tcp)?.send(snapshot)
        await eventually { world.incoming.count == 2 }
        #expect(world.incoming.first!.session < world.incoming.last!.session)
    }

    @Test func audioRefused() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        // R closes an audio connection of an initiator without control session.
        server.phone.set { $0.paired = [] }
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio() }
        #expect(await world.phase == .connected(.tcp))
    }

    @Test func browserResult() {
        // Only Bonjour services with a TXT record are services.
        #expect(TCPTransport.parameters.prohibitedInterfaceTypes == [.cellular])
        let service = WifiService(id: "a", endpoint: .hostPort(host: "127.0.0.1", port: 1), txt: [:])
        #expect(!WifiDiscovery.matches(txt: service.txt, deviceID: Fixture.deviceID))
        #expect(NWTXTRecord(WifiDiscovery.txtRecord(deviceID: Fixture.deviceID, nonce: Data(count: 8))).dictionary
            == WifiDiscovery.txtRecord(deviceID: Fixture.deviceID, nonce: Data(count: 8)))
    }

    @Test func stopClosesEverything() async throws {
        let world = World()
        let server = try await TCPPhone(FakePhone())
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        var states = await world.client.stateUpdates().makeAsyncIterator()
        #expect(await states.next()?.phase == .connected(.tcp))
        await world.client.stop()
        #expect(await states.next()?.phase == .stopped)
        await #expect(throws: LinkError.notConnected) { try await world.client.send(Fixture.sms("x")) }
        world.clock.advance(.seconds(60))
        await settle()
        #expect(server.phone.handshakes == 1)
        try await world.client.start()
        await world.reaches(.connected(.tcp))
    }
}
