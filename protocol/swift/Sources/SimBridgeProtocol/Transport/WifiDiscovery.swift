import CryptoKit
import Foundation

/// The mDNS advertisement of the phone (transport.md, "Wi-Fi discovery").
///
/// The tag is only a filter: anyone can copy an advertisement, so a match still runs the full handshake.
public enum WifiDiscovery {
    public static let serviceType = "_simbridge._tcp"
    static let nonceLength = 8
    static let tagLength = 8

    /// First 8 bytes of `HMAC-SHA256(device_id, "SimBridge-v1 mdns" || nonce)`.
    static func tag(deviceID: Data, nonce: Data) -> Data {
        let mac = HMAC<SHA256>.authenticationCode(
            for: Data(ascii: "SimBridge-v1 mdns") + nonce,
            using: SymmetricKey(data: deviceID)
        )
        return Data(Data(mac).prefix(tagLength))
    }

    /// Whether the TXT record `v=1`, `n=<nonce>`, `t=<tag>` belongs to the phone with `deviceID`.
    /// TXT keys are case-insensitive (RFC 6763); unknown keys are ignored.
    public static func matches(txt: [String: String], deviceID: Data) -> Bool {
        var fields: [String: String] = [:]
        for (key, value) in txt {
            guard fields.updateValue(value, forKey: key.lowercased()) == nil else { return false }
        }
        guard fields["v"] == "1",
              let nonce = fields["n"].flatMap({ Base64URL.decode($0, length: nonceLength) }),
              let received = fields["t"].flatMap({ Base64URL.decode($0, length: tagLength) })
        else { return false }
        return ConstantTime.equals(received, tag(deviceID: deviceID, nonce: nonce))
    }

    /// The TXT record for an advertisement. Android produces it in the product; here for tests and tools.
    public static func txtRecord(deviceID: Data, nonce: Data) -> [String: String] {
        ["v": "1", "n": Base64URL.encode(nonce), "t": Base64URL.encode(tag(deviceID: deviceID, nonce: nonce))]
    }
}
