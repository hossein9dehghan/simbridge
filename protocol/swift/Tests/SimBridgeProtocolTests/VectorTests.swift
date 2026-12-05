import CryptoKit
import Foundation
import Testing
@testable import SimBridgeProtocol

/// Deterministic test vectors (crypto.md, "Test vectors").
///
/// Writes `protocol/test-vectors/handshake-v1.swift.json`. The Kotlin implementation writes
/// `handshake-v1.kotlin.json` from the same inputs; compare them with `jq -S`.
@Suite("Vectors", .serialized, .timeLimit(.minutes(2)))
struct VectorTests {
    /// crypto.md: each input is SHA-256 of its ASCII label, used as-is (pairing secret: first 16 bytes).
    @Test func inputsAreHashesOfLabels() {
        func sha(_ label: String) -> Data { Data(SHA256.hash(data: Data(label.utf8))) }
        #expect(sha("simbridge-test-s_I") == Fixed.sI)
        #expect(sha("simbridge-test-s_R") == Fixed.sR)
        #expect(sha("simbridge-test-e_I") == Fixed.eI)
        #expect(sha("simbridge-test-e_R") == Fixed.eR)
        #expect(sha("simbridge-test-nonce_I") == Fixed.nonceI)
        #expect(sha("simbridge-test-nonce_R") == Fixed.nonceR)
        #expect(sha("simbridge-test-pairing").prefix(16) == Fixed.pairingSecret)
    }

    @Test func writeHandshakeVectors() throws {
        var modes: [String: Any] = [:]
        for (name, mode) in [("pair", HandshakeMode.pair), ("resume", .resume)] {
            modes[name] = try vectors(for: mode)
        }
        let document: [String: Any] = [
            "version": 1,
            "inputs": [
                "s_I": Fixed.sI.hex,
                "s_R": Fixed.sR.hex,
                "e_I": Fixed.eI.hex,
                "e_R": Fixed.eR.hex,
                "nonce_I": Fixed.nonceI.hex,
                "nonce_R": Fixed.nonceR.hex,
                "pairing_secret": Fixed.pairingSecret.hex,
            ],
            "modes": modes,
        ]
        var json = try JSONSerialization.data(
            withJSONObject: document,
            options: [.sortedKeys, .prettyPrinted, .withoutEscapingSlashes]
        )
        json.append(0x0a)

        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // SimBridgeProtocolTests
            .deletingLastPathComponent()  // Tests
            .deletingLastPathComponent()  // swift
            .deletingLastPathComponent()  // protocol
            .appendingPathComponent("test-vectors/handshake-v1.swift.json")
        try FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try json.write(to: url, options: .atomic)

        // Determinism: a second run produces the same bytes.
        let again = try JSONSerialization.data(
            withJSONObject: ["pair": try vectors(for: .pair), "resume": try vectors(for: .resume)],
            options: [.sortedKeys]
        )
        let first = try JSONSerialization.data(withJSONObject: modes, options: [.sortedKeys])
        #expect(again == first)
    }

    private func vectors(for mode: HandshakeMode) throws -> [String: Any] {
        let run = try runHandshake(mode: mode, deterministic: true)
        let schedule = run.initiatorSchedule
        let other = run.responderSchedule
        #expect(schedule.th == other.th && schedule.prk == other.prk)
        #expect(schedule.sessionID == other.sessionID)
        for channel in Channel.allCases {
            for direction in Direction.allCases {
                #expect(schedule.key(channel, direction) == other.key(channel, direction))
            }
        }

        let sI = Fixed.initiatorStatic.publicKey
        let sR = Fixed.responderStatic.publicKey
        let eI = Fixed.key(Fixed.eI).publicKey.x963Representation
        let eR = Fixed.key(Fixed.eR).publicKey.x963Representation

        // The wire messages carry exactly the fixed inputs.
        #expect(run.clientHello == Data([0x01, 0x01, mode.rawValue]) + eI + sI + Fixed.nonceI)
        #expect(run.serverHello == Data([0x02, 0x01]) + eR + Fixed.nonceR)
        #expect(run.serverFinished == Data([0x03]) + schedule.macR)
        #expect(run.clientFinished == Data([0x04]) + schedule.macI)

        let i = run.initiatorSession
        let r = run.responderSession
        let audio = Data((0..<40).map { UInt8($0) })
        let specs: [(sealer: RecordSealer, opener: RecordOpener, channel: String, dir: String, counter: Int, plaintext: Data)] = [
            (i.sealer(for: .control), r.opener(for: .control), "control", "i2r", 0, Data("hello from iPhone".utf8)),
            (i.sealer(for: .control), r.opener(for: .control), "control", "i2r", 1, Data("سلام".utf8)),
            (r.sealer(for: .control), i.opener(for: .control), "control", "r2i", 0, Data("hello from Android".utf8)),
            (r.sealer(for: .audio), i.opener(for: .audio), "audio", "r2i", 0, audio),
        ]
        var records: [[String: Any]] = []
        for spec in specs {
            let record = try spec.sealer.seal(spec.plaintext)
            let type = Int(spec.sealer.channel.recordType)
            #expect(Int(record[0]) == type)
            #expect(record.readBigEndian(offset: 1, length: 8) == UInt64(spec.counter))
            #expect(record.count == 1 + 8 + spec.plaintext.count + 16)
            #expect(try spec.opener.open(record) == spec.plaintext)
            records.append([
                "channel": spec.channel,
                "dir": spec.dir,
                "type": type,
                "counter": spec.counter,
                "plaintext_hex": spec.plaintext.hex,
                "record_hex": record.hex,
            ])
        }
        #expect(records[1]["plaintext_hex"] as? String == "d8b3d984d8a7d985")

        return [
            "S_I": sI.hex,
            "S_R": sR.hex,
            "E_I": eI.hex,
            "E_R": eR.hex,
            "client_hello": run.clientHello.hex,
            "server_hello": run.serverHello.hex,
            "th": schedule.th.hex,
            "dh1": schedule.dh1.hex,
            "dh2": schedule.dh2.hex,
            "dh3": schedule.dh3.hex,
            "prk": schedule.prk.hex,
            "fk_R": schedule.fkR.hex,
            "fk_I": schedule.fkI.hex,
            "server_finished": run.serverFinished.hex,
            "client_finished": run.clientFinished.hex,
            "session_id": schedule.sessionID.hex,
            "key_control_i2r": schedule.key(.control, .i2r).hex,
            "key_control_r2i": schedule.key(.control, .r2i).hex,
            "key_audio_i2r": schedule.key(.audio, .i2r).hex,
            "key_audio_r2i": schedule.key(.audio, .r2i).hex,
            "records": records,
        ]
    }
}
