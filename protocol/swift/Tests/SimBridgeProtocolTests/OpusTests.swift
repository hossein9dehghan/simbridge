import CryptoKit
import Foundation
import Testing
@testable import SimBridgeProtocol

/// Repeatable random numbers.
struct Dice: RandomNumberGenerator {
    private var state: UInt64
    init(_ seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9e37_79b9_7f4a_7c15
        var z = state
        z = (z ^ (z >> 30)) &* 0xbf58_476d_1ce4_e5b9
        z = (z ^ (z >> 27)) &* 0x94d0_49bb_1331_11eb
        return z ^ (z >> 31)
    }
    mutating func bytes(_ count: Int) -> Data { Data((0..<count).map { _ in UInt8.random(in: 0...255, using: &self) }) }
}

/// Something like a voice: a fundamental that glides, harmonics through slow resonances, syllables, pauses and breath. Integer
/// input that is the same everywhere, because the encoder's output is compared byte for byte.
enum Voice {
    static func frames(_ count: Int) -> [[Int16]] {
        var dice = Dice(7)
        var phase = 0.0
        var low = 0.0
        return (0..<count).map { frame in
            (0..<PCM.samplesPerFrame).map { i in
                let t = Double(frame * PCM.samplesPerFrame + i) / 16_000
                let syllable = max(0, sin(2 * .pi * 2.3 * t)) * (Int(t * 0.8) % 4 == 3 ? 0 : 1)
                phase += 2 * .pi * (120 + 25 * sin(2 * .pi * 0.7 * t)) / 16_000
                var value = 0.0
                for harmonic in 1...24 {
                    let f = Double(harmonic) * 120
                    let formants = exp(-pow((f - 550 - 150 * sin(3 * t)) / 220, 2)) + 0.6 * exp(-pow((f - 1500 - 300 * sin(5 * t)) / 260, 2))
                    value += sin(Double(harmonic) * phase) * formants
                }
                low = 0.7 * low + 0.3 * Double.random(in: -1...1, using: &dice)
                return Int16(max(-32_000, min(32_000, 5000 * value * syllable + 250 * low)))
            }
        }
    }

    /// Signal to error in dB, after the codec's delay, over `range` of the frames.
    static func quality(_ original: [[Int16]], _ decoded: [[Int16]], _ range: Range<Int>, delay: Int) -> Double {
        let a = original.flatMap { $0 }, b = decoded.flatMap { $0 }
        var signal = 0.0, error = 0.0
        for i in range.lowerBound * 320..<min(range.upperBound * 320, b.count - delay) {
            let x = Double(a[i]), y = Double(b[i + delay])
            signal += x * x
            error += (x - y) * (x - y)
        }
        return 10 * log10(max(signal, 1) / max(error, 1))
    }
}

private func energy(_ samples: [Int16]) -> Double { (samples.reduce(0.0) { $0 + Double($1) * Double($1) } / Double(samples.count)).squareRoot() }

@Suite("Opus", .timeLimit(.minutes(2)))
struct OpusTests {
    private let voice = Voice.frames(250)

    private func packets(_ frames: [[Int16]]) -> [Data] {
        let encoder = OpusEncoder()
        return frames.map { encoder.encode($0)! }
    }

    @Test func settings() throws {
        #expect(Opus.version.contains("1.6.1") && Opus.version.contains("fixed"))
        let encoder = OpusEncoder()
        #expect(encoder.lookahead == .microseconds(6500))
        let sizes = packets(voice).map(\.count)
        // 24 kbit/s are 60 bytes; constrained VBR stays near it.
        let mean = Double(sizes.reduce(0, +)) / Double(sizes.count)
        print("OPUS mean=\(mean) min=\(sizes.min()!) max=\(sizes.max()!)")
        #expect((40...64).contains(mean) && sizes.max()! <= 130 && sizes.min()! > 2)
        // TOC: SILK or hybrid wideband, 20 ms, mono, one frame.
        for packet in packets(voice) {
            #expect(sb(packet) == 320 && packet[0] & 0b100 == 0 && packet[0] & 0b11 == 0 && packet[0] >> 3 == 9)
        }
        #expect(encoder.encode([1, 2, 3]) == nil && encoder.encode([]) == nil)
    }

    private func sb(_ packet: Data) -> Int { OpusDecoder().decode(packet)?.count ?? -1 }

    @Test func soundsLikeTheOriginal() {
        let decoder = OpusDecoder()
        let decoded = packets(voice).map { decoder.decode($0)! }
        let best = (0...400).map { (Voice.quality(voice, decoded, 20..<240, delay: $0), $0) }.max { $0.0 < $1.0 }!
        print("OPUS quality \(best.0) dB at a delay of \(best.1) samples")
        #expect(best.0 > 9 && (80...240).contains(best.1))
    }

    /// Fixed-point, so every device makes the same bytes. A change of libopus or of its settings shows here.
    @Test func sameBytesEverywhere() {
        // Only integers: the input too must not depend on this machine's mathematics.
        var dice = Dice(1)
        var level = 0
        let input: [[Int16]] = (0..<100).map { frame in
            (0..<320).map { i in
                level += Int.random(in: -900...900, using: &dice) - level / 8
                let square = (frame * 320 + i) / 64 % 2 == 0 ? 3000 : -3000
                return Int16(clamping: level + (frame % 20 < 12 ? square : 0))
            }
        }
        let packets = packets(input)
        let decoder = OpusDecoder()
        var heard: [Int16] = []
        for (n, packet) in packets.enumerated() { heard += n % 9 == 8 ? decoder.conceal() : decoder.decode(packet)! }
        func digest(_ data: Data) -> String { Data(SHA256.hash(data: data)).prefix(8).map { String(format: "%02x", $0) }.joined() }
        let encoded = digest(packets.reduce(Data()) { $0 + Data([UInt8($1.count)]) + $1 })
        #expect(encoded == "c7b5c4a18e7e4eb0")
        #expect(digest(PCM.data(heard)) == "7dec386b2be61f5c")
    }

    @Test func missingFramesAreConcealed() {
        let decoder = OpusDecoder()
        #expect(decoder.conceal() == PCMConcealer.silence, "nothing was said yet")
        let packets = packets(voice)
        // In the middle of a syllable.
        let start = (60..<200).max { energy(voice[$0]) < energy(voice[$1]) }!
        for packet in packets[..<start] { _ = decoder.decode(packet) }
        let before = energy(voice[start])
        let concealed = (0..<14).map { _ in energy(decoder.conceal()) }
        print("OPUS PLC before=\(Int(before)) then \(concealed.map { Int($0) })")
        // It goes on, gets quieter, and is silent in the end.
        #expect(concealed[0] > before * 0.3 && concealed[4] < concealed[0])
        #expect(concealed[OpusDecoder.longestConcealment...].allSatisfy { $0 == 0 })
        #expect(concealed[OpusDecoder.longestConcealment - 1] < 0.05 * concealed[0], "no click when it ends")
        // And back.
        let after = packets[start..<start + 20].map { decoder.decode($0)! }
        #expect(energy(after[10]) > 0.3 * energy(voice[start + 10]))
    }

    /// After a long pause the encoder starts anew, like the decoder that has nothing left.
    @Test func afterAMute() {
        func run(_ reset: Bool) -> Double {
            let encoder = OpusEncoder(), decoder = OpusDecoder()
            // Ends and begins again inside a voiced part.
            for frame in voice[0..<30] { _ = decoder.decode(encoder.encode(frame)!) }
            for _ in 0..<OpusDecoder.longestConcealment { _ = decoder.conceal() }
            if reset { encoder.reset() }
            let heard = voice[105..<115].map { decoder.decode(encoder.encode($0)!)! }
            return Voice.quality(Array(voice[105..<115]), heard, 0..<10, delay: 104)
        }
        print("OPUS after a mute: reset \(run(true)) dB, without \(run(false)) dB")
        let packer = AudioPacker(codec: .opus), other = AudioPacker(codec: .opus)
        for i in 0..<30 {
            _ = packer.pack(.init(index: UInt32(i), samples: voice[i]))
            _ = other.pack(.init(index: UInt32(i), samples: voice[i]))
        }
        let fresh = OpusEncoder().encode(voice[40])!
        #expect(packer.pack(.init(index: 100, samples: voice[40])) == (try? AudioMessage.media(index: 100, frame: fresh).encoded()))
        #expect(other.pack(.init(index: 35, samples: voice[40])) != (try? AudioMessage.media(index: 35, frame: fresh).encoded()))
    }

    @Test func differentLengthsAreRefused() {
        let decoder = OpusDecoder()
        let good = packets(voice)[0]
        #expect(decoder.decode(Data()) == nil)
        #expect(decoder.decode(Data(count: 1276)) == nil)
        // 10, 40 and 60 ms, two frames of 20 ms, and no frame at all.
        for toc: UInt8 in [0b01000_000, 0b01010_000, 0b01011_000, 0b01001_001] { #expect(decoder.decode(Data([toc]) + good.dropFirst()) == nil) }
        #expect(decoder.decode(Data([0b01001_011])) == nil && decoder.decode(Data([0b01001_011, 0])) == nil)
        // Two frames of 10 ms are 20 ms. Stereo and other bandwidths become 16 kHz mono.
        #expect(decoder.decode(Data([0b01000_001]) + good.dropFirst().dropLast((good.count - 1) % 2)) != nil)
        #expect(decoder.decode(Data([0b01001_100]) + good.dropFirst()) != nil)
        #expect(decoder.decode(Data([0b11111_000]) + good.dropFirst()) != nil)
        // DTX: nothing to say.
        #expect(decoder.decode(Data([0b01001_000])) != nil)
        // Still works.
        #expect(decoder.decode(good) != nil)
    }

    /// Whatever arrives, the decoder gives 20 ms or refuses, and a good stream is heard again afterwards. Run with
    /// SIMBRIDGE_FUZZ=<rounds> and --sanitize=address or undefined for more.
    @Test func hostilePackets() {
        let rounds = ProcessInfo.processInfo.environment["SIMBRIDGE_FUZZ"].flatMap(Int.init) ?? 4000
        var dice = Dice(UInt64(rounds))
        let good = packets(voice)
        let decoder = OpusDecoder()
        var refused = 0, decoded = 0
        for round in 0..<rounds {
            var packet: Data
            switch round % 6 {
            case 0: packet = dice.bytes(Int.random(in: 0...80, using: &dice))
            case 1: packet = dice.bytes(Int.random(in: 0...1400, using: &dice))
            case 2:
                // A few bits of a real one.
                packet = good.randomElement(using: &dice)!
                for _ in 0..<Int.random(in: 1...8, using: &dice) { packet[Int.random(in: 0..<packet.count, using: &dice)] ^= 1 << UInt8.random(in: 0...7, using: &dice) }
            case 3:
                packet = good.randomElement(using: &dice)!
                packet = Data(packet.prefix(Int.random(in: 1...packet.count, using: &dice)))
            case 4:
                // Every configuration with any contents, so that all decoders and the changes between them are reached.
                packet = Data([UInt8(round / 6 % 256)]) + dice.bytes(Int.random(in: 0...300, using: &dice))
            default:
                // Code 3: frame counts, padding and extensions.
                packet = Data([UInt8(round / 6 % 64) << 2 | 3, UInt8.random(in: 0...255, using: &dice)]) + dice.bytes(Int.random(in: 0...200, using: &dice))
            }
            // Also from a slice.
            let given = round % 2 == 0 ? packet : (Data([1, 2, 3]) + packet).dropFirst(3)
            if let samples = decoder.decode(given) {
                decoded += 1
                if samples.count != PCM.samplesPerFrame { Issue.record("\(samples.count) samples") }
            } else {
                refused += 1
            }
            if round % 11 == 0, decoder.conceal().count != PCM.samplesPerFrame { Issue.record("conceal") }
        }
        print("OPUS FUZZ decoded=\(decoded) refused=\(refused)")
        #expect(decoded > rounds / 10 && refused > rounds / 10)
        let heard = good.map { decoder.decode($0)! }
        #expect(Voice.quality(voice, heard, 60..<240, delay: 104) > 12)
    }

    /// The same through the jitter buffer: what is no packet is concealed and counted.
    @Test func hostileMedia() {
        var dice = Dice(3)
        var playout = AudioPlayout(codec: .opus)
        let good = packets(voice)
        for i in 0..<2000 {
            playout.insert(i % 3 == 0 ? dice.bytes(Int.random(in: 1...1275, using: &dice)) : good[i % good.count], index: UInt32(i), now: .milliseconds(i * 20))
            #expect(playout.pull().count == PCM.samplesPerFrame)
        }
        #expect(playout.undecodable > 300)
    }

    /// Any samples: also clipping, silence and noise at full scale.
    @Test func anySound() {
        let encoder = OpusEncoder(), decoder = OpusDecoder()
        var dice = Dice(9)
        for round in 0..<600 {
            let frame: [Int16] = (0..<320).map { i in
                switch round / 20 % 6 {
                case 0: 0
                case 1: .max
                case 2: i % 2 == 0 ? .max : .min
                case 3: .random(in: .min ... .max, using: &dice)
                case 4: i == 0 ? .min : 0
                default: Int16.random(in: -1...1, using: &dice)
                }
            }
            let packet = encoder.encode(frame)
            #expect(packet.map { AudioCodec.opus.frameLength.contains($0.count) } == true)
            #expect(packet.flatMap { decoder.decode($0) } != nil)
        }
    }

    /// The stack of the threads that use it is 512 kB; and the time.
    @Test func costs() {
        final class Result: @unchecked Sendable { var encode = 0.0; var decode = 0.0; var plc = 0.0 }
        let result = Result(), done = DispatchSemaphore(value: 0), voice = voice
        let thread = Thread {
            let encoder = OpusEncoder(), decoder = OpusDecoder()
            let clock = ContinuousClock()
            var packets: [Data] = []
            let encode = clock.measure { packets = voice.map { encoder.encode($0)! } }
            let decode = clock.measure { for packet in packets { _ = decoder.decode(packet) } }
            result.encode = encode / .microseconds(voice.count)
            result.decode = decode / .microseconds(voice.count)
            let plc = clock.measure { for _ in 0..<10 { _ = decoder.conceal() } }
            result.plc = plc / .microseconds(10)
            done.signal()
        }
        thread.stackSize = 160 * 1024
        thread.start()
        done.wait()
        print("OPUS COST us per frame: encode \(Int(result.encode)) decode \(Int(result.decode)) conceal \(Int(result.plc))")
        // Debug, on a loaded machine: far below 20 ms all the same.
        #expect(result.encode < 10_000 && result.decode < 5_000)
    }
}
