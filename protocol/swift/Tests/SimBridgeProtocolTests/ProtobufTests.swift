import Foundation
import SwiftProtobuf
import Testing
@testable import SimBridgeProtocol

@Suite("Protobuf", .timeLimit(.minutes(2)))
struct ProtobufTests {
    static func sampleEnvelope() -> SBEnvelope {
        var sms = SBSendSms()
        sms.address = "+15555550123"
        sms.body = "سلام 👋"
        sms.subscriptionID = 2
        sms.clientMessageID = "c-1"
        var envelope = SBEnvelope()
        envelope.requestID = 42
        envelope.sendSms = sms
        return envelope
    }

    @Test func envelopeRoundTrip() throws {
        let envelope = Self.sampleEnvelope()
        let bytes: Data = try envelope.serializedBytes()
        let decoded = try SBEnvelope(serializedBytes: bytes)
        #expect(decoded == envelope)
        #expect(decoded.requestID == 42)
        guard case .sendSms(let sms)? = decoded.payload else {
            Issue.record("wrong payload: \(String(describing: decoded.payload))")
            return
        }
        #expect(sms.body == "سلام 👋")
    }

    @Test func emptyEnvelopeIsEmptyBytes() throws {
        let bytes: Data = try SBEnvelope().serializedBytes()
        #expect(bytes.isEmpty)
        #expect(try SBEnvelope(serializedBytes: bytes) == SBEnvelope())
    }

    @Test func envelopeThroughRecords() throws {
        let run = try runHandshake(mode: .resume)
        let envelope = Self.sampleEnvelope()
        let record = try run.initiatorSession.sealer(for: .control).seal(envelope)
        #expect(record[0] == 0x10)
        #expect(try run.responderSession.opener(for: .control).openEnvelope(record) == envelope)

        var ping = SBEnvelope()
        ping.requestID = 7
        ping.ping = SBPing()
        let back = try run.responderSession.sealer(for: .control).seal(ping)
        #expect(try run.initiatorSession.opener(for: .control).openEnvelope(back) == ping)
    }

    @Test func envelopeHelpersRejectAudioChannel() throws {
        let run = try runHandshake(mode: .resume)
        #expect(throws: SimBridgeError.invalidArgument) {
            try run.initiatorSession.sealer(for: .audio).seal(Self.sampleEnvelope())
        }
        let record = try run.responderSession.sealer(for: .audio).seal(Data([1, 2, 3]))
        #expect(throws: SimBridgeError.invalidArgument) {
            try run.initiatorSession.opener(for: .audio).openEnvelope(record)
        }
    }

    @Test func authenticRecordThatIsNotProtobufThrows() throws {
        let run = try runHandshake(mode: .resume)
        // 0xff is an invalid tag (field 31, wire type 7).
        let record = try run.initiatorSession.sealer(for: .control).seal(Data([0xff, 0xff, 0xff]))
        #expect(throws: (any Error).self) { try run.responderSession.opener(for: .control).openEnvelope(record) }
    }
}
