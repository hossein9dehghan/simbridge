import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("audio.md messages", .timeLimit(.minutes(2)))
struct AudioMessageTests {
    private let frame = Data((0..<PCM.bytesPerFrame).map { UInt8(truncatingIfNeeded: $0) })

    @Test func wireFormat() throws {
        #expect(try AudioMessage.start(.pcm, callID: "abc").encoded().hex == "0100616263")
        #expect(try AudioMessage.start(.opus, callID: "a").encoded().hex == "010161")
        #expect(try AudioMessage.media(index: 0x0102_0304, frame: Data([9, 8])).encoded().hex == "02010203040908")
        #expect(try AudioMessage.stop.encoded().hex == "03")
        for message in [AudioMessage.start(.pcm, callID: "x-ü"), .media(index: .max, frame: frame), .stop] {
            #expect(try AudioMessage(plaintext: message.encoded()) == message)
            // Also from a slice, whose first index is not 0.
            #expect(try AudioMessage(plaintext: (Data([7, 7]) + message.encoded()).dropFirst(2)) == message)
        }
        #expect(PCM.data([1, -2]).hex == "0100feff" && PCM.samples(Data(hex: "0100feff")) == [1, -2])
    }

    @Test(arguments: [
        ("", AudioError.wrongLength), ("00", .unknownKind), ("07", .unknownKind), ("ff", .unknownKind),
        ("01", .wrongLength), ("0100", .wrongLength), ("010261", .unknownCodec), ("0100ff", .badCallID),
        ("0100" + String(repeating: "61", count: 65), AudioError.badCallID),
        ("02", .wrongLength), ("0200000000", .wrongLength), ("0300", .wrongLength),
    ])
    func refused(hex: String, error: AudioError) {
        #expect(throws: error) { try AudioMessage(plaintext: Data(hex: hex)) }
    }

    @Test func callIDLimits() throws {
        #expect(throws: AudioError.badCallID) { try AudioMessage.start(.pcm, callID: "").encoded() }
        #expect(throws: AudioError.badCallID) { try AudioMessage.start(.pcm, callID: String(repeating: "x", count: 65)).encoded() }
        #expect(throws: AudioError.badCallID) { try AudioExchange(codec: .pcm, callID: "").start() }
        _ = try AudioMessage.start(.pcm, callID: String(repeating: "x", count: 64)).encoded()
    }

    private func media(_ index: UInt32, _ length: Int = PCM.bytesPerFrame) throws -> Data {
        try AudioMessage.media(index: index, frame: Data(repeating: 1, count: length)).encoded()
    }

    private func refusal(_ exchange: AudioExchange, _ plaintext: Data) throws -> AudioError? {
        var exchange = exchange
        do { _ = try exchange.receive(plaintext) } catch let error as AudioError { return error }
        return nil
    }

    @Test func exchange() throws {
        var exchange = AudioExchange(codec: .pcm, callID: "c")
        #expect(try exchange.start().hex == "010063")
        #expect(try refusal(exchange, media(0)) == .mediaBeforeStart)
        for wrong in ["010163", "010064", "01006363"] {
            #expect(try refusal(exchange, Data(hex: wrong)) == .wrongStart)
        }
        #expect(try exchange.receive(Data(hex: "010063")) == .started && exchange.isStarted)
        #expect(try refusal(exchange, Data(hex: "010063")) == .wrongStart)
        #expect(try exchange.receive(media(0)) == .media(index: 0, frame: Data(repeating: 1, count: 640)))
        #expect(try exchange.receive(media(7)) == .media(index: 7, frame: Data(repeating: 1, count: 640)))
        for index in [UInt32(0), 6, 7] {
            #expect(try refusal(exchange, media(index)) == .indexNotIncreasing)
        }
        for length in [1, 639, 641, 1280] {
            #expect(try refusal(exchange, media(8, length)) == .wrongLength)
        }
        #expect(try exchange.receive(media(.max)) != .stopped)
        #expect(try exchange.receive(Data([3])) == .stopped)
        #expect(throws: AudioError.afterStop) { try exchange.receive(Data([3])) }
        #expect(throws: AudioError.afterStop) { try exchange.receive(media(9)) }
        // Opus frames may be shorter and longer.
        var opus = AudioExchange(codec: .opus, callID: "c")
        _ = try opus.receive(opus.start())
        _ = try opus.receive(media(0, 1))
        _ = try opus.receive(media(1, 1275))
        #expect(throws: AudioError.wrongLength) { try opus.receive(media(2, 1276)) }
    }

    @Test func nothingIsPrinted() throws {
        let message = AudioMessage.media(index: 5, frame: Data([0xab, 0xcd]))
        var dumped = ""
        dump(message, to: &dumped)
        #expect("\(message)" == "AudioMessage(redacted)" && "\(String(reflecting: message))" == "AudioMessage(redacted)" && !dumped.contains("171"))
    }

    @Test func outgoingIndexCountsTimeNotFrames() {
        var index = OutgoingIndex()
        var now = Duration.seconds(50)
        #expect(index.advance(now: now) == 0)
        // Jitter of the capture changes nothing.
        for (n, ms) in [1, 0, 60, 0, 0, 20, 100].enumerated() {
            now += .milliseconds(ms)
            #expect(index.advance(now: now) == UInt32(n + 1))
        }
        // No microphone for a second.
        now += .seconds(1)
        #expect(index.advance(now: now) == 57)
        now += .milliseconds(20)
        #expect(index.advance(now: now) == 58)
    }

    @Test func sendQueueKeepsTheNewest() {
        var queue = AudioSendQueue()
        for i in 0..<8 { queue.append(.init(index: UInt32(i), samples: [])) }
        #expect(queue.count == 5 && queue.dropped == 3)
        #expect((0..<6).map { _ in queue.popFirst()?.index } == [3, 4, 5, 6, 7, nil])
    }
}

@Suite("Jitter buffer", .timeLimit(.minutes(2)))
struct JitterBufferTests {
    private func frame(_ i: Int) -> Data { Data([UInt8(truncatingIfNeeded: i)]) }
    private func ms(_ ms: Int) -> Duration { .seconds(1000) + .milliseconds(ms) }
    private func out(_ i: Int) -> JitterBuffer.Output { .frame(frame(i)) }

    @Test func startsAtHundredMilliseconds() {
        var buffer = JitterBuffer()
        #expect(buffer.pull() == .empty && buffer.target == 5)
        for i in 0..<4 {
            buffer.insert(frame(i), index: UInt32(i), now: ms(i * 20))
            #expect(buffer.pull() == .empty && buffer.depth == i + 1)
        }
        buffer.insert(frame(4), index: 4, now: ms(80))
        #expect((0..<5).map { _ in buffer.pull() } == (0..<5).map(out))
        #expect(buffer.statistics.underruns == 0)
        #expect(buffer.pull() == .empty && buffer.statistics.underruns == 1)
    }

    @Test func gapsAreReportedAndLateFramesDropped() {
        var buffer = JitterBuffer()
        for i in [0, 1, 2, 3, 4, 6] { buffer.insert(frame(i), index: UInt32(i), now: ms(i * 20)) }
        // Seven frames of time are two more than the target, so the oldest two go.
        #expect((0..<5).map { _ in buffer.pull() } == [out(2), out(3), out(4), .gap, out(6)])
        #expect(buffer.statistics.gaps == 1 && buffer.statistics.skipped == 2)
        buffer.insert(frame(5), index: 5, now: ms(160))
        #expect(buffer.statistics.late == 1 && buffer.depth == 0)
    }

    /// Feeds `count` frames that arrive `delay(i)` ms late, and pulls every 20 ms.
    private func run(_ buffer: inout JitterBuffer, frames: Range<Int>, delay: (Int) -> Int) -> [JitterBuffer.Output] {
        var arrivals = frames.map { (index: $0, at: $0 * 20 + delay($0)) }
        // TCP keeps the order.
        for i in arrivals.indices.dropFirst() { arrivals[i].at = max(arrivals[i].at, arrivals[i - 1].at) }
        var result: [JitterBuffer.Output] = []
        var next = 0
        for tick in frames {
            while next < arrivals.count, arrivals[next].at <= tick * 20 {
                buffer.insert(frame(arrivals[next].index), index: UInt32(arrivals[next].index), now: ms(arrivals[next].at))
                next += 1
            }
            result.append(buffer.pull())
        }
        return result
    }

    @Test func aSteadyStreamGetsTheShortestDelay() {
        var buffer = JitterBuffer()
        let heard = run(&buffer, frames: 0..<1000) { _ in 0 }
        #expect(buffer.target == 3)
        #expect(buffer.statistics.underruns == 0 && buffer.statistics.gaps == 0 && buffer.statistics.skipped == 2)
        #expect(heard.dropFirst(4).count { $0 == .empty } == 0)
        #expect(buffer.depth == 2)
    }

    /// What the test phone does: captured sound comes in threes, 60 ms apart.
    @Test(arguments: [0, 7, 15]) func burstsOfThree(jitter: Int) {
        var buffer = JitterBuffer()
        let heard = run(&buffer, frames: 0..<3000) { 40 - ($0 % 3) * 20 + ($0 / 3 * 5) % (jitter + 1) }
        #expect((4...5).contains(buffer.target))
        #expect(buffer.statistics.underruns == 0 && buffer.statistics.gaps == 0)
        #expect(heard.dropFirst(10).count { $0 == .empty } == 0)
        // Never more than the target and what one burst adds.
        #expect(buffer.depth <= buffer.target + 2)
    }

    @Test func jitterMakesItDeeperAndCalmMakesItShorter() {
        var buffer = JitterBuffer()
        // Every tenth frame is 90 ms late, and those behind it wait for it.
        _ = run(&buffer, frames: 0..<500) { $0 % 10 == 0 ? 90 : 0 }
        #expect((6...8).contains(buffer.target))
        let before = buffer.statistics.underruns
        _ = run(&buffer, frames: 500..<1000) { $0 % 10 == 0 ? 90 : 0 }
        #expect(buffer.statistics.underruns - before <= 1)
        _ = run(&buffer, frames: 1000..<3000) { _ in 0 }
        #expect(buffer.target == 3 && buffer.depth <= 3)
    }

    @Test func aStallDoesNotLeaveDelayBehind() {
        var buffer = JitterBuffer()
        _ = run(&buffer, frames: 0..<200) { _ in 0 }
        // Nothing for 800 ms, then everything at once.
        let heard = run(&buffer, frames: 200..<300) { $0 < 240 ? (240 - $0) * 20 : 0 }
        #expect(heard.contains(.empty))
        #expect(buffer.target == 12 && buffer.depth <= 12)
        #expect(buffer.statistics.skipped >= 25)
    }

    @Test func tooFullForTwoSecondsLosesOneFrame() {
        var buffer = JitterBuffer()
        _ = run(&buffer, frames: 0..<500) { _ in 0 }
        let before = buffer.statistics.skipped
        // Two frames too many stay in the buffer: this side pulled two fewer.
        buffer.insert(frame(500), index: 500, now: ms(10_000))
        buffer.insert(frame(501), index: 501, now: ms(10_020))
        for i in 502..<601 {
            buffer.insert(frame(i), index: UInt32(i), now: ms(i * 20))
            _ = buffer.pull()
        }
        #expect(buffer.statistics.skipped == before)
        for i in 601..<810 {
            buffer.insert(frame(i), index: UInt32(i), now: ms(i * 20))
            _ = buffer.pull()
        }
        #expect(buffer.statistics.skipped - before == 2)
        #expect(buffer.statistics.gaps == 0 && buffer.statistics.underruns == 0)
    }

    @Test func theBufferIsBoundedWhenNobodyPulls() {
        var buffer = JitterBuffer()
        for i in 0..<5000 { buffer.insert(frame(i), index: UInt32(i), now: ms(i * 20)) }
        #expect(buffer.depth <= 12)
        #expect(buffer.pull() == out(5000 - buffer.target))
    }

    @Test func aMutedSideIsNotDelay() {
        var buffer = JitterBuffer()
        _ = run(&buffer, frames: 0..<200) { _ in 0 }
        for _ in 0..<500 { _ = buffer.pull() }
        // The index went on by elapsed time.
        let heard = run(&buffer, frames: 700..<900) { _ in 0 }
        #expect(buffer.target == 3 && heard.dropFirst(4).count { $0 == .empty } == 0)
        #expect(buffer.statistics.gaps == 0)
    }

    @Test func anyIndexIsHarmless() {
        var buffer = JitterBuffer()
        for index: UInt32 in [0, 1, 2, 1 << 31, .max - 1, .max] {
            buffer.insert(frame(1), index: index, now: ms(0))
            _ = buffer.pull()
        }
        for _ in 0..<30 { _ = buffer.pull() }
        // What is left waits for its target.
        #expect(buffer.depth < buffer.target)
    }

    @Test func concealment() {
        var playout = AudioPlayout()
        let loud = [Int16](repeating: 1000, count: PCM.samplesPerFrame)
        #expect(playout.pull() == PCMConcealer.silence)
        for i in 0..<5 { playout.insert(PCM.data(loud), index: UInt32(i), now: ms(i * 20)) }
        for _ in 0..<5 { #expect(playout.pull() == loud) }
        let levels = (0..<5).map { _ in playout.pull()[0] }
        #expect(levels == [700, 400, 150, 0, 0])
    }
}
