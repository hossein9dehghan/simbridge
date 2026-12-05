import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Primitives", .timeLimit(.minutes(2)))
struct PrimitivesTests {
    /// RFC 5869, Appendix A.1 (Test Case 1, SHA-256).
    @Test func hkdfRFC5869Case1() {
        let ikm = Data(repeating: 0x0b, count: 22)
        let salt = Data(hex: "000102030405060708090a0b0c")
        let info = Data(hex: "f0f1f2f3f4f5f6f7f8f9")
        let prk = HKDFSHA256.extract(salt: salt, ikm: ikm)
        #expect(prk.hex == "077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        let okm = HKDFSHA256.expand(prk: prk, info: info, length: 42)
        #expect(okm.hex == "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865")
    }

    /// RFC 5869, Appendix A.3 (Test Case 3: empty salt and info).
    @Test func hkdfRFC5869Case3() {
        let prk = HKDFSHA256.extract(salt: Data(), ikm: Data(repeating: 0x0b, count: 22))
        #expect(prk.hex == "19ef24a32c717b167f33a91d6f648bdf96596776afdb6377ac434c1c293ccb04")
        let okm = HKDFSHA256.expand(prk: prk, info: Data(), length: 42)
        #expect(okm.hex == "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8")
    }

    @Test func constantTimeEquals() {
        let a = Data(hex: "00112233")
        #expect(ConstantTime.equals(a, Data(hex: "00112233")))
        #expect(!ConstantTime.equals(a, Data(hex: "00112234")))
        #expect(!ConstantTime.equals(a, Data(hex: "80112233")))
        #expect(!ConstantTime.equals(a, Data(hex: "001122")))
        #expect(ConstantTime.equals(Data(), Data()))
        // Slices with non-zero start indices.
        let padded = Data(hex: "ff00112233")
        #expect(ConstantTime.equals(padded[1...], a))
    }

    @Test func secureRandom() {
        let a = SecureRandom.bytes(32)
        let b = SecureRandom.bytes(32)
        #expect(a.count == 32 && b.count == 32)
        #expect(a != b)
        #expect(SecureRandom.bytes(16).count == 16)
    }

    @Test func bigEndianHelpers() {
        var data = Data()
        data.appendBigEndian(0x0102030405060708)
        #expect(data.hex == "0102030405060708")
        let slice = (Data([0xaa]) + data)[1...]
        #expect(slice.readBigEndian(offset: 0, length: 8) == 0x0102030405060708)
        #expect(slice.byte(at: 0) == 0x01)
        #expect(slice.bytes(at: 2, 3).hex == "030405")
        #expect(slice.bytes(from: 6).hex == "0708")
    }
}

@Suite("Framing", .timeLimit(.minutes(2)))
struct FramingTests {
    @Test func frameLayout() throws {
        #expect(try Framing.frame(Data([0xaa, 0xbb, 0xcc])).hex == "00000003aabbcc")
        #expect(throws: SimBridgeError.emptyFrame) { try Framing.frame(Data()) }
    }

    @Test func zeroLengthIsRejected() throws {
        var decoder = FrameDecoder()
        #expect(try decoder.append(Data([0, 0, 0, 1, 7, 0, 0, 0])) == [Data([7])])
        #expect(throws: SimBridgeError.emptyFrame) { try decoder.append(Data([0])) }
        #expect(throws: SimBridgeError.invalidState) { try decoder.append(Data([0, 0, 0, 1, 7])) }
    }

    @Test func roundTripByteByByte() throws {
        let records = [Data("first".utf8), Data([0]), Data(repeating: 0x5a, count: 300)]
        let stream = try records.map(Framing.frame).reduce(Data(), +)
        var decoder = FrameDecoder()
        var out: [Data] = []
        for byte in stream {
            out += try decoder.append(Data([byte]))
        }
        #expect(out == records)
    }

    @Test func severalFramesPerChunk() throws {
        let records = (0..<5).map { Data("record \($0)".utf8) }
        let stream = try records.map(Framing.frame).reduce(Data(), +)
        var decoder = FrameDecoder()
        // Split mid-frame: the first chunk holds 2.5 frames.
        let cut = stream.count / 2
        let first = try decoder.append(stream.prefix(cut))
        let second = try decoder.append(stream.suffix(from: cut))
        #expect(first + second == records)
        #expect(first.count >= 2)
        // Nothing left over.
        #expect(try decoder.append(Data()) == [])
    }

    @Test func partialHeader() throws {
        var decoder = FrameDecoder()
        #expect(try decoder.append(Data([0x00, 0x00])) == [])
        #expect(try decoder.append(Data([0x00, 0x01])) == [])
        #expect(try decoder.append(Data([0x7f])) == [Data([0x7f])])
    }

    @Test func maximumLengthAccepted() throws {
        let record = Data(count: Framing.maxRecordLength)
        let frame = try Framing.frame(record)
        var decoder = FrameDecoder()
        #expect(try decoder.append(frame) == [record])
    }

    @Test func oversizedFrameRejected() throws {
        #expect(throws: SimBridgeError.frameTooLarge) { try Framing.frame(Data(count: Framing.maxRecordLength + 1)) }

        var decoder = FrameDecoder()
        var header = Data()
        withUnsafeBytes(of: UInt32(Framing.maxRecordLength + 1).bigEndian) { header.append(contentsOf: $0) }
        // Rejected as soon as the length is known, before any payload arrives.
        #expect(throws: SimBridgeError.frameTooLarge) { try decoder.append(header) }
        // The decoder stays failed.
        #expect(throws: SimBridgeError.invalidState) { try decoder.append(Framing.frame(Data([1]))) }
    }

    @Test func oversizedFrameAfterValidFrameInSameChunk() throws {
        var decoder = FrameDecoder()
        var chunk = try Framing.frame(Data([1, 2]))
        chunk.append(contentsOf: [0xff, 0xff, 0xff, 0xff])
        #expect(throws: SimBridgeError.frameTooLarge) { try decoder.append(chunk) }
    }

    @Test func handshakeMessagesFrameLikeRecords() throws {
        // crypto.md: on stream transports handshake messages use the same 4-byte framing.
        let run = try runHandshake(mode: .pair, deterministic: true)
        let messages = [run.clientHello, run.serverHello, run.serverFinished, run.clientFinished]
        let stream = try messages.map(Framing.frame).reduce(Data(), +)
        #expect(stream.prefix(4).hex == "000000a5")  // 165
        var decoder = FrameDecoder()
        #expect(try decoder.append(stream) == messages)
    }
}
