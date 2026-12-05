import Foundation
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// The microphone and the speaker: every 20 ms one frame each way, in real time.
final class Talker: Sendable {
    struct Heard: Sendable {
        var frames: [[Int16]] = []
        /// When each frame was played.
        var times: [ContinuousClock.Instant] = []
        /// The longest that a call of `send` or `playout` took.
        var slowest: Duration = .zero
    }
    private let state = OSAllocatedUnfairLock(initialState: Heard())
    private let channels: OSAllocatedUnfairLock<AudioChannel?>
    private let isStopped = OSAllocatedUnfairLock(initialState: false)
    let start = ContinuousClock.now

    /// 400 Hz, whole periods in a frame.
    static let tone: [Int16] = (0..<PCM.samplesPerFrame).map { Int16(9000 * sin(Double($0) * 2 * .pi * 400 / 16_000)) }
    static func isLoud(_ samples: [Int16]) -> Bool { samples.contains { abs(Int($0)) > 2000 } }

    init(_ channel: AudioChannel?) {
        channels = .init(initialState: channel)
        Thread.detachNewThread { [self] in
            var due = ContinuousClock.now
            while !isStopped.withLock({ $0 }) {
                let begin = ContinuousClock.now
                let channel = channels.withLock { $0 }
                channel?.send(Self.tone, isMuted: false)
                let frame = channel?.playout() ?? PCMConcealer.silence
                let end = ContinuousClock.now
                state.withLock {
                    $0.frames.append(frame)
                    $0.times.append(end)
                    $0.slowest = max($0.slowest, end - begin)
                }
                due += .milliseconds(20)
                Thread.sleep(forTimeInterval: max(0, (due - .now) / .seconds(1)))
            }
        }
    }

    deinit { stop() }
    func stop() { isStopped.withLock { $0 = true } }
    func use(_ channel: AudioChannel?) { channels.withLock { $0 = channel } }
    var heard: Heard { state.withLock { $0 } }
    /// The longest time without sound between the first and the last sound.
    var longestHole: Duration {
        let heard = heard
        let loud = zip(heard.frames, heard.times).filter { Self.isLoud($0.0) }.map(\.1)
        return zip(loud.dropFirst(), loud).map { $0 - $1 }.max() ?? .zero
    }
}

/// Opus over L2CAP against the Swift responder, over a radio that is slow, in pieces, and full of surprises.
@Suite("Audio over L2CAP", .serialized, .timeLimit(.minutes(3)))
struct L2CAPAudioTests {
    private func connected(
        _ air: RadioPipe.Air? = RadioPipe.Air(), limit: Int = 182, info: Data = Data([1, 0, 0x81]), psm: UInt16? = 0x81,
        realTime: Bool = true, _ change: @Sendable (inout FakePhone.Behavior) -> Void = { _ in }
    ) async throws -> (World, FakePhone, UUID) {
        let world = World(realTime: realTime)
        let phone = FakePhone {
            $0.audioCalls = ["call-1"]
            change(&$0)
        }
        let id = world.central.add(phone) {
            $0.l2cap = true
            $0.info = info
            $0.psm = psm
            $0.radio = air
            $0.limit = limit
        }
        try await world.startBLEOnly()
        await world.reaches(.connected(.ble))
        return (world, phone, id)
    }

    private func messages(_ phone: FakePhone) throws -> [AudioMessage] { try phone.audio.map { try AudioMessage(plaintext: $0) } }
    private func wait(_ ms: Int) async { try? await Task.sleep(for: .milliseconds(ms)) }

    /// The Opus packets are what the encoder makes, in order, with the same index.
    @Test func startAndFrames() async throws {
        let (world, phone, _) = try await connected(nil, realTime: false)
        let channel = try await world.client.openAudio(callID: "call-1")
        #expect(channel.transport == .ble && channel.codec == .opus)
        #expect(try messages(phone) == [.start(.opus, callID: "call-1")])
        let frames = (0..<60).map { n in (0..<320).map { Int16(truncatingIfNeeded: ($0 * 37 % 400) * (n % 5) * 8) } }
        for (i, frame) in frames.enumerated() {
            channel.send(frame, isMuted: (20..<40).contains(i))
            world.clock.advance(.milliseconds(20))
            await eventually { channel.statistics.received == (i < 20 ? i + 1 : max(20, i - 19)) }
            _ = channel.playout()
        }
        let sent = try messages(phone).compactMap { message -> (UInt32, Data)? in
            if case .media(let index, let frame) = message { (index, frame) } else { nil }
        }
        #expect(sent.map(\.0) == (0..<20).map { UInt32($0) } + (40..<60).map { UInt32($0) })
        let encoder = AudioPacker(codec: .opus)
        let expected = (Array(0..<20) + Array(40..<60)).map { encoder.pack(.init(index: UInt32($0), samples: frames[$0])) }
        #expect(sent.map { try? AudioMessage.media(index: $0.0, frame: $0.1).encoded() } == expected)
        #expect(sent.allSatisfy { $0.1.count <= 130 })
        #expect(channel.statistics.dropped == 0 && channel.statistics.undecodable == 0)
        await channel.stop()
        #expect(try messages(phone).last == .stop)
        #expect(await world.phase == .connected(.ble))
        _ = try await world.client.request(Fixture.sms("after"))
    }

    /// There and back, with the sizes of the ATT MTUs 23, 185 and 517 and of their L2CAP pieces.
    @Test(arguments: [
        (23, RadioPipe.Air(mtu: 23, rate: 60, interval: 15)), (185, RadioPipe.Air(mtu: 185, rate: 100, interval: 30)),
        (517, RadioPipe.Air(mtu: 517, rate: 200, interval: 45)), (185, RadioPipe.Air(mtu: 185, rate: 45, interval: 30)),
    ])
    func thereAndBack(mtu: Int, air: RadioPipe.Air) async throws {
        let (world, phone, _) = try await connected(air, limit: max(20, min(mtu - 3, 512)))
        let begin = ContinuousClock.now
        let channel = try await world.client.openAudio(callID: "call-1")
        let opening = ContinuousClock.now - begin
        let talker = Talker(channel)
        await wait(4000)
        talker.stop()
        let heard = talker.heard, statistics = channel.statistics
        let loud = heard.frames.suffix(100).count(where: Talker.isLoud)
        let first = zip(heard.frames, heard.times).first { Talker.isLoud($0.0) }.map { $0.1 - talker.start }
        print("""
        L2CAP \(air): opened in \(opening.ms) ms, first sound after \(first?.ms ?? -1) ms there and back, sent \(statistics.sent) \
        received \(statistics.received) dropped \(statistics.dropped) target \(statistics.playoutTarget) slowest send \
        \(statistics.slowestSend.ms) ms, \(statistics.playout)
        """)
        #expect(loud > 95 && statistics.dropped == 0 && statistics.undecodable == 0)
        #expect(heard.slowest < .milliseconds(20), "never waits")
        // There and back over the radio, with both buffers: the phone's is not in it.
        #expect(first ?? .seconds(9) < .milliseconds(500))
        #expect(world.central.radios.last?.pieces.max() ?? 0 <= mtu && phone.prefaces == [.audio])
        await channel.stop()
    }

    /// Slower than the codec: sending never waits, old sound is dropped here, and what is on the way is what the channel's
    /// own buffer holds, not more. How large that buffer is on an iPhone must be measured there.
    @Test(arguments: [(30.0, 1024), (30, 4096), (20, 1024)])
    func tooSlow(rate: Double, buffer: Int) async throws {
        let (world, phone, _) = try await connected(RadioPipe.Air(rate: rate, buffer: buffer)) { $0.swallowsMedia = true }
        let channel = try await world.client.openAudio(callID: "call-1")
        let before = phone.audio.count
        let talker = Talker(channel)
        await wait(8000)
        talker.stop()
        let statistics = channel.statistics
        // The age of the last frame that arrived: its index is the time it was spoken.
        let (last, at) = phone.state.withLock { ($0.audio.last!, $0.audioTimes.last!) }
        guard case .media(let index, _) = try AudioMessage(plaintext: last) else {
            Issue.record("no media")
            return
        }
        let age = at - talker.start - .milliseconds(Int(index) * 20)
        let expected = Duration.milliseconds(Double(buffer) * 8 / rate)
        print("L2CAP too slow: \(rate) kbit/s, buffer \(buffer): sent \(statistics.sent) dropped \(statistics.dropped) arrived \(phone.audio.count - before), age \(age.ms) ms (buffer alone \(expected.ms)), slowest send \(statistics.slowestSend.ms) ms")
        #expect(statistics.dropped > 20 && statistics.sent > 60 && talker.heard.slowest < .milliseconds(20))
        #expect(age < expected + .milliseconds(400))
        #expect(world.central.radios.last!.largestBacklog <= buffer)
        // Hanging up does not wait for it.
        let begin = ContinuousClock.now
        await channel.stop()
        #expect(ContinuousClock.now - begin < .milliseconds(700))
    }

    /// The radio is away for a while: what is old by then is not played, and the delay is as short as before.
    @Test func aStall() async throws {
        let (world, phone, _) = try await connected(RadioPipe.Air(rate: 100, buffer: 1024))
        let channel = try await world.client.openAudio(callID: "call-1")
        let talker = Talker(channel)
        await wait(1500)
        world.central.radios.last!.freeze()
        await wait(1000)
        world.central.radios.last!.freeze(false)
        await wait(2500)
        talker.stop()
        let statistics = channel.statistics
        print("L2CAP stall of 1 s: dropped \(statistics.dropped) target \(statistics.playoutTarget) hole \(talker.longestHole.ms) ms slowest send \(statistics.slowestSend.ms) ms \(statistics.playout)")
        #expect(statistics.dropped > 20 && statistics.slowestSend > .milliseconds(500))
        #expect(talker.heard.frames.suffix(30).count(where: Talker.isLoud) == 30 && talker.longestHole < .milliseconds(1700))
        #expect(talker.heard.slowest < .milliseconds(20) && !channel.isEnded)
        let (last, at) = phone.state.withLock { ($0.audio.last!, $0.audioTimes.last!) }
        if case .media(let index, _) = try AudioMessage(plaintext: last) {
            #expect(at - talker.start - .milliseconds(Int(index) * 20) < .milliseconds(250), "no delay is left behind")
        }
        await channel.stop()
    }

    @Test func onlyOpusOverBLE() async throws {
        // A phone that answers with PCM, with another call, or with a frame first.
        for answer in ["010063616c6c2d31", "010163616c6c2d32", "020000000009"] {
            let (world, _, _) = try await connected(nil, realTime: false) { $0.startAnswer = Data(hex: answer) }
            await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "call-1") }
            #expect(await world.phase == .connected(.ble))
        }
        let (world, _, _) = try await connected(nil, realTime: false)
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "another") }
        _ = try await world.client.openAudio(callID: "call-1")
    }

    /// Bytes that are no Opus are concealed; sizes that audio.md forbids close the connection.
    @Test func hostileFrames() async throws {
        let (world, phone, _) = try await connected(nil, realTime: false) { $0.swallowsMedia = true }
        let channel = try await world.client.openAudio(callID: "call-1")
        let link = try #require(phone.state.withLock { $0.audioLinks.last })
        for i in 0..<400 {
            let length = [1, 2, 60, 300, 1275][i % 5]
            let bytes = Data((0..<length).map { UInt8(truncatingIfNeeded: ($0 + 1) * (i + 3) * 73) })
            link.sendAudio(try AudioMessage.media(index: UInt32(i), frame: bytes).encoded())
            world.clock.advance(.milliseconds(20))
            await eventually { channel.statistics.received == i + 1 }
            #expect(channel.playout().count == PCM.samplesPerFrame)
        }
        #expect(!channel.isEnded && channel.statistics.undecodable > 50)
        link.sendAudio(try AudioMessage.media(index: 1000, frame: Data(count: 1276)).encoded())
        #expect(await channel.ended() == false)
        #expect(await world.phase == .connected(.ble))
    }

    @Test func thePhoneOffersItLaterOrUnderANewNumber() async throws {
        // None at first.
        var (world, phone, id) = try await connected(nil, info: Data([1, 0, 0]), realTime: false)
        await #expect(throws: LinkError.audioUnavailable) { try await world.client.openAudio(callID: "call-1") }
        #expect(phone.prefaces.isEmpty)
        world.central.change(id) { $0.info = Data([1, 0, 0x81]) }
        _ = try await world.client.openAudio(callID: "call-1")
        // A new number while the connection stays.
        (world, phone, id) = try await connected(nil, realTime: false)
        world.central.change(id) {
            $0.psm = 0x91
            $0.info = Data([1, 0, 0x91])
        }
        _ = try await world.client.openAudio(callID: "call-1")
        #expect(phone.prefaces == [.audio])
        // Broken for good.
        world.central.change(id) { $0.l2cap = false }
        await #expect(throws: LinkError.self) { try await world.client.openAudio(callID: "call-1") }
        #expect(await world.phase == .connected(.ble))
    }

    @Test func endsWithTheConnectionAndOpensAgain() async throws {
        let (world, phone, id) = try await connected(RadioPipe.Air())
        let channel = try await world.client.openAudio(callID: "call-1")
        world.central.dropLink(id)
        #expect(await channel.ended() == false)
        await eventually("a new control session") { phone.handshakes == 3 }
        await world.reaches(.connected(.ble))
        let again = try await world.client.openAudio(callID: "call-1")
        #expect(again.transport == .ble && !again.isEnded)
        // The older one gives way to the newer one.
        let newest = try await world.client.openAudio(callID: "call-1")
        _ = await again.ended()
        #expect(!newest.isEnded)
        await newest.stop()
    }
}

extension Duration {
    var ms: Int { Int(self / .milliseconds(1)) }
}
