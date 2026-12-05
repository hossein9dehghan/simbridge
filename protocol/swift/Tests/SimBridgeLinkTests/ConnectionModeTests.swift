import Foundation
import Network
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// C-01 to C-09 with fakes: what is connected, what is said about it, and what happens when one way dies during a call.
@Suite("Connection modes", .timeLimit(.minutes(3)))
struct ConnectionModeLinkTests {
    private struct Both {
        let world: World
        let phone: FakePhone
        let server: TCPPhone
        let peripheral: UUID
    }

    /// The same phone on Wi-Fi and Bluetooth.
    private func both(
        _ mode: ConnectionMode = .automatic, realTime: Bool = false, air: RadioPipe.Air? = nil,
        _ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in }
    ) async throws -> Both {
        let world = World(mode: mode, realTime: realTime)
        let phone = FakePhone {
            $0.audioCalls = ["call-1"]
            change(&$0)
        }
        let server = try await TCPPhone(phone)
        let id = world.central.add(phone) {
            $0.l2cap = true
            $0.info = Data([1, 0, 0x81])
            $0.radio = air
        }
        world.browser.show([server.service()])
        try await world.client.start()
        return Both(world: world, phone: phone, server: server, peripheral: id)
    }

    private func open(_ world: World, _ kinds: Set<TransportKind>, _ location: SourceLocation = #_sourceLocation) async {
        await eventually("open \(kinds)", location) { await world.client.state.open == kinds }
    }

    // MARK: C-01

    @Test func automaticUsesBoth() async throws {
        let both = try await both()
        await open(both.world, [.tcp, .ble])
        #expect(await both.world.phase == .connected(.tcp))
        #expect(await both.world.client.state.mode == .automatic)
    }

    @Test func bluetoothOnlyNeverLooksAtTheNetwork() async throws {
        let both = try await both(.bluetoothOnly)
        await both.world.reaches(.connected(.ble))
        await both.world.client.setCallActive(true)
        both.world.paths.show(NetworkPath(isOnWifi: true))
        await settle()
        #expect(!both.world.browser.isRunning && both.phone.openKinds == [.ble] && both.server.phone.prefaces.isEmpty)
        let state = await both.world.client.state
        #expect(state.open == [.ble] && state.wifiProblem == nil && state.mode == .bluetoothOnly)
        let channel = try await both.world.client.openAudio(callID: "call-1")
        #expect(channel.transport == .ble && channel.codec == .opus)
    }

    @Test func wifiOnlyNeverStartsBluetooth() async throws {
        let both = try await both(.wifiOnly)
        await both.world.reaches(.connected(.tcp))
        await settle()
        #expect(both.world.central.log.isEmpty, "not even the manager: no question to the user, no waking by iOS")
        #expect(await both.world.client.state.bluetooth == .unknown)
        let channel = try await both.world.client.openAudio(callID: "call-1")
        #expect(channel.transport == .tcp && channel.codec == .pcm)
        await channel.stop()
        // In the background nothing new is connected; coming back it is.
        await both.world.client.setForeground(false)
        await eventually("not looking") { !both.world.browser.isRunning }
        both.phone.open(.tcp)?.close()
        await both.world.reaches(.searching)
        both.world.clock.advance(.seconds(60))
        await settle()
        #expect(await both.world.client.state.open.isEmpty && both.world.central.log.isEmpty)
        await both.world.client.setForeground(true)
        await both.world.reaches(.connected(.tcp))
    }

    @Test func everyChangeWhileConnected() async throws {
        let both = try await both()
        await open(both.world, [.tcp, .ble])
        for (mode, kinds) in [
            (ConnectionMode.bluetoothOnly, Set([TransportKind.ble])), (.automatic, [.tcp, .ble]), (.wifiOnly, [.tcp]), (.bluetoothOnly, [.ble]),
            (.wifiOnly, [.tcp]), (.automatic, [.tcp, .ble]),
        ] {
            await both.world.client.setMode(mode)
            await both.world.client.setMode(mode)
            await open(both.world, kinds)
            await eventually("the phone sees \(kinds)") { both.phone.openKinds == kinds }
            #expect(await both.world.client.state.mode == mode)
            _ = try await both.world.client.request(Fixture.sms("in \(mode)"))
        }
    }

    @Test func theModeMayChangeBeforeAndWithoutAPairing() async throws {
        let world = World(nil)
        await world.client.setMode(.wifiOnly)
        try await world.client.start()
        await world.client.setMode(.automatic)
        await world.client.setMode(.wifiOnly)
        await settle()
        #expect(world.central.log.isEmpty && !world.browser.isRunning)
        #expect(await world.phase == .unpaired)
        // Pairing then keeps to it.
        let phone = FakePhone { $0.secret = Fixed.pairingSecret; $0.paired = [] }
        let server = try await TCPPhone(phone)
        _ = world.central.add(phone)
        world.browser.show([server.service()])
        try await world.client.pair(with: Fixture.offer.url)
        #expect(phone.openKinds == [.tcp] && world.central.log.isEmpty)
    }

    /// The user takes away the way the sound is on: it ends as broken and opens on the other way.
    @Test(arguments: [ConnectionMode.bluetoothOnly, .wifiOnly])
    func duringACall(mode: ConnectionMode) async throws {
        let both = try await both(mode == .wifiOnly ? .bluetoothOnly : .automatic)
        await open(both.world, mode == .wifiOnly ? [.ble] : [.tcp, .ble])
        let first = try await both.world.client.openAudio(callID: "call-1")
        #expect(first.transport == (mode == .wifiOnly ? .ble : .tcp))
        await both.world.client.setMode(mode)
        #expect(await first.ended() == false, "not a STOP of the phone")
        await open(both.world, mode == .wifiOnly ? [.tcp] : [.ble])
        let second = try await both.world.client.openAudio(callID: "call-1")
        #expect(second.transport == (mode == .wifiOnly ? .tcp : .ble) && !second.isEnded)
    }

    // MARK: C-03

    @Test func soundGoesWhereControlIs() async throws {
        let both = try await both()
        await open(both.world, [.tcp, .ble])
        let channel = try await both.world.client.openAudio(callID: "call-1")
        #expect(channel.transport == .tcp && both.phone.prefaces.filter { $0 == .audio }.count == 1)
        // A live connection is never moved: not when Wi-Fi comes during Bluetooth sound either.
        both.world.browser.show([])
        both.phone.open(.tcp)?.close()
        await both.world.reaches(.connected(.ble))
        #expect(!channel.isEnded, "the sound has its own connection")
        await channel.stop()
        let overBLE = try await both.world.client.openAudio(callID: "call-1")
        #expect(overBLE.transport == .ble)
        both.world.browser.show([both.server.service("again")])
        await both.world.reaches(.connected(.tcp))
        await settle()
        #expect(!overBLE.isEnded)
        await overBLE.stop()
    }

    // MARK: C-04, C-05: measured, in real time

    private static let air = RadioPipe.Air(rate: 100, interval: 30, opening: 60)

    /// What the app does: opens again as soon as it ended, and tries again a little later when that fails.
    private func converse(_ both: Both, until end: ContinuousClock.Instant, _ talker: Talker, _ used: @escaping @Sendable (AudioChannel) -> Void) -> Task<Void, Never> {
        Task {
            while ContinuousClock.now < end, !Task.isCancelled {
                guard let channel = try? await both.world.client.openAudio(callID: "call-1") else {
                    try? await Task.sleep(for: .milliseconds(200))
                    continue
                }
                used(channel)
                talker.use(channel)
                await channel.ended()
            }
        }
    }

    private enum Loss: String, CaseIterable { case wifiClosed, wifiSilent, wifiSilentWhileOpening, bluetoothClosed, bluetoothSilent, bluetoothClosedUnused }

    @Test(arguments: Loss.allCases) private func aTransportDies(_ loss: Loss) async throws {
        let startsOnBLE = loss == .bluetoothClosed || loss == .bluetoothSilent
        let both = try await both(realTime: true, air: Self.air)
        await open(both.world, [.tcp, .ble])
        if startsOnBLE {
            // Wi-Fi comes back only after the sound is on Bluetooth.
            both.world.browser.show([])
            both.phone.open(.tcp)?.close()
            await both.world.reaches(.connected(.ble))
        }
        let talker = Talker(nil)
        let channels = Channels()
        if loss == .wifiSilentWhileOpening { both.phone.set { $0.frozen = [.tcp] } }
        let task = converse(both, until: .now + .seconds(60), talker) { channels.add($0) }
        defer { task.cancel(); talker.stop() }
        if loss != .wifiSilentWhileOpening {
            await eventually("sound") { talker.heard.frames.suffix(20).count(where: Talker.isLoud) == 20 }
            #expect(channels.kinds == [startsOnBLE ? .ble : .tcp])
        }
        if startsOnBLE {
            both.world.browser.show([both.server.service("again")])
            await both.world.reaches(.connected(.tcp))
        }
        let begin = ContinuousClock.now
        switch loss {
        case .wifiClosed:
            both.world.browser.show([])
            both.server.stop()
        case .wifiSilent: both.phone.set { $0.frozen = [.tcp] }
        case .wifiSilentWhileOpening: break
        case .bluetoothClosed, .bluetoothClosedUnused:
            both.world.central.setPower(false)
        case .bluetoothSilent:
            both.phone.set { $0.frozen = [.ble] }
            for radio in both.world.central.radios { radio.freeze() }
        }
        if loss == .bluetoothClosedUnused {
            await open(both.world, [.tcp])
            try? await Task.sleep(for: .milliseconds(500))
            #expect(channels.kinds == [.tcp] && talker.longestHole < .milliseconds(200), "the sound does not notice")
            both.world.central.setPower(true)
            await open(both.world, [.tcp, .ble])
            return
        }
        let target: TransportKind = startsOnBLE ? .tcp : .ble
        await eventually("sound on the other way") {
            channels.kinds.last == target && talker.heard.frames.suffix(20).count(where: Talker.isLoud) == 20
        }
        let hole = loss == .wifiSilentWhileOpening ? ContinuousClock.now - begin : talker.longestHole
        print("GAP \(loss.rawValue): \(hole.ms) ms without sound")
        #expect(hole < (loss == .wifiSilentWhileOpening ? .seconds(4) : loss.rawValue.hasSuffix("Silent") ? .seconds(3) : .milliseconds(1200)))
        // Control goes on at the same place.
        #expect(await both.world.phase == .connected(target))
        _ = try await both.world.client.request(Fixture.sms("after"))
    }

    private final class Channels: Sendable {
        private let list = OSAllocatedUnfairLock(initialState: [AudioChannel]())
        func add(_ channel: AudioChannel) { list.withLock { $0.append(channel) } }
        var kinds: [TransportKind] { list.withLock { $0.map(\.transport) } }
    }

    /// The phone has nothing to say (held, or its capture restarts) and answers Pings: nothing is closed.
    @Test func silenceAloneEndsNothing() async throws {
        let both = try await both { $0.swallowsMedia = true }
        await open(both.world, [.tcp, .ble])
        let channel = try await both.world.client.openAudio(callID: "call-1")
        await both.world.advance(upTo: .seconds(20), step: .milliseconds(100)) { both.phone.received.count { $0.payload?.isPing == true } > 6 }
        #expect(!channel.isEnded && both.phone.openKinds == [.tcp, .ble])
        // At most one question in 2 s.
        #expect(both.phone.received.count { $0.payload?.isPing == true } < 16)
    }

    /// With one transport there is nothing to win: the limits of transport.md decide.
    @Test func aSingleTransportIsNotGivenUp() async throws {
        let world = World(mode: .wifiOnly)
        let phone = FakePhone { $0.audioCalls = ["call-1"]; $0.swallowsMedia = true }
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        let channel = try await world.client.openAudio(callID: "call-1")
        phone.set { $0.frozen = [.tcp] }
        for _ in 0..<40 {
            world.clock.advance(.milliseconds(250))
            await settle()
        }
        #expect(!channel.isEnded)
        #expect(await world.phase == .connected(.tcp))
    }

    @Test func theRefusalOfThePhoneIsNotTheTransports() async throws {
        let both = try await both()
        await open(both.world, [.tcp, .ble])
        await #expect(throws: LinkError.audioUnavailable) { try await both.world.client.openAudio(callID: "no such call") }
        #expect(both.phone.openKinds == [.tcp, .ble] && both.phone.prefaces.filter { $0 == .audio }.count == 1)
    }

    // MARK: C-09

    @Test func comingBackToTheAppFindsADeadConnection() async throws {
        let world = World(mode: .wifiOnly)
        let phone = FakePhone()
        let server = try await TCPPhone(phone)
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        await world.client.setForeground(false)
        phone.set { $0.frozen = [.tcp] }
        await world.client.setForeground(true)
        await world.advance(upTo: .seconds(10)) { await world.phase != .connected(.tcp) }
        phone.set { $0.frozen = [] }
        await world.advance(upTo: .seconds(30)) { await world.phase == .connected(.tcp) }
    }

    @Test func anotherNetworkFindsADeadConnection() async throws {
        let both = try await both()
        both.world.paths.show(NetworkPath(isOnWifi: true, interfaces: ["en0"]))
        await open(both.world, [.tcp, .ble])
        // A change that does no harm.
        both.world.paths.show(NetworkPath(isOnWifi: true, hasTunnel: true, interfaces: ["utun3", "en0"]))
        await settle()
        #expect(await both.world.client.state.open == [.tcp, .ble])
        #expect(await both.world.client.state.hasTunnel)
        both.phone.set { $0.frozen = [.tcp] }
        both.world.browser.show([])
        both.world.paths.show(NetworkPath(isOnWifi: false, interfaces: ["pdp_ip0"]))
        await both.world.advance(upTo: .seconds(10)) { await both.world.phase == .connected(.ble) }
    }

    @Test func airplaneModeAndBack() async throws {
        let both = try await both()
        await open(both.world, [.tcp, .ble])
        both.world.central.setPower(false)
        both.world.browser.show([])
        both.phone.open(.tcp)?.close()
        both.world.paths.show(NetworkPath(isOnWifi: false))
        await both.world.reaches(.searching)
        await both.world.advance(upTo: .seconds(10)) { await both.world.client.state.wifiProblem == .notOnWifi }
        #expect(await both.world.client.state.bluetooth == .poweredOff)
        both.world.central.setPower(true)
        both.world.paths.show(NetworkPath(isOnWifi: true))
        both.world.browser.show([both.server.service("again")])
        await open(both.world, [.tcp, .ble])
        #expect(await both.world.client.state.wifiProblem == nil)
    }

    // MARK: C-07, C-08

    @Test func aGuestNetworkHidesThePhone() async throws {
        let both = try await both()
        both.world.paths.show(NetworkPath(isOnWifi: true))
        await open(both.world, [.tcp, .ble])
        both.world.browser.show([])
        both.phone.open(.tcp)?.close()
        await both.world.reaches(.connected(.ble))
        #expect(await both.world.client.state.wifiProblem == nil)
        await both.world.advance(upTo: .seconds(10)) { await both.world.client.state.wifiProblem == .notFound }
        #expect(await both.world.phase == .connected(.ble))
        both.world.browser.show([both.server.service("again")])
        await both.world.reaches(.connected(.tcp))
        #expect(await both.world.client.state.wifiProblem == nil)
    }

    @Test func foundButNothingListens() async throws {
        let world = World()
        let phone = FakePhone()
        let server = try await TCPPhone(phone)
        let service = server.service()
        server.stop()
        _ = world.central.add(phone)
        world.paths.show(NetworkPath(isOnWifi: true))
        world.browser.show([service])
        try await world.client.start()
        await world.reaches(.connected(.ble))
        await world.advance(upTo: .seconds(120)) { await world.client.state.wifiProblem == .refused }
    }

    /// Advertised, but every connection stays without an answer (192.0.2.0/24 belongs to nobody).
    @Test func foundButOutOfReach() async throws {
        let world = World()
        let phone = FakePhone()
        _ = world.central.add(phone)
        world.paths.show(NetworkPath(isOnWifi: true, hasTunnel: true))
        world.browser.show([WifiService(
            id: "x", endpoint: .hostPort(host: "192.0.2.1", port: 9), txt: WifiDiscovery.txtRecord(deviceID: Fixture.deviceID, nonce: Data(count: 8))
        )])
        try await world.client.start()
        await world.reaches(.connected(.ble))
        await world.advance(upTo: .seconds(200), step: .seconds(1)) { await world.client.state.wifiProblem == .unreachable }
        #expect(await world.phase == .connected(.ble))
        #expect(await world.client.state.hasTunnel)
    }

    @Test func tunnelNames() {
        #expect(["utun0", "utun12", "ipsec0", "ppp0"].allSatisfy(SystemPathObserver.isTunnel))
        #expect(!["en0", "pdp_ip0", "bridge100", "awdl0", "llw0", "lo0"].contains(where: SystemPathObserver.isTunnel))
        #expect(TCPTransport.failure(.posix(.ECONNREFUSED)) == .refused && TCPTransport.failure(.posix(.ETIMEDOUT)) == .noAnswer)
        #expect(TCPTransport.failure(.posix(.EHOSTUNREACH)) == .noAnswer && TCPTransport.failure(.posix(.ECONNRESET)) == .other)
    }
}

private extension SBEnvelope.OneOf_Payload {
    var isPing: Bool { if case .ping = self { true } else { false } }
}
