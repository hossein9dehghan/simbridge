import Foundation

/// base64url without padding (RFC 4648 section 5), strict in both directions.
enum Base64URL {
    static func encode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// Decodes exactly `length` bytes. Rejects padding, other alphabets, whitespace and non-canonical
    /// encodings (unused bits that are not zero).
    static func decode(_ text: some StringProtocol, length: Int) -> Data? {
        let allowed = text.utf8.allSatisfy { byte in
            switch byte {
            case UInt8(ascii: "A")...UInt8(ascii: "Z"), UInt8(ascii: "a")...UInt8(ascii: "z"),
                 UInt8(ascii: "0")...UInt8(ascii: "9"), UInt8(ascii: "-"), UInt8(ascii: "_"):
                true
            default:
                false
            }
        }
        guard allowed, text.utf8.count == (length * 4 + 2) / 3 else { return nil }
        var standard = String(text)
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        standard += String(repeating: "=", count: (4 - standard.utf8.count % 4) % 4)
        guard let data = Data(base64Encoded: standard), data.count == length,
              encode(data) == String(text) else { return nil }
        return data
    }
}
