import Foundation

/// The contents of the pairing QR (crypto.md, "Pairing QR").
///
/// Holds the pairing secret: never log it. `description` and reflection show nothing.
public struct PairingOffer: Sendable, Equatable, CustomStringConvertible, CustomReflectable {
    /// Android's static public key `S_R` (65 bytes, on the curve).
    public let responderStaticKey: Data
    /// 16 bytes; also the key of the mDNS tag.
    public let deviceID: Data
    /// 16 bytes, single use.
    public let pairingSecret: Data
    /// Unix seconds. Only Android enforces it: the clocks of the two phones may differ.
    public let expiry: Int64

    public enum ParseError: Error, Sendable, Equatable {
        /// Not a SimBridge pairing URL, or a known field is malformed, missing or repeated.
        case malformed
        /// `v` is a well-formed number other than 1: a newer app is needed.
        case unsupportedVersion
        /// Not used any more: only Android decides this.
        case expired
    }

    /// `now` is ignored.
    @available(*, deprecated, renamed: "init(url:)", message: "Only Android enforces the expiry")
    public init(url: String, now: Int64) throws(ParseError) { try self.init(url: url) }

    /// Parses and validates the QR text. Unknown fields are ignored; the expiry is not checked.
    public init(url: String) throws(ParseError) {
        let prefix = "simbridge://pair?"
        guard url.utf8.count <= 1024, url.utf8.allSatisfy({ $0 > 0x20 && $0 < 0x7f }),
              url.hasPrefix(prefix) else { throw .malformed }

        var fields: [Substring: Substring] = [:]
        for pair in url.dropFirst(prefix.count).split(separator: "&", omittingEmptySubsequences: false) {
            let parts = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            guard Self.knownFields.contains(parts[0]) else { continue }
            guard parts.count == 2, fields.updateValue(parts[1], forKey: parts[0]) == nil else { throw .malformed }
        }
        guard let version = fields["v"], Self.decimal(version) != nil else { throw .malformed }
        guard version == "1" else { throw .unsupportedVersion }
        guard let k = fields["k"], let key = Base64URL.decode(k, length: ECDH.publicKeyLength),
              (try? ECDH.publicKey(key)) != nil,
              let id = fields["id"].flatMap({ Base64URL.decode($0, length: 16) }),
              let secret = fields["c"].flatMap({ Base64URL.decode($0, length: HandshakeWire.pairingSecretLength) }),
              let expiry = fields["e"].flatMap(Self.decimal)
        else { throw .malformed }
        responderStaticKey = key
        deviceID = id
        pairingSecret = secret
        self.expiry = expiry
    }

    private static let knownFields: Set<Substring> = ["v", "k", "id", "c", "e"]

    init(responderStaticKey: Data, deviceID: Data, pairingSecret: Data, expiry: Int64) {
        self.responderStaticKey = responderStaticKey
        self.deviceID = deviceID
        self.pairingSecret = pairingSecret
        self.expiry = expiry
    }

    /// The QR string. Android produces it in the product; here it exists for test vectors and tools.
    public var url: String {
        "simbridge://pair?v=1&k=\(Base64URL.encode(responderStaticKey))&id=\(Base64URL.encode(deviceID))"
            + "&c=\(Base64URL.encode(pairingSecret))&e=\(expiry)"
    }

    /// A canonical non-negative decimal: digits only, no sign, no leading zero, fits Int64.
    private static func decimal(_ text: Substring) -> Int64? {
        guard !text.isEmpty, text.utf8.allSatisfy({ (0x30...0x39).contains($0) }),
              text == "0" || text.first != "0" else { return nil }
        return Int64(text)
    }

    public var description: String { "PairingOffer(redacted)" }
    public var customMirror: Mirror { Mirror(self, children: [:]) }
}
