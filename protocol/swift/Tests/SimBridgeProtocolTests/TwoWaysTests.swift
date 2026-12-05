import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Two ways: messages")
struct TwoWaysMessageTests {
    @Test func thereAndBack() throws {
        let reports = [AudioReport(last: nil, received: 0, late: 0), AudioReport(last: 5, received: 2, late: 1), AudioReport(last: .max - 1, received: .max, late: .max)]
        for message in [.join(.opus, callID: "c"), .join(.pcm, callID: String(repeating: "x", count: 64)), .flow(true), .flow(false)] + reports.map(AudioMessage.report) {
            #expect(try AudioMessage(plaintext: message.encoded()) == message)
        }
        // The bytes of audio.md; Android's tests have the same.
        #expect(try AudioMessage.join(.opus, callID: "c").encoded() == Data([4, 1, 0x63]))
        #expect(try AudioMessage.flow(true).encoded() == Data([5, 1]))
        #expect(try AudioMessage(plaintext: Data([6, 0, 0, 0, 5, 0, 0, 0, 2, 0, 0, 0, 0])) == .report(.init(last: 5, received: 2, late: 0)))
        #expect(try AudioMessage(plaintext: Data([6, 255, 255, 255, 255, 0, 0, 0, 0, 0, 0, 0, 0])) == .report(.init(last: nil, received: 0, late: 0)))
    }

    @Test(arguments: ["04", "0401", "0402" + "63", "0401ff", "0401" + String(repeating: "61", count: 65), "05", "0502", "050100", "06", "06" + String(repeating: "00", count: 11), "06" + String(repeating: "00", count: 13)])
    func refused(hex: String) { #expect(throws: AudioError.self) { try AudioMessage(plaintext: Data(hex: hex)) } }

    @Test func rules() throws {
        let media = try AudioMessage.media(index: 3, frame: Data(count: 40)).encoded()
        let report = try AudioMessage.report(.init(last: 1, received: 1, late: 0)).encoded()
        let join = try AudioMessage.join(.opus, callID: "c").encoded(), start = try AudioMessage.start(.opus, callID: "c").encoded()
        var joining = AudioExchange(codec: .opus, callID: "c", joins: true)
        #expect(try joining.start() == join)
        #expect(throws: AudioError.mediaBeforeStart) { try joining.receive(media) }
        #expect(throws: AudioError.mediaBeforeStart) { try joining.receive(report) }
        #expect(throws: AudioError.wrongStart) { try joining.receive(start) }
        #expect(try joining.receive(join) == .started)
        #expect(try joining.receive(report) == .report(.init(last: 1, received: 1, late: 0)))
        #expect(try joining.receive(media) == .media(index: 3, frame: Data(count: 40)))
        #expect(throws: AudioError.wrongStart) { try joining.receive(join) }
        #expect(throws: AudioError.unknownKind) { try joining.receive(AudioMessage.flow(true).encoded()) }
        var starting = AudioExchange(codec: .opus, callID: "c")
        #expect(throws: AudioError.wrongStart) { try starting.receive(join) }
        #expect(try starting.receive(start) == .started)
    }

    @Test func fuzz() {
        var dice = Dice(5)
        for _ in 0..<20_000 {
            let length = Int.random(in: 0...20, using: &dice)
            var bytes = Data((0..<length).map { _ in UInt8.random(in: 0...255, using: &dice) })
            if !bytes.isEmpty, Bool.random(using: &dice) { bytes[0] = UInt8.random(in: 0...7, using: &dice) }
            // Whatever is understood is what was sent.
            if let message = try? AudioMessage(plaintext: bytes) { #expect((try? message.encoded()) == bytes) }
        }
    }
}

@Suite("Two ways: the jitter buffer")
struct TwoWaysBufferTests {
    private func frame(_ i: Int) -> Data { withUnsafeBytes(of: UInt32(i).bigEndian) { Data($0) } }
    private func ms(_ i: Int) -> Duration { .milliseconds(i) }

    @Test func theFirstCopyIsEnough() {
        var b = JitterBuffer()
        for i in 0..<5 {
            expect(b.insert(frame(i), index: UInt32(i), way: 0, now: ms(i * 20)))
            expect(b.insert(frame(i), index: UInt32(i), way: 1, now: ms(i * 20 + 5)))
            b.insert(frame(i), index: UInt32(i), way: 1, now: ms(i * 20 + 6))
        }
        #expect(b.depth == 5 && b.statistics.twice == 5)
        let (output, copies) = b.pullCopies()
        #expect(output == .frame(frame(0)) && copies.map(\.way) == [0, 1])
        // After its turn: not late, because it was heard.
        expect(!b.insert(frame(0), index: 0, way: 1, now: ms(200)))
        #expect(b.statistics.late == 0 && b.statistics.twice == 6)
    }

    @Test func theSlowerWayFillsAHole() {
        var b = JitterBuffer()
        for i in [0, 1, 2, 3, 4, 7] { b.insert(frame(i), index: UInt32(i), way: 0, now: ms(i * 20)) }
        _ = b.pull()
        for i in [5, 6] { expect(b.insert(frame(i), index: UInt32(i), way: 1, now: ms(150))) }
        var heard: [Int] = []
        for _ in 0..<10 { if case .frame(let data) = b.pull() { heard.append(Int(data[3])) } }
        #expect(heard == heard.sorted() && Set(heard).isSuperset(of: [5, 6, 7]))
    }

    /// The second way is `behind` frames slower; then the first one ends.
    private func handover(behind: Int, overlap: Int) -> (stretched: Int, holes: Int) {
        var b = JitterBuffer()
        func tick(_ i: Int, _ first: Bool) -> JitterBuffer.Output {
            if first { b.insert(frame(i), index: UInt32(i), way: 0, now: ms(i * 20)) }
            if i - behind >= 200 { b.insert(frame(i - behind), index: UInt32(i - behind), way: 1, now: ms(i * 20)) }
            return b.pull()
        }
        var i = 0
        while i < 200 + behind + overlap {
            _ = tick(i, true)
            i += 1
        }
        let before = b.statistics
        for _ in 0..<200 {
            _ = tick(i, false)
            i += 1
        }
        return (before.stretched, b.statistics.gaps + b.statistics.underruns - before.gaps - before.underruns)
    }

    @Test func theChangeMakesNoHole() {
        for behind in 0...9 {
            let (stretched, holes) = handover(behind: behind, overlap: 100)
            #expect(holes == 0 && stretched <= behind, "\(behind): \(stretched), \(holes)")
        }
        #expect(handover(behind: 9, overlap: 0).holes > 0, "and without it there is one")
    }

    /// A way that comes back with what is seconds old teaches nothing.
    @Test func staleCopiesAreNothing() {
        var b = JitterBuffer()
        for i in 0..<300 {
            b.insert(frame(i), index: UInt32(i), way: 0, now: ms(i * 20))
            if i > 250 { b.insert(frame(i - 250), index: UInt32(i - 250), way: 1, now: ms(i * 20)) }
            _ = b.pull()
        }
        #expect(b.target == 3 && b.statistics.stretched == 0)
    }

    @Test func fuzz() {
        for seed: UInt64 in 1...200 {
            var dice = Dice(seed)
            var b = JitterBuffer()
            var at = [0, 0]
            var last = -1, now = 0
            for _ in 0..<500 {
                now += Int.random(in: 0...40, using: &dice)
                for _ in 0..<Int.random(in: 0...3, using: &dice) {
                    let way = Int.random(in: 0...1, using: &dice)
                    at[way] += 1
                    if Int.random(in: 0..<8, using: &dice) == 0 { at[way] += Int.random(in: 0..<(Int.random(in: 0..<50, using: &dice) == 0 ? 0x7fff_0000 : 30), using: &dice) }
                    at[way] = min(at[way], Int(UInt32.max) - 1)
                    b.insert(frame(at[way]), index: UInt32(at[way]), way: way, now: ms(now))
                }
                b.isPatient = Int.random(in: 0..<10, using: &dice) == 0
                let (output, copies) = b.pullCopies()
                if case .frame(let data) = output {
                    let index = Int(data.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
                    #expect(index > last && copies.count <= 2 && copies.allSatisfy { $0.frame == data })
                    last = index
                }
                #expect(b.depth <= JitterBuffer.patientTarget + 1 && b.target <= JitterBuffer.patientTarget)
            }
        }
    }

    /// Both codecs at once, a change each second, and noise in between: nothing stops, and the sound is the tone.
    @Test func playoutWithTwoCodecs() {
        let tone = (0..<PCM.samplesPerFrame).map { Int16(8000 * sin(Double($0) * 2 * .pi * 400 / 16_000)) }
        let opus = AudioPacker(codec: .opus)
        var playout = AudioPlayout(codec: .pcm, way: 0)
        playout.add(way: 1, codec: .opus)
        var quiet = 0, jumps = 0
        var before: Int16 = 0
        for i in 0..<500 {
            let packet = opus.pack(.init(index: UInt32(i), samples: tone))!.dropFirst(5)
            if i < 100 || (i / 50) % 2 == 0 || i % 50 < 10 { playout.insert(PCM.data(tone), index: UInt32(i), way: 0, now: ms(i * 20)) }
            if i >= 20, (i / 50) % 2 == 1 || i % 50 < 10 { playout.insert(Data(packet), index: UInt32(i), way: 1, now: ms(i * 20)) }
            let samples = playout.pull()
            #expect(samples.count == PCM.samplesPerFrame)
            guard i > 20 else { continue }
            if samples.map({ abs(Int($0)) }).max()! < 4000 { quiet += 1 }
            for sample in samples {
                // A 400 Hz tone of this size moves by at most 1257 from one sample to the next.
                if abs(Int(sample) - Int(before)) > 4500 { jumps += 1 }
                before = sample
            }
        }
        #expect(quiet == 0 && jumps == 0 && playout.undecodable == 0)
        #expect(playout.statistics.gaps == 0 && playout.statistics.underruns == 0)
        playout.insert(Data([1, 2, 3]), index: 600, way: 1, now: ms(12_000))
        for _ in 0..<10 { _ = playout.pull() }
    }
}

@Suite("Two ways: what is measured")
struct WayMeterTests {
    private func s(_ value: Double) -> Duration { .milliseconds(value * 1000) }

    @Test func nothingKnownIsNothingAgainstIt() {
        var meter = WayMeter(kind: .tcp)
        let sample = meter.sample(speaks: false, now: .zero)
        #expect(sample.score == 100 && sample.predicted == 100 && sample.level == .strong && !sample.isReady)
    }

    @Test func pings() {
        var meter = WayMeter(kind: .tcp)
        meter.pinged(.milliseconds(20), now: s(1))
        expect(meter.sample(speaks: false, now: s(1)).score == 100)
        meter.pinged(.milliseconds(900), now: s(2))
        expect(meter.sample(speaks: false, now: s(2)).roundTrip == .milliseconds(460))
        meter.pinged(nil, now: s(3))
        meter.pinged(nil, now: s(4))
        expect(meter.sample(speaks: false, now: s(4)).level <= .weak)
        meter.forget()
        expect(meter.sample(speaks: false, now: s(4)).score == 100)
    }

    @Test func signalOfBluetooth() {
        var meter = WayMeter(kind: .ble)
        for value in [127, 0, 20] { meter.signal(value, now: .zero) }
        expect(meter.sample(speaks: false, now: .zero).signal == nil)
        meter.signal(-60, now: .zero)
        expect(meter.sample(speaks: false, now: .zero).score == 100)
        // Walking away: what will be in two seconds is seen before it is.
        var expected = 100.0
        for i in 0..<12 {
            meter.signal(-70 - i * 2, now: s(Double(i)))
            for step in 0..<5 { expected = meter.sample(speaks: false, now: s(Double(i) + Double(step) * 0.2)).predicted }
        }
        let sample = meter.sample(speaks: false, now: s(11.8))
        #expect(sample.predicted < sample.score && expected < 100 && sample.signal! < -85)
    }

    @Test func soundThatComesEvenlyIsReady() {
        var meter = WayMeter(kind: .tcp)
        meter.arrived(index: 0, inTime: true, now: .zero)
        #expect(meter.silence(s(1)) == nil)
        meter.flows(true, now: .zero)
        for i in 0..<40 {
            // Three at once, as the test phone sends.
            if i % 3 == 2 { for k in (i - 2)...i { meter.arrived(index: UInt32(k), inTime: true, now: .milliseconds(i * 20)) } }
        }
        let sample = meter.sample(speaks: true, now: .milliseconds(800))
        #expect(sample.isReady && sample.score == 100 && sample.jitter! <= .milliseconds(60))
        let later = meter.sample(speaks: true, now: .milliseconds(1300))
        #expect(later.silence! > .milliseconds(400) && later.score < 45)
        expect(meter.sample(speaks: false, now: .milliseconds(1300)).silence == nil, "a phone that says nothing")
        meter.flows(false, now: s(2))
        meter.arrived(index: 900, inTime: true, now: s(3))
        expect(meter.sample(speaks: true, now: s(3)).score == 100 && meter.sample(speaks: true, now: s(3)).jitter == nil)
    }

    @Test func thePhonesReportCounts() {
        var meter = WayMeter(kind: .ble)
        meter.flows(true, now: .zero)
        func come(_ from: Int, _ to: Int) { for i in from..<to { meter.arrived(index: UInt32(i), inTime: true, now: .milliseconds(i * 20)) } }
        come(0, 30)
        meter.sending(waiting: .zero, dropped: 0, sent: true, now: .zero)
        expect(!meter.sample(speaks: true, now: .milliseconds(600)).isReady, "it has not said anything")
        meter.reported(.init(last: 20, received: 20, late: 6), index: 30, now: .milliseconds(600))
        expect(!meter.sample(speaks: true, now: .milliseconds(620)).isReady, "too late there")
        come(30, 55)
        meter.reported(.init(last: 50, received: 50, late: 6), index: 55, now: .milliseconds(1100))
        let sample = meter.sample(speaks: true, now: .milliseconds(1120))
        #expect(sample.isReady && sample.lag == .milliseconds(100))
        meter.reported(.init(last: 52, received: 52, late: 6), index: 90, now: .milliseconds(1800))
        expect(meter.sample(speaks: true, now: .milliseconds(1800)).score < 50, "it is far behind")
        // The counters wrap around.
        meter.reported(.init(last: 60, received: 1, late: .max), index: 61, now: .milliseconds(1900))
        meter.reported(.init(last: 70, received: 9, late: 1), index: 71, now: .milliseconds(2300))
        expect(meter.sample(speaks: true, now: .milliseconds(2300)).late >= 2)
    }

    @Test func whatPilesUpCountsAtOnce() {
        var meter = WayMeter(kind: .tcp)
        meter.flows(true, now: .zero)
        meter.sending(waiting: .zero, unacknowledged: .milliseconds(60), dropped: 0, sent: true, now: .zero)
        expect(meter.sample(speaks: false, now: .zero).score == 100)
        meter.sending(waiting: .zero, unacknowledged: .milliseconds(200), dropped: 0, sent: true, now: .zero)
        expect(meter.sample(speaks: false, now: .zero).score < 75)
        meter.sending(waiting: .milliseconds(300), unacknowledged: .milliseconds(200), dropped: 12, sent: true, now: .zero)
        expect(meter.sample(speaks: false, now: .zero).level == .bad)
    }

    @Test func breaksAreRememberedForTenMinutes() {
        var meter = WayMeter(kind: .tcp)
        for i in 0..<5 { meter.broke(now: s(Double(i))) }
        expect(meter.sample(speaks: false, now: s(10)).breaks == 5)
        expect(meter.sample(speaks: false, now: s(700)).score == 100)
    }
}

/// For values that a mutating function returns.
private func expect(_ isTrue: Bool, _ comment: Comment? = nil, _ location: SourceLocation = #_sourceLocation) {
    #expect(isTrue, comment, sourceLocation: location)
}

@Suite("Two ways: the choice")
struct WayChooserTests {
    private func sample(_ score: Double, ready: Bool = false, flowing: Bool = false, silence: Duration? = nil) -> WaySample {
        var sample = WaySample()
        sample.score = score
        sample.predicted = score
        sample.isReady = ready
        sample.isFlowing = flowing
        sample.silence = silence
        return sample
    }

    private func ways(_ tcp: WaySample?, _ ble: WaySample?) -> [TransportKind: WayChooser.Way] {
        [.tcp: .init(sample: tcp ?? WaySample(), isOpen: tcp != nil, isPossible: tcp != nil), .ble: .init(sample: ble ?? WaySample(), isOpen: ble != nil, isPossible: ble != nil)]
    }

    private func ms(_ value: Int) -> Duration { .milliseconds(value) }

    @Test func theSecondConnectionIsOpenedALittleLater() {
        var chooser = WayChooser(primary: .tcp, now: .zero)
        let alone: [TransportKind: WayChooser.Way] = [.tcp: .init(sample: sample(100), isOpen: true, isPossible: true), .ble: .init(sample: sample(100), isOpen: false, isPossible: true)]
        expect(chooser.decide(alone, now: ms(500)).opens == nil)
        expect(chooser.decide(alone, now: ms(2000)).opens == .ble)
        expect(chooser.decide(alone, now: ms(2050)).opens == nil)
        // Refused: later, and later still.
        chooser.opened(false)
        expect(chooser.decide(alone, now: ms(8000)).opens == nil)
        expect(chooser.decide(alone, now: ms(12_100)).opens == .ble)
        // Saving power: only when it is needed.
        var saving = WayChooser(primary: .tcp, now: .zero)
        saving.isSaving = true
        expect(saving.decide(alone, now: ms(9000)).opens == nil)
        var weak = alone
        weak[.tcp]!.sample = sample(50)
        expect(saving.decide(weak, now: ms(9050)).opens == .ble)
    }

    @Test func aStallBringsHelpAtOnceAndAChangeOnlyWhenItLasts() {
        var chooser = WayChooser(primary: .tcp, now: .zero)
        expect(chooser.decide(ways(sample(100, flowing: true), sample(100)), now: ms(5000)).flowing == [.tcp])
        let stalled = sample(60, flowing: true, silence: ms(170))
        expect(chooser.decide(ways(stalled, sample(100)), now: ms(5050)).flowing == [.tcp, .ble])
        // Over at once: no change, and help ends after a while.
        for t in stride(from: 5100, through: 7050, by: 50) {
            let decision = chooser.decide(ways(sample(100, flowing: true), sample(100, ready: true, flowing: true)), now: ms(t))
            #expect(decision.primary == .tcp && decision.moved == nil && decision.flowing.count == 2, "\(t)")
        }
        expect(chooser.decide(ways(sample(100, flowing: true), sample(100, ready: true, flowing: true)), now: ms(7150)).flowing == [.tcp])
        // It lasts.
        var moved: [Int] = []
        for t in stride(from: 8000, through: 9000, by: 50) {
            let silent = sample(10, flowing: true, silence: ms(t - 7800))
            if let reason = chooser.decide(ways(silent, sample(95, ready: t > 8300, flowing: true)), now: ms(t)).moved {
                moved.append(t)
                #expect(reason == .otherStalled && chooser.primary == .ble)
            }
        }
        #expect(moved == [8400])
    }

    @Test func notBeforeTheOtherHasShownThatItCan() {
        var chooser = WayChooser(primary: .tcp, now: .zero)
        for t in stride(from: 0, through: 5000, by: 50) {
            let decision = chooser.decide(ways(sample(5, flowing: true, silence: ms(900)), sample(90, ready: false, flowing: true)), now: ms(t))
            #expect(decision.primary == .tcp && decision.flowing.count == 2)
        }
        expect(chooser.decide(ways(nil, sample(90)), now: ms(5050)).moved == .otherLost, "but when it is gone there is no choice")
        expect(chooser.decide(ways(nil, sample(90)), now: ms(5100)).flowing == [.ble])
    }

    @Test func returnsWhenItWasStrongForLongAndLongerAfterAMistake() {
        var chooser = WayChooser(primary: .tcp, now: .zero)
        _ = chooser.decide(ways(nil, sample(90)), now: ms(0))
        #expect(chooser.primary == .ble)
        func returns(from begin: Int, limit: Int) -> Int? {
            var flows = false
            for t in stride(from: begin, through: begin + limit, by: 50) {
                let decision = chooser.decide(ways(sample(95, ready: flows, flowing: flows), sample(90, ready: true, flowing: true)), now: ms(t))
                if decision.moved == .better { return t - begin }
                flows = decision.flowing.contains(.tcp)
            }
            return nil
        }
        var times: [Int] = []
        var t = 100
        for _ in 0..<5 {
            let took = returns(from: t, limit: 200_000)
            times.append(took ?? -1)
            t += (took ?? 0) + 1000
            // It breaks again soon after.
            _ = chooser.decide(ways(nil, sample(90)), now: ms(t))
            t += 50
        }
        #expect(times.allSatisfy { $0 > 0 } && times[0] < 14_000 && times[1] > times[0] && times.last! >= 70_000, "\(times)")
    }

    @Test func saysWhenBothAreBad() {
        var chooser = WayChooser(primary: .tcp, now: .zero)
        var weak = false
        for t in stride(from: 0, through: 4000, by: 50) {
            let decision = chooser.decide(ways(sample(25, flowing: true, silence: ms(300)), sample(28, ready: true, flowing: true)), now: ms(t))
            weak = decision.isWeak
            if weak { #expect(decision.flowing == [.tcp, .ble], "both carry") }
        }
        #expect(weak && chooser.primary == .tcp, "not worth a change")
        for t in stride(from: 4050, through: 9000, by: 50) {
            weak = chooser.decide(ways(sample(25, flowing: true, silence: ms(300)), sample(90, ready: true, flowing: true)), now: ms(t)).isWeak
        }
        #expect(!weak && chooser.primary == .ble)
    }

    /// Whatever is seen: the sound is always somewhere, on a way that is open if there is one, and never moves more than it may.
    @Test func fuzz() {
        for seed: UInt64 in 1...100 {
            var dice = Dice(seed)
            var chooser = WayChooser(primary: Bool.random(using: &dice) ? .tcp : .ble, now: .zero)
            var moves: [(Int, WayReason)] = []
            var tcp = true, ble = true
            for t in stride(from: 0, through: 60_000, by: 50) {
                if Int.random(in: 0..<200, using: &dice) == 0 { tcp.toggle() }
                if Int.random(in: 0..<200, using: &dice) == 0 { ble.toggle() }
                func any() -> WaySample {
                    var value = sample(Double.random(in: 0...100, using: &dice), ready: Bool.random(using: &dice), flowing: Bool.random(using: &dice))
                    if Bool.random(using: &dice) { value.silence = ms(Int.random(in: 0...400, using: &dice)) }
                    return value
                }
                let input = ways(tcp ? any() : nil, ble ? any() : nil)
                let decision = chooser.decide(input, now: ms(t))
                #expect(decision.flowing.contains(decision.primary))
                if tcp || ble { #expect(input[decision.primary]!.isOpen) }
                if let reason = decision.moved { moves.append((t, reason)) }
            }
            let forced: Set<WayReason> = [.otherLost, .otherStalled, .bothWeak]
            for (a, b) in zip(moves, moves.dropFirst()) where !forced.contains(b.1) { #expect(b.0 - a.0 >= 3000, "\(seed) \(a) \(b)") }
        }
    }
}
