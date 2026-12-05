import CryptoKit
import Foundation

/// HKDF-SHA256 (RFC 5869) as separate Extract and Expand steps.
enum HKDFSHA256 {
    static func extract(salt: Data, ikm: Data) -> Data {
        Data(HKDF<SHA256>.extract(inputKeyMaterial: SymmetricKey(data: ikm), salt: salt))
    }

    static func expand(prk: Data, info: Data, length: Int) -> Data {
        HKDF<SHA256>.expand(pseudoRandomKey: prk, info: info, outputByteCount: length)
            .withUnsafeBytes { Data($0) }
    }
}

enum ConstantTime {
    /// Compares two byte strings in time that depends only on their lengths.
    @inline(never)
    static func equals(_ a: Data, _ b: Data) -> Bool {
        guard a.count == b.count else { return false }
        var difference: UInt8 = 0
        a.withUnsafeBytes { pa in
            b.withUnsafeBytes { pb in
                for i in 0..<pa.count {
                    difference |= pa[i] ^ pb[i]
                }
            }
        }
        return difference == 0
    }
}

enum SecureRandom {
    /// `count` bytes from the system CSPRNG (via CryptoKit key generation).
    static func bytes(_ count: Int) -> Data {
        SymmetricKey(size: SymmetricKeySize(bitCount: count * 8)).withUnsafeBytes { Data($0) }
    }
}

extension Data {
    init(ascii string: String) {
        self.init(string.utf8)
    }

    mutating func appendBigEndian(_ value: UInt64) {
        Swift.withUnsafeBytes(of: value.bigEndian) { append(contentsOf: $0) }
    }

    /// The byte at `offset` relative to the first byte (safe for slices).
    func byte(at offset: Int) -> UInt8 {
        self[startIndex + offset]
    }

    /// Reads a big-endian integer of `length` bytes at `offset` (relative to the first byte).
    func readBigEndian(offset: Int, length: Int) -> UInt64 {
        var value: UInt64 = 0
        let start = startIndex + offset
        for byte in self[start..<(start + length)] {
            value = value << 8 | UInt64(byte)
        }
        return value
    }

    /// Copies `length` bytes at `offset` (relative to the first byte) into a fresh zero-based Data.
    func bytes(at offset: Int, _ length: Int) -> Data {
        let start = startIndex + offset
        return Data(self[start..<(start + length)])
    }

    /// Copies everything from `offset` (relative to the first byte) to the end.
    func bytes(from offset: Int) -> Data {
        Data(self[(startIndex + offset)...])
    }
}
