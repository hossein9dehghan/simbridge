import Foundation
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// The sound of a call on two ways with a phone that knows them (audio.md), in real time: real TCP on loopback, a slow stand-in
/// radio.
@Suite("Two ways", .serialized, .timeLimit(.minutes(4)))
struct TwoWaysLinkTests {
    private struct Both {
        let world: World
        let phone: FakePhone
        let server: TCPPhone
        let peripheral: UUID
        var moves: [LinkHistoryEvent] { world.history.filter { if case .soundMoved = $0 { true } else { false } } }
    }

    private static let air = RadioPipe.Air(rate: 100, interval: 30, opening: 60)

    private func both(_ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in }) async throws -> Both {
        let world = World(realTime: true)
        let phone = FakePhone {
            $0.audioCalls = ["call-1"]
            $0.knowsTwoWays = true
            change(&$0)
        }
        let server = try await TCPPhone(phone)
        let id = world.central.add(phone) {
            $0.l2cap = true
            $0.info = Data([1, 0, 0x81])
            $0.radio = Self.air
        }
        world.browser.show([server.service()])
        try await world.client.start()
        await open(world, [.tcp, .ble])
        return Both(world: world, phone: phone, server: server, peripheral: id)
    }

    private func open(_ world: World, _ kinds: Set<TransportKind>) async {
        await eventually("open \(kinds)") { await world.client.state.open == kinds }
    }

    private func sound(_ both: Both) async -> SoundWay? { await both.world.client.state.sound }
    private func wait(_ ms: Int) async { try? await Task.sleep(for: .milliseconds(ms)) }

    /// A call that has run for long enough to have the second connection.
    private func call(_ both: Both) async throws -> (AudioChannel, Talker) {
        let channel = try await both.world.client.openAudio(callID: "call-1")
        let talker = Talker(channel)
        await eventually("sound") { talker.heard.frames.suffix(20).count(where: Talker.isLoud) == 20 }
        await eventually("the second connection") { channel.open == [.tcp, .ble] }
        #expect(channel.transport == .tcp && channel.flowing == [.tcp])
        return (channel, talker)
    }

    @Test func theSecondConnectionWaits() async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        let mine = both.phone.audio.count
        await wait(1500)
        #expect(talker.longestHole < .milliseconds(80))
        #expect(both.moves.isEmpty && channel.flowing == [.tcp] && both.phone.state.withLock { $0.joins } == 1)
        #expect(both.phone.audio.count - mine < 100, "one copy of each frame")
        let way = await sound(both)
        #expect(way?.kind == .tcp && way?.isDoubled == false && way?.isWeak == false && way?.reason == .first && (way?.level ?? .bad) >= .fair)
        await channel.stop()
        await eventually("over") { await sound(both) == nil }
        await eventually("closed") { await both.world.client.audioConnections == 0 }
        // And again.
        let again = try await both.world.client.openAudio(callID: "call-1")
        #expect(!again.isEnded)
        await again.stop()
        talker.stop()
    }

    private enum Loss: String, CaseIterable { case closed, silent, switchedOff, forbidden }

    /// C-04 without an end of the sound.
    @Test(arguments: Loss.allCases) private func wifiGoes(_ loss: Loss) async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        switch loss {
        case .closed:
            both.world.browser.show([])
            both.server.stop()
        case .silent: both.phone.set { $0.frozen = [.tcp] }
        case .switchedOff:
            both.world.browser.show([])
            both.phone.state.withLock { $0.audioLinks.filter { $0.kind == .tcp } + $0.links.filter { $0.kind == .tcp } }.forEach { $0.close() }
        case .forbidden: await both.world.client.setMode(.bluetoothOnly)
        }
        await eventually("moved") { channel.transport == .ble && channel.flowing == [.ble] }
        await eventually("sound on it") { talker.heard.frames.suffix(40).count(where: Talker.isLoud) == 40 }
        await wait(1000)
        talker.stop()
        print("GAP two ways, Wi-Fi \(loss.rawValue): \(talker.longestHole.ms) ms, \(channel.statistics.playout), \(both.moves)")
        // Between 20 and 200 ms here; a busy Mac adds to it.
        #expect(talker.longestHole < (loss == .silent ? .milliseconds(500) : .milliseconds(350)))
        #expect(!channel.isEnded && both.moves.count == 1 && channel.statistics.playout.underruns <= 2)
        #expect(await sound(both)?.kind == .ble)
        await eventually("messages too") { await both.world.client.state.phase == .connected(.ble) }
        _ = try await both.world.client.request(Fixture.sms("after"))
        #expect(both.phone.kinds(of: "after") == [.ble])
        await channel.stop()
    }

    /// Wi-Fi is still there but slow: no frame is lost by the change, and messages follow the sound.
    @Test func wifiStalls() async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        both.phone.set { $0.frozen = [.tcp] }
        await eventually("help") { channel.flowing.count == 2 || channel.transport == .ble }
        both.phone.set { $0.frozen = [] }
        await wait(1500)
        talker.stop()
        print("GAP two ways, Wi-Fi stalls for a moment: \(talker.longestHole.ms) ms, moves \(both.moves)")
        #expect(!channel.isEnded && talker.longestHole < .milliseconds(500) && both.moves.count <= 1)
        await channel.stop()
    }

    /// The one that waits goes and comes back; the sound does not notice.
    @Test func bluetoothGoesAndComesBack() async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        both.world.central.dropLink(both.peripheral)
        await eventually("gone") { channel.open == [.tcp] }
        await eventually("and back") { channel.open == [.tcp, .ble] }
        talker.stop()
        #expect(talker.longestHole < .milliseconds(80) && both.moves.isEmpty && !channel.isEnded)
        await channel.stop()
    }

    /// Both break: the sound ends, and opens again, as in version 1.
    @Test func bothGo() async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        both.world.central.dropLink(both.peripheral)
        both.phone.state.withLock { $0.audioLinks.filter { $0.kind == .tcp } }.forEach { $0.close() }
        #expect(await channel.ended() == false)
        let again = try await both.world.client.openAudio(callID: "call-1")
        talker.use(again)
        await eventually("sound") { talker.heard.frames.suffix(20).count(where: Talker.isLoud) == 20 }
        talker.stop()
        await again.stop()
    }

    @Test func theEndOfTheCallEndsBoth() async throws {
        let both = try await both()
        let (channel, talker) = try await call(both)
        talker.stop()
        both.phone.state.withLock { $0.audioLinks }.forEach { $0.sendAudio(Data([3])) }
        #expect(await channel.ended())
        await eventually("closed") { await both.world.client.audioConnections == 0 }
    }

    @Test func aRefusedJoinHarmsNothing() async throws {
        let both = try await both { $0.refusesJoin = true }
        let channel = try await both.world.client.openAudio(callID: "call-1")
        let talker = Talker(channel)
        await eventually("tried") { both.phone.state.withLock { $0.joins } == 1 }
        await wait(800)
        talker.stop()
        #expect(channel.open == [.tcp] && !channel.isEnded && talker.heard.frames.suffix(30).count(where: Talker.isLoud) == 30)
        // Wi-Fi goes: as in version 1.
        both.world.browser.show([])
        both.server.stop()
        #expect(await channel.ended() == false)
        #expect(try await both.world.client.openAudio(callID: "call-1").transport == .ble)
    }

    /// Nothing new is ever said to a phone that does not know it.
    @Test func anOlderPhoneHearsNothingNew() async throws {
        let both = try await both { $0.knowsTwoWays = false }
        let channel = try await both.world.client.openAudio(callID: "call-1")
        let talker = Talker(channel)
        await wait(4000)
        talker.stop()
        #expect(channel.open == [.tcp] && talker.longestHole < .milliseconds(100))
        let kinds = Set(both.phone.audio.compactMap(\.first))
        #expect(kinds == [1, 2] && both.phone.prefaces.filter { $0 == .audio }.count == 1)
        #expect(!both.phone.received.contains { $0.ping.use })
        await channel.stop()
    }

    /// Messages go where the rule says, or where this side asked, and the phone is told.
    @Test func messagesMoveAndComeBack() async throws {
        let both = try await both()
        #expect(await both.world.client.state.phase == .connected(.tcp))
        await both.world.client.prefer(.ble)
        #expect(await both.world.client.state.phase == .connected(.ble))
        await eventually("told") { both.phone.received.contains { $0.ping.use } }
        let session = await both.world.client.state.activeSession
        _ = try await both.world.client.request(Fixture.sms("there"))
        await both.world.client.prefer(nil)
        #expect(await both.world.client.state.phase == .connected(.tcp))
        #expect(await both.world.client.state.activeSession != session, "the app sees it as another session")
        await eventually("told again") { both.phone.received.count { $0.ping.use } == 2 }
        _ = try await both.world.client.request(Fixture.sms("back"))
        #expect(both.phone.kinds(of: "there") == [.ble] && both.phone.kinds(of: "back") == [.tcp])
        // The preferred one goes: the rule again.
        await both.world.client.prefer(.ble)
        both.world.central.setPower(false)
        await eventually("the rule") { await both.world.client.state.phase == .connected(.tcp) }
        await eventually("history") {
            both.world.history.filter { if case .messagesMoved = $0 { true } else { false } } == [.messagesMoved(.ble), .messagesMoved(.tcp), .messagesMoved(.ble)]
        }
    }
}
