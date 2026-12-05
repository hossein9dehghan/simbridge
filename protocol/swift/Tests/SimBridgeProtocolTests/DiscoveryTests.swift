import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Pairing URL", .timeLimit(.minutes(2)))
struct PairingURLTests {
    static let deviceID = Data(hex: "000102030405060708090a0b0c0d0e0f")
    static let offer = PairingOffer(
        responderStaticKey: Fixed.responderStatic.publicKey,
        deviceID: deviceID,
        pairingSecret: Fixed.pairingSecret,
        expiry: 1_800_000_000
    )
    static var fields: [String: String] {
        ["v": "1", "k": Base64URL.encode(offer.responderStaticKey), "id": Base64URL.encode(deviceID),
         "c": Base64URL.encode(offer.pairingSecret), "e": "1800000000"]
    }

    private func url(_ change: (inout [String: String]) -> Void) -> String {
        var fields = Self.fields
        change(&fields)
        return "simbridge://pair?" + fields.map { "\($0)=\($1)" }.joined(separator: "&")
    }

    private func error(_ url: String) -> PairingOffer.ParseError? {
        do {
            _ = try PairingOffer(url: url)
            return nil
        } catch {
            return error
        }
    }

    @Test func roundTrip() throws {
        #expect(try PairingOffer(url: Self.offer.url) == Self.offer)
        // Parameter order does not matter (fields is a dictionary).
        #expect(try PairingOffer(url: url { _ in }) == Self.offer)
    }

    /// The clocks of the two phones may differ.
    @Test func expiryIsNotCompared() throws {
        for value in ["0", "1", "1800000000", "9223372036854775807"] {
            #expect(try PairingOffer(url: url { $0["e"] = value }).expiry == Int64(value))
        }
    }

    @Test(arguments: ["", "01800000000", "-1", "+1800000000", "1800000000.0", "0x6b49d200", "1e9",
                      "9223372036854775808", "99999999999999999999999", "١٨٠٠٠٠٠٠٠٠", " 1800000000"])
    func malformedExpiry(value: String) {
        #expect(error(url { $0["e"] = value }) == .malformed)
    }

    @Test func version() {
        #expect(error(url { $0["v"] = "2" }) == .unsupportedVersion)
        #expect(error(url { $0["v"] = "0" }) == .unsupportedVersion)
        for bad in ["", "01", "1.0", "x", "-1"] { #expect(error(url { $0["v"] = bad }) == .malformed) }
        // A newer version may have other fields.
        #expect(error("simbridge://pair?v=2&x=y") == .unsupportedVersion)
    }

    @Test(arguments: ["v", "k", "id", "c", "e"]) func missingField(name: String) {
        #expect(error(url { $0[name] = nil }) == .malformed)
        #expect(error(url { $0[name] = "" }) == .malformed)
    }

    @Test(arguments: ["v", "k", "id", "c", "e"]) func duplicateField(name: String) {
        for other in ["\(name)=\(Self.fields[name]!)", "\(name)=", name] {
            #expect(error(Self.offer.url + "&" + other) == .malformed)
        }
    }

    @Test(arguments: ["x=1", "x=1&x=2", "x", "x=a=b", "V=1", "=", "", "=1"]) func unknownFieldsAreIgnored(extra: String) throws {
        #expect(try PairingOffer(url: Self.offer.url + "&" + extra) == Self.offer)
        let first = Self.offer.url.replacingOccurrences(of: "?", with: "?\(extra)&")
        #expect(try PairingOffer(url: first) == Self.offer)
    }

    @Test(arguments: ["k", "id", "c"]) func base64Strictness(name: String) {
        let good = Self.fields[name]!
        #expect(error(url { $0[name] = good + "=" }) == .malformed)
        #expect(error(url { $0[name] = good + "==" }) == .malformed)
        #expect(error(url { $0[name] = good + "A" }) == .malformed)
        #expect(error(url { $0[name] = String(good.dropLast()) }) == .malformed)
        #expect(error(url { $0[name] = String(good.dropLast()) + "+" }) == .malformed)
        #expect(error(url { $0[name] = String(good.dropLast()) + "/" }) == .malformed)
        #expect(error(url { $0[name] = String(good.dropLast()) + "%" }) == .malformed)
        #expect(error(url { $0[name] = String(good.dropLast()) + "é" }) == .malformed)
        // Same bytes, non-canonical last character.
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_")
        let last = alphabet.firstIndex(of: good.last!)!
        #expect(error(url { $0[name] = String(good.dropLast()) + String(alphabet[last + 1]) }) == .malformed)
    }

    @Test func wrongLengths() {
        for count in [0, 8, 15, 17, 32] {
            #expect(error(url { $0["id"] = Base64URL.encode(Data(count: count)) }) == .malformed)
            #expect(error(url { $0["c"] = Base64URL.encode(Data(count: count)) }) == .malformed)
        }
    }

    @Test func keyMustBeAPointOnTheCurve() {
        var key = Self.offer.responderStaticKey
        #expect(error(url { $0["k"] = Base64URL.encode(flipped(key, at: 64)) }) == .malformed)
        #expect(error(url { $0["k"] = Base64URL.encode(Data(count: 65)) }) == .malformed)
        key[0] = 0x02
        #expect(error(url { $0["k"] = Base64URL.encode(key) }) == .malformed)
        #expect(error(url { $0["k"] = Base64URL.encode(Self.offer.responderStaticKey.prefix(33)) }) == .malformed)
    }

    @Test func wrongShape() {
        let query = Self.offer.url.dropFirst("simbridge://pair".count)
        for prefix in ["simbridge://pair/", "simbridge://pairs", "SIMBRIDGE://pair", "simbridge:pair", "https://pair",
                       "simbridge://user@pair", "simbridge://pair:1", " simbridge://pair", "simbridge://Pair"] {
            #expect(error(prefix + query) == .malformed)
        }
        for bad in [Self.offer.url + "#x", Self.offer.url + "\n", Self.offer.url + " ",
                    "simbridge://pair", "simbridge://pair?", "", Self.offer.url + "&v",
                    Self.offer.url.replacingOccurrences(of: "v=1", with: "v==1"),
                    Self.offer.url + "&x=" + String(repeating: "a", count: 1000)] {
            #expect(error(bad) == .malformed)
        }
    }

    @Test func secretsDoNotPrint() {
        let offer = Self.offer
        let credentials = InitiatorSession.Credentials(
            staticKey: Fixed.initiatorStatic, responderStaticKey: offer.responderStaticKey,
            pairingSecret: offer.pairingSecret
        )
        var dumped = ""
        dump(offer, to: &dumped)
        dump(credentials, to: &dumped)
        #expect("\(offer) \(String(reflecting: offer)) \(credentials) \(dumped)"
            .contains(try! Regex("bytes|325d|responder|[0-9]{4}")) == false)
    }
}

@Suite("Wi-Fi discovery", .timeLimit(.minutes(2)))
struct WifiDiscoveryTests {
    static let deviceID = PairingURLTests.deviceID
    static let nonce = Data(hex: "a0a1a2a3a4a5a6a7")

    @Test func matches() {
        let txt = WifiDiscovery.txtRecord(deviceID: Self.deviceID, nonce: Self.nonce)
        #expect(txt["n"] == "oKGio6Slpqc")
        // Computed with openssl dgst -sha256 -mac HMAC.
        #expect(WifiDiscovery.tag(deviceID: Self.deviceID, nonce: Self.nonce).hex == "93ae25c518333204")
        #expect(txt["t"] == "k64lxRgzMgQ" && txt["v"] == "1" && txt.count == 3)
        #expect(WifiDiscovery.matches(txt: txt, deviceID: Self.deviceID))
        #expect(WifiDiscovery.matches(txt: txt.merging(["x": "y"]) { $1 }, deviceID: Self.deviceID))
        #expect(WifiDiscovery.matches(
            txt: ["V": "1", "N": txt["n"]!, "T": txt["t"]!], deviceID: Self.deviceID
        ))
    }

    @Test func rejects() {
        let txt = WifiDiscovery.txtRecord(deviceID: Self.deviceID, nonce: Self.nonce)
        func changed(_ key: String, _ value: String?) -> Bool {
            var copy = txt
            copy[key] = value
            return WifiDiscovery.matches(txt: copy, deviceID: Self.deviceID)
        }
        #expect(!WifiDiscovery.matches(txt: txt, deviceID: flipped(Self.deviceID, at: 0)))
        #expect(!WifiDiscovery.matches(txt: [:], deviceID: Self.deviceID))
        for key in ["v", "n", "t"] { #expect(!changed(key, nil)) }
        for value in ["", "0", "2", "01"] { #expect(!changed("v", value)) }
        #expect(!changed("n", Base64URL.encode(flipped(Self.nonce, at: 7))))
        #expect(!changed("n", Base64URL.encode(Self.nonce + [0])))
        #expect(!changed("n", Base64URL.encode(Self.nonce.dropLast())))
        #expect(!changed("n", txt["n"]! + "="))
        #expect(!changed("t", Base64URL.encode(flipped(WifiDiscovery.tag(deviceID: Self.deviceID, nonce: Self.nonce), at: 7))))
        // A correct tag that is cut or extended.
        let tag = WifiDiscovery.tag(deviceID: Self.deviceID, nonce: Self.nonce)
        #expect(!changed("t", Base64URL.encode(tag.dropLast())))
        #expect(!changed("t", Base64URL.encode(tag + [0])))
        #expect(!changed("t", ""))
        // Two spellings of the same key are ambiguous.
        #expect(!changed("T", "AAAAAAAAAAA"))
    }
}

@Suite("BLE and stream constants", .timeLimit(.minutes(2)))
struct TransportConstantTests {
    @Test func info() throws {
        #expect(try BLEInfo(value: Data([1, 0, 0])).audioPSM == nil)
        #expect(try BLEInfo(value: Data([1, 0x01, 0x02])).audioPSM == 0x0102)
        #expect(throws: TransportError.malformedInfo) { try BLEInfo(value: Data()) }
        #expect(throws: TransportError.malformedInfo) { try BLEInfo(value: Data([1])) }
        #expect(throws: TransportError.malformedInfo) { try BLEInfo(value: Data([1, 0])) }
        #expect(throws: TransportError.malformedInfo) { try BLEInfo(value: Data([1, 0, 0, 0])) }
        #expect(throws: TransportError.unsupportedVersion) { try BLEInfo(value: Data([0, 0, 0])) }
        #expect(throws: TransportError.unsupportedVersion) { try BLEInfo(value: Data([2, 0, 0, 5])) }
    }

    @Test func preface() throws {
        for byte in UInt8.min...UInt8.max {
            switch byte {
            case 0x43: #expect(try StreamPreface(byte: byte).channel == .control)
            case 0x41: #expect(try StreamPreface(byte: byte).channel == .audio)
            default: #expect(throws: TransportError.badPreface) { try StreamPreface(byte: byte) }
            }
        }
    }

    /// The tables of transport.md, so a typo in the constants cannot hide behind the fakes.
    @Test func constantsAreInTheSpec() throws {
        let spec = try String(contentsOf: vectorsDirectory.appendingPathComponent("../transport.md"), encoding: .utf8)
        for id in [BLEIdentifiers.service, BLEIdentifiers.info, BLEIdentifiers.rx, BLEIdentifiers.tx] {
            #expect(spec.contains("`\(id.uuidString)`"))
        }
        #expect(spec.contains("| INFO | `\(BLEIdentifiers.info.uuidString)`"))
        #expect(spec.contains("| RX (I to R) | `\(BLEIdentifiers.rx.uuidString)`"))
        #expect(spec.contains("| TX (R to I) | `\(BLEIdentifiers.tx.uuidString)`"))
        #expect(spec.contains(WifiDiscovery.serviceType))
        #expect(TransportLimits.maxHandshakeMessage == 1024)
        #expect(TransportLimits.maxMessage == 1_048_576)
        #expect(TransportLimits.maxGattMessage == 65_536)
        #expect(TransportLimits.handshakeTimeout == .seconds(10))
        #expect(TransportLimits.pingInterval == .seconds(15))
        #expect(TransportLimits.idleTimeout == .seconds(45))
    }
}

let vectorsDirectory = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent()  // SimBridgeProtocolTests
    .deletingLastPathComponent()  // Tests
    .deletingLastPathComponent()  // swift
    .deletingLastPathComponent()  // protocol
    .appendingPathComponent("test-vectors")

@Suite("Transport vectors", .serialized, .timeLimit(.minutes(2)))
struct TransportVectorTests {
    /// Writes `protocol/test-vectors/transport-v1.swift.json` (transport.md, "Test vectors").
    @Test func writeTransportVectors() throws {
        var cases: [(length: Int, limit: Int, firstSequence: UInt8)] = []
        for length in [1, 15, 16, 165, 600] {
            for limit in [20, 182, 512] { cases.append((length, limit, 0)) }
        }
        cases.append((165, 20, 62))
        var fragmentation: [[String: Any]] = []
        for entry in cases {
            let message = Data((0..<entry.length).map { UInt8($0 % 256) })
            var fragmenter = try Fragmenter(limit: entry.limit, firstSequence: entry.firstSequence)
            let fragments = try fragmenter.fragments(of: message)
            var reassembler = Reassembler(firstSequence: entry.firstSequence)
            #expect(try fragments.compactMap { try reassembler.append($0) } == [message])
            fragmentation.append([
                "length": entry.length, "limit": entry.limit, "first_seq": Int(entry.firstSequence),
                "fragments": fragments.map(\.hex),
            ])
        }
        let txt = WifiDiscovery.txtRecord(deviceID: WifiDiscoveryTests.deviceID, nonce: WifiDiscoveryTests.nonce)
        let document: [String: Any] = [
            "version": 1,
            "fragmentation": fragmentation,
            "mdns": [
                "device_id": WifiDiscoveryTests.deviceID.hex,
                "nonce": WifiDiscoveryTests.nonce.hex,
                "tag": WifiDiscovery.tag(deviceID: WifiDiscoveryTests.deviceID, nonce: WifiDiscoveryTests.nonce).hex,
                "n": txt["n"]!,
                "t": txt["t"]!,
            ],
            "pair_url": PairingURLTests.offer.url,
        ]
        var json = try JSONSerialization.data(
            withJSONObject: document, options: [.sortedKeys, .prettyPrinted, .withoutEscapingSlashes]
        )
        json.append(0x0a)
        try json.write(to: vectorsDirectory.appendingPathComponent("transport-v1.swift.json"), options: .atomic)
        // Once the coordinator checked in the canonical file, a regression fails here.
        try expectEqual(json, canonical: "transport-v1.json", required: false)
    }

    /// The handshake vectors written by ``VectorTests`` against the canonical file.
    @Test func handshakeVectorsAreCanonical() throws {
        let written = try Data(contentsOf: vectorsDirectory.appendingPathComponent("handshake-v1.swift.json"))
        try expectEqual(written, canonical: "handshake-v1.json", required: true)
    }

    private func expectEqual(_ data: Data, canonical name: String, required: Bool) throws {
        let url = vectorsDirectory.appendingPathComponent(name)
        guard required || FileManager.default.fileExists(atPath: url.path) else { return }
        let ours = try JSONSerialization.jsonObject(with: data) as? NSDictionary
        let theirs = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? NSDictionary
        #expect(ours != nil && ours == theirs)
    }
}
