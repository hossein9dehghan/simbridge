import CryptoKit
import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Records", .timeLimit(.minutes(2)))
struct RecordTests {
    static let controlKey = Data(repeating: 0x11, count: 32)
    static let audioKey = Data(repeating: 0x22, count: 32)

    func pair(_ channel: Channel = .control, firstCounter: UInt64 = 0) -> (RecordSealer, RecordOpener) {
        let key = channel == .control ? Self.controlKey : Self.audioKey
        return (
            RecordSealer(channel: channel, key: key, firstCounter: firstCounter),
            RecordOpener(channel: channel, key: key, firstCounter: firstCounter)
        )
    }

    @Test("record layout", arguments: Channel.allCases)
    func layout(channel: Channel) throws {
        let (sealer, opener) = pair(channel)
        let plaintext = Data("payload".utf8)
        for counter in UInt64(0)..<3 {
            let record = try sealer.seal(plaintext)
            #expect(record.count == 1 + 8 + plaintext.count + 16)
            #expect(record[0] == channel.recordType)
            #expect(record.readBigEndian(offset: 1, length: 8) == counter)

            // Independent AES-GCM check: nonce = 0^4 || counter, aad = type || counter.
            let key = SymmetricKey(data: channel == .control ? Self.controlKey : Self.audioKey)
            var nonce = Data(count: 4)
            nonce.appendBigEndian(counter)
            let box = try AES.GCM.SealedBox(
                nonce: AES.GCM.Nonce(data: nonce),
                ciphertext: record[9..<(record.count - 16)],
                tag: record.suffix(16)
            )
            #expect(try AES.GCM.open(box, using: key, authenticating: record.prefix(9)) == plaintext)

            #expect(try opener.open(record) == plaintext)
        }
    }

    @Test func emptyPlaintext() throws {
        let (sealer, opener) = pair()
        let record = try sealer.seal(Data())
        #expect(record.count == RecordWire.minimumLength)
        #expect(try opener.open(record) == Data())
    }

    @Test func sliceInput() throws {
        let (sealer, opener) = pair()
        let record = try sealer.seal(Data("slice".utf8))
        let padded = Data([0xff, 0xff]) + record
        #expect(try opener.open(padded[2...]) == Data("slice".utf8))
    }

    @Test("tampering", arguments: [
        (0, SimBridgeError.unexpectedRecordType),  // type
        (8, .unexpectedCounter),                    // counter (low byte)
        (9, .recordAuthenticationFailed),           // first ciphertext byte
        (-1, .recordAuthenticationFailed),          // last tag byte
    ])
    func tamper(offset: Int, expected: SimBridgeError) throws {
        let (sealer, opener) = pair()
        let record = try sealer.seal(Data("hello".utf8))
        let bad = flipped(record, at: offset < 0 ? record.count + offset : offset)
        #expect(throws: expected) { try opener.open(bad) }
        // The opener stays closed, even for the genuine record.
        #expect(throws: SimBridgeError.invalidState) { try opener.open(record) }
    }

    @Test func tamperedCounterWithValidTagStillRejected() throws {
        // A record sealed for counter 1 is not accepted at counter 0.
        let (sealer, opener) = pair()
        _ = try sealer.seal(Data("zero".utf8))
        let one = try sealer.seal(Data("one".utf8))
        #expect(throws: SimBridgeError.unexpectedCounter) { try opener.open(one) }
    }

    @Test func replay() throws {
        let (sealer, opener) = pair()
        let first = try sealer.seal(Data("a".utf8))
        #expect(try opener.open(first) == Data("a".utf8))
        #expect(throws: SimBridgeError.unexpectedCounter) { try opener.open(first) }
        let second = try sealer.seal(Data("b".utf8))
        #expect(throws: SimBridgeError.invalidState) { try opener.open(second) }
    }

    @Test func skippedCounter() throws {
        let (sealer, opener) = pair()
        _ = try sealer.seal(Data("dropped".utf8))
        let next = try sealer.seal(Data("next".utf8))
        #expect(throws: SimBridgeError.unexpectedCounter) { try opener.open(next) }
    }

    @Test func outOfOrder() throws {
        let (sealer, opener) = pair()
        let a = try sealer.seal(Data("a".utf8))
        let b = try sealer.seal(Data("b".utf8))
        #expect(throws: SimBridgeError.unexpectedCounter) { try opener.open(b) }
        #expect(throws: SimBridgeError.invalidState) { try opener.open(a) }
    }

    @Test func wrongTypeForChannel() throws {
        // An audio-type record sealed with the control key is rejected by the control opener.
        let wrongType = RecordSealer(channel: .audio, key: Self.controlKey)
        let opener = RecordOpener(channel: .control, key: Self.controlKey)
        #expect(throws: SimBridgeError.unexpectedRecordType) { try opener.open(wrongType.seal(Data("x".utf8))) }

        let audioOpener = RecordOpener(channel: .audio, key: Self.audioKey)
        let controlTyped = RecordSealer(channel: .control, key: Self.audioKey)
        #expect(throws: SimBridgeError.unexpectedRecordType) { try audioOpener.open(controlTyped.seal(Data("x".utf8))) }
    }

    @Test func wrongKey() throws {
        let sealer = RecordSealer(channel: .control, key: Data(repeating: 0x33, count: 32))
        let (_, opener) = pair()
        #expect(throws: SimBridgeError.recordAuthenticationFailed) { try opener.open(sealer.seal(Data("x".utf8))) }
    }

    @Test("too short", arguments: [0, 1, 9, RecordWire.minimumLength - 1])
    func tooShort(length: Int) throws {
        let (sealer, opener) = pair()
        let record = try sealer.seal(Data())
        #expect(throws: SimBridgeError.malformedRecord) { try opener.open(record.prefix(length)) }
        #expect(throws: SimBridgeError.invalidState) { try opener.open(record) }
    }

    @Test func truncatedCiphertext() throws {
        let (sealer, opener) = pair()
        let record = try sealer.seal(Data("longer payload".utf8))
        #expect(throws: SimBridgeError.recordAuthenticationFailed) { try opener.open(record.dropLast()) }
    }

    @Test func counterExhaustion() throws {
        let (sealer, opener) = pair(firstCounter: .max - 1)
        let a = try sealer.seal(Data("a".utf8))
        let b = try sealer.seal(Data("b".utf8))
        #expect(b.readBigEndian(offset: 1, length: 8) == .max)
        #expect(throws: SimBridgeError.counterExhausted) { try sealer.seal(Data("c".utf8)) }
        #expect(throws: SimBridgeError.counterExhausted) { try sealer.seal(Data("d".utf8)) }

        #expect(try opener.open(a) == Data("a".utf8))
        #expect(try opener.open(b) == Data("b".utf8))
        // After counter 2^64-1 the opener accepts nothing more.
        #expect(throws: SimBridgeError.invalidState) { try opener.open(b) }
    }

    @Test func sessionChannelsAreIndependent() throws {
        let run = try runHandshake(mode: .resume)
        let i = run.initiatorSession
        let r = run.responderSession
        // A control record does not open on the audio channel (type and key both differ).
        let control = try i.sealer(for: .control).seal(Data("c".utf8))
        #expect(throws: SimBridgeError.unexpectedRecordType) { try r.opener(for: .audio).open(control) }
        // Each direction has its own key: a record sent i2r does not open as r2i.
        let audio = try i.sealer(for: .audio).seal(Data("a".utf8))
        #expect(throws: SimBridgeError.recordAuthenticationFailed) { try i.opener(for: .audio).open(audio) }
        // The control opener on R is untouched by the audio failures above.
        #expect(try r.opener(for: .control).open(control) == Data("c".utf8))
    }

    @Test func concurrentSealingUsesEveryCounterOnce() async throws {
        let (sealer, _) = pair()
        let counters = try await withThrowingTaskGroup(of: UInt64.self) { group in
            for _ in 0..<200 {
                group.addTask { try sealer.seal(Data("x".utf8)).readBigEndian(offset: 1, length: 8) }
            }
            return try await group.reduce(into: [UInt64]()) { $0.append($1) }
        }
        #expect(Set(counters) == Set(0..<200))
    }
}
