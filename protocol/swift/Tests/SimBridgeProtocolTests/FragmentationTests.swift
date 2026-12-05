import Foundation
import Testing
@testable import SimBridgeProtocol

private func message(_ length: Int) -> Data { Data((0..<length).map { UInt8(truncatingIfNeeded: $0) }) }

private func reassemble(_ fragments: [Data], limit: Int = TransportLimits.maxMessage, firstSequence: UInt8 = 0) throws -> [Data] {
    var reassembler = Reassembler(maxMessageLength: limit, firstSequence: firstSequence)
    return try fragments.compactMap { try reassembler.append($0) }
}

@Suite("Fragmentation", .timeLimit(.minutes(2)))
struct FragmentationTests {
    // FIRST|LAST, seq 0, total 3
    private static let single = Data([0xc0, 0, 0, 0, 3, 1, 2, 3])

    @Test func layout() throws {
        var fragmenter = try Fragmenter(limit: 20)
        let fragments = try fragmenter.fragments(of: message(40))
        #expect(fragments.map(\.count) == [20, 20, 7])
        #expect(fragments[0] == Data([0x80, 0, 0, 0, 40]) + message(40).prefix(15))
        #expect(fragments[1] == Data([0x01]) + message(40)[15..<34])
        #expect(fragments[2] == Data([0x42]) + message(40)[34..<40])
        #expect(try fragmenter.fragments(of: Data([9])) == [Data([0xc3, 0, 0, 0, 1, 9])])
    }

    @Test func exactFitHasNoEmptyLastFragment() throws {
        var fragmenter = try Fragmenter(limit: 20)
        #expect(try fragmenter.fragments(of: message(15)).map(\.count) == [20])
        #expect(try fragmenter.fragments(of: message(16)).map(\.count) == [20, 2])
        #expect(try fragmenter.fragments(of: message(15 + 19)).map(\.count) == [20, 20])
    }

    @Test func sequenceRunsAcrossMessagesAndWraps() throws {
        var fragmenter = try Fragmenter(limit: 20)
        var sequence: [UInt8] = []
        for _ in 0..<10 { sequence += try fragmenter.fragments(of: message(165)).map { $0[0] & 0x3f } }
        #expect(sequence == (0..<sequence.count).map { UInt8($0 % 64) })
        #expect(sequence.count > 64)
    }

    @Test(arguments: [0, 1, 19]) func limitBelow20(limit: Int) {
        #expect(throws: SimBridgeError.invalidArgument) { try Fragmenter(limit: limit) }
    }

    @Test func messageLengthBounds() throws {
        var fragmenter = try Fragmenter(limit: 512)
        #expect(throws: TransportError.badMessageLength) { try fragmenter.fragments(of: Data()) }
        #expect(throws: TransportError.badMessageLength) { try fragmenter.fragments(of: Data(count: (1 << 16) + 1)) }
        // Nothing was consumed by the refused messages.
        let largest = message(1 << 16)
        let fragments = try fragmenter.fragments(of: largest)
        #expect(fragments[0][0] & 0x3f == 0)
        #expect(try reassemble(fragments) == [largest])
    }

    // MARK: every rejection rule

    @Test func wrongSequence() throws {
        for header: UInt8 in [0xc1, 0xff, 0xc2] {
            #expect(throws: TransportError.wrongSequence) { try reassemble([Data([header]) + Self.single.dropFirst()]) }
        }
        // Repeated and skipped inside a message.
        let fragments = [Data([0x80, 0, 0, 0, 3, 1]), Data([0x01, 2]), Data([0x42, 3])]
        #expect(try reassemble(fragments) == [Data([1, 2, 3])])
        #expect(throws: TransportError.wrongSequence) { try reassemble([fragments[0], fragments[1], fragments[1]]) }
        #expect(throws: TransportError.wrongSequence) { try reassemble([fragments[0], fragments[2]]) }
        // The next message must not restart at 0.
        #expect(throws: TransportError.wrongSequence) { try reassemble([Self.single, Self.single]) }
    }

    @Test func firstInsideMessage() {
        #expect(throws: TransportError.unexpectedFirst) {
            try reassemble([Data([0x80, 0, 0, 0, 3, 1]), Data([0xc1, 0, 0, 0, 3, 1, 2, 3])])
        }
    }

    @Test func continuationWithoutFirst() {
        #expect(throws: TransportError.missingFirst) { try reassemble([Data([0x00, 1])]) }
        #expect(throws: TransportError.missingFirst) { try reassemble([Data([0x40, 1])]) }
        #expect(throws: TransportError.missingFirst) { try reassemble([Self.single, Data([0x41, 1])]) }
    }

    @Test func emptyPayload() {
        #expect(throws: TransportError.emptyPayload) { try reassemble([Data([0x80, 0, 0, 0, 3])]) }
        #expect(throws: TransportError.emptyPayload) { try reassemble([Data([0x80, 0, 0, 0, 3, 1]), Data([0x01])]) }
        #expect(throws: TransportError.emptyPayload) { try reassemble([Data([0x80, 0, 0, 0, 3, 1]), Data([0x41])]) }
    }

    @Test func totalLengthZeroOrAboveLimit() throws {
        #expect(throws: TransportError.badTotalLength) { try reassemble([Data([0xc0, 0, 0, 0, 0, 1])]) }
        #expect(throws: TransportError.badTotalLength) { try reassemble([Data([0x80, 0xff, 0xff, 0xff, 0xff, 1])]) }
        #expect(throws: TransportError.badTotalLength) { try reassemble([Data([0x80, 0, 0, 4, 1, 1])], limit: 1024) }
        #expect(try reassemble([Data([0x80, 0, 0, 4, 0, 1])], limit: 1024) == [])
        #expect(throws: TransportError.badTotalLength) { try reassemble([Data([0x80, 0, 0x10, 0, 1, 1])]) }
        #expect(try reassemble([Data([0x80, 0, 0x10, 0, 0, 1])]) == [])
    }

    @Test func moreBytesThanTotal() {
        #expect(throws: TransportError.tooManyBytes) { try reassemble([Data([0xc0, 0, 0, 0, 2, 1, 2, 3])]) }
        #expect(throws: TransportError.tooManyBytes) { try reassemble([Data([0x80, 0, 0, 0, 2, 1, 2, 3])]) }
        #expect(throws: TransportError.tooManyBytes) { try reassemble([Data([0x80, 0, 0, 0, 3, 1, 2]), Data([0x41, 3, 4])]) }
    }

    @Test func lastMustMatchTotal() {
        // LAST too early.
        #expect(throws: TransportError.badLast) { try reassemble([Data([0xc0, 0, 0, 0, 4, 1, 2, 3])]) }
        #expect(throws: TransportError.badLast) { try reassemble([Data([0x80, 0, 0, 0, 4, 1]), Data([0x41, 2])]) }
        // LAST missing.
        #expect(throws: TransportError.badLast) { try reassemble([Data([0x80, 0, 0, 0, 3, 1, 2, 3])]) }
        #expect(throws: TransportError.badLast) { try reassemble([Data([0x80, 0, 0, 0, 2, 1]), Data([0x01, 2])]) }
    }

    @Test func tooShort() {
        #expect(throws: TransportError.malformedFragment) { try reassemble([Data()]) }
        for length in 1..<5 {
            #expect(throws: TransportError.malformedFragment) { try reassemble([Self.single.prefix(length)]) }
        }
    }

    @Test func staysClosedAfterAnError() throws {
        var reassembler = Reassembler()
        #expect(throws: TransportError.missingFirst) { try reassembler.append(Data([0x00, 1])) }
        #expect(throws: TransportError.closed) { try reassembler.append(Data([0xc1, 0, 0, 0, 1, 1])) }
    }

    @Test func acceptsSlices() throws {
        let padded = Data([0xee, 0xee]) + Self.single
        #expect(try reassemble([padded.dropFirst(2)]) == [Data([1, 2, 3])])
    }

    // MARK: fuzzing (seeded, so failures reproduce)

    @Test func roundTripFuzz() throws {
        var random = SeededRandom(seed: 1)
        for _ in 0..<300 {
            let limit = Int.random(in: 20...512, using: &random)
            let start = UInt8.random(in: 0..<64, using: &random)
            var fragmenter = try Fragmenter(limit: limit, firstSequence: start)
            var reassembler = Reassembler(maxMessageLength: TransportLimits.maxMessage, firstSequence: start)
            for _ in 0..<4 {
                let original = random.data(Int.random(in: 1...6000, using: &random))
                let fragments = try fragmenter.fragments(of: original)
                #expect(fragments.dropLast().allSatisfy { $0.count == limit })
                #expect(fragments.allSatisfy { $0.count <= limit })
                var result: Data?
                for (index, fragment) in fragments.enumerated() {
                    result = try reassembler.append(fragment)
                    #expect((result != nil) == (index == fragments.count - 1))
                }
                #expect(result == original)
            }
        }
    }

    /// Any structural damage is rejected or leaves the message incomplete; never a wrong message.
    @Test func structuralMutationFuzz() throws {
        var random = SeededRandom(seed: 2)
        var rejected = 0
        for _ in 0..<3000 {
            let limit = Int.random(in: 20...64, using: &random)
            var fragmenter = try Fragmenter(limit: limit)
            let original = random.data(Int.random(in: 1...900, using: &random))
            var fragments = try fragmenter.fragments(of: original)
            let i = Int.random(in: 0..<fragments.count, using: &random)
            switch Int.random(in: 0..<8, using: &random) {
            case 0: fragments.remove(at: i)
            case 1: fragments.insert(fragments[i], at: i)
            case 2:
                guard fragments.count > 1 else { continue }
                let j = (i + 1) % fragments.count
                fragments.swapAt(i, j)
            case 3: fragments[i].removeLast()
            case 4: fragments[i].append(0x55)
            case 5: fragments[i][0] ^= [0x80, 0x40, 0xc0].randomElement(using: &random)!
            case 6: fragments[i][0] ^= UInt8.random(in: 1..<64, using: &random)
            default: fragments[0][Int.random(in: 1...4, using: &random)] ^= UInt8.random(in: 1...255, using: &random)
            }
            var reassembler = Reassembler(maxMessageLength: 1024)
            var messages: [Data] = []
            do {
                for fragment in fragments {
                    if let message = try reassembler.append(fragment) { messages.append(message) }
                }
            } catch {
                rejected += 1
            }
            // A duplicated last fragment is rejected after the original message was already complete.
            #expect(messages.isEmpty || messages == [original])
        }
        #expect(rejected > 2000)
    }

    @Test func garbageFuzz() {
        var random = SeededRandom(seed: 3)
        for _ in 0..<5000 {
            var reassembler = Reassembler(maxMessageLength: 1024)
            var delivered = 0
            for _ in 0..<20 {
                guard let message = try? reassembler.append(random.data(Int.random(in: 0...40, using: &random))) else { continue }
                delivered += 1
                #expect(message.count <= 1024)
            }
            #expect(delivered <= 1)
        }
    }
}

struct SeededRandom: RandomNumberGenerator {
    private var state: UInt64
    init(seed: UInt64) { state = seed }

    /// SplitMix64.
    mutating func next() -> UInt64 {
        state &+= 0x9e37_79b9_7f4a_7c15
        var z = state
        z = (z ^ (z >> 30)) &* 0xbf58_476d_1ce4_e5b9
        z = (z ^ (z >> 27)) &* 0x94d0_49bb_1331_11eb
        return z ^ (z >> 31)
    }

    mutating func data(_ count: Int) -> Data {
        Data((0..<count).map { _ in UInt8.random(in: 0...255, using: &self) })
    }
}
