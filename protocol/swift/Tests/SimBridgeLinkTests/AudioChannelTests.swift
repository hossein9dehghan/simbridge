import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// audio.md over real TCP on loopback, against the Swift responder.
@Suite("Audio channel", .timeLimit(.minutes(2)))
struct AudioChannelTests {
    private func connected(_ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in }) async throws -> (World, TCPPhone) {
        let world = World()
        let server = try await TCPPhone(FakePhone {
            $0.audioCalls = ["call-1"]
            change(&$0)
        })
        world.browser.show([server.service()])
        try await world.client.start()
        await world.reaches(.connected(.tcp))
        return (world, server)
    }

    private func tone(_ n: Int) -> [Int16] { (0..<PCM.samplesPerFrame).map { Int16(truncatingIfNeeded: n * 331 + $0 * 7) } }

    private func messages(_ phone: FakePhone) throws -> [AudioMessage] { try phone.audio.map { try AudioMessage(plaintext: $0) } }

    @Test func thereAndBack() async throws {
        let (world, server) = try await connected()
        let channel = try await world.client.openAudio(callID: "call-1")
        #expect(try messages(server.phone) == [.start(.pcm, callID: "call-1")])
        var heard: [[Int16]] = []
        for i in 0..<100 {
            channel.send(tone(i), isMuted: false)
            world.clock.advance(.milliseconds(20))
            await eventually("frame \(i)") { channel.statistics.received == i + 1 }
            heard.append(channel.playout())
        }
        // 100 ms of delay, then everything in order and unchanged; later the delay gets shorter.
        #expect(heard.prefix(4).allSatisfy { $0 == PCMConcealer.silence })
        #expect(Array(heard[4..<60]) == (0..<56).map(tone))
        #expect(heard.suffix(20).allSatisfy { sample in (70..<100).contains { tone($0) == sample } })
        #expect(channel.statistics.dropped == 0 && channel.statistics.playout.gaps == 0 && channel.statistics.playout.underruns == 0)
        await channel.stop()
        #expect(try messages(server.phone).last == .stop)
        #expect(channel.isEnded && channel.playout() == PCMConcealer.silence)
        await channel.ended()
        // Control goes on.
        #expect(await world.phase == .connected(.tcp))
        _ = try await world.client.request(Fixture.sms("after"))
    }

    @Test func mutedFramesAreNotSentAndTheIndexGoesOn() async throws {
        let (world, server) = try await connected()
        let channel = try await world.client.openAudio(callID: "call-1")
        for i in 0..<30 {
            channel.send(tone(i), isMuted: (10..<20).contains(i))
            world.clock.advance(.milliseconds(20))
            await settle()
        }
        // Wrong lengths are nothing.
        channel.send([1, 2, 3], isMuted: false)
        await eventually { server.phone.audio.count == 21 }
        let indexes = try messages(server.phone).compactMap { if case .media(let index, _) = $0 { index } else { nil } }
        #expect(indexes == (0..<10).map { UInt32($0) } + (20..<30).map { UInt32($0) })
    }

    @Test func aRefusedCall() async throws {
        let (world, server) = try await connected()
        defer { server.stop() }
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "another") }
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "") }
        // And then the right one.
        _ = try await world.client.openAudio(callID: "call-1")
        #expect(await world.phase == .connected(.tcp))
    }

    @Test(arguments: ["010164", "01016361", "0200000000" + String(repeating: "00", count: 640), "03", "07"])
    func aWrongAnswerToStart(hex: String) async throws {
        let (world, server) = try await connected { $0.startAnswer = Data(hex: hex) }
        defer { server.stop() }
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "call-1") }
    }

    @Test func noAnswerToStart() async throws {
        let (world, server) = try await connected { $0.ignoresStart = true }
        let opening = Task { try await world.client.openAudio(callID: "call-1") }
        await eventually { server.phone.audio.count == 1 }
        await world.advance(upTo: .seconds(6)) { server.phone.state.withLock { $0.audioLinks.last?.isOpen() == false } }
        await #expect(throws: LinkError.audioUnavailable) { try await opening.value }
        // Cancelled meanwhile.
        let cancelled = Task { try await world.client.openAudio(callID: "call-1") }
        await eventually { server.phone.audio.count == 2 }
        cancelled.cancel()
        await #expect(throws: LinkError.audioUnavailable) { try await cancelled.value }
        await eventually { server.phone.state.withLock { $0.audioLinks.last?.isOpen() == false } }
    }

    @Test(arguments: ["repeated index", "wrong length", "second start", "unknown kind", "stop"])
    func thePhoneBreaksTheRules(how: String) async throws {
        let (world, server) = try await connected()
        let channel = try await world.client.openAudio(callID: "call-1")
        let link = try #require(server.phone.state.withLock { $0.audioLinks.last })
        let good = try AudioMessage.media(index: 5, frame: Data(count: 640)).encoded()
        link.sendAudio(good)
        await eventually { channel.statistics.received == 1 }
        switch how {
        case "repeated index": link.sendAudio(good)
        case "wrong length": link.sendAudio(try AudioMessage.media(index: 6, frame: Data(count: 320)).encoded())
        case "second start": link.sendAudio(try AudioMessage.start(.pcm, callID: "call-1").encoded())
        case "unknown kind": link.sendAudio(Data([0x10]))
        default: link.sendAudio(Data([3]))
        }
        #expect(await channel.ended() == (how == "stop"))
        #expect(channel.isEnded)
        await eventually("closed") { !link.isOpen() }
        #expect(await world.phase == .connected(.tcp))
    }

    @Test func theEndOfTheLastSessionEndsTheSound() async throws {
        let (world, server) = try await connected()
        let channel = try await world.client.openAudio(callID: "call-1")
        world.browser.show([])
        server.phone.open(.tcp)?.close()
        await channel.ended()
        // Harmless afterwards.
        channel.send(tone(1), isMuted: false)
        await channel.stop()
        #expect(channel.playout() == PCMConcealer.silence)
    }

    /// The phone stops reading: sending never waits, and only little piles up.
    @Test func aStalledNetworkDropsTheOldest() async throws {
        let (world, server) = try await connected { $0.stallsAudio = true; $0.ignoresStart = true }
        // It cannot answer START, so the answer comes from the test.
        let opening = Task { try await world.client.openAudio(callID: "call-1") }
        await eventually { server.phone.state.withLock { !$0.audioLinks.isEmpty } }
        server.phone.state.withLock { $0.audioLinks.last }?.sendAudio(try AudioMessage.start(.pcm, callID: "call-1").encoded())
        let channel = try await opening.value
        let start = ContinuousClock.now
        for i in 0..<2000 {
            channel.send(tone(i), isMuted: false)
            world.clock.advance(.milliseconds(20))
            if i % 20 == 0 { try await Task.sleep(for: .milliseconds(1)) }
        }
        #expect(ContinuousClock.now - start < .seconds(5))
        await settle()
        let statistics = channel.statistics
        print("STALL sent=\(statistics.sent) dropped=\(statistics.dropped)")
        #expect(statistics.sent + statistics.dropped <= 2000 && statistics.dropped > 1000)
        await channel.stop()
        #expect(channel.isEnded)
    }
}
