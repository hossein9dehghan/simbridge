import CommonCrypto
import CryptoKit
import Foundation

/// The encrypted file of `docs/backup-format.md`: a header, then pieces sealed with AES-GCM under a key made from the user's passphrase.
/// Pieces cannot be left out, reordered or cut off at the end without being noticed. CryptoKit has no passphrase function, so PBKDF2 is CommonCrypto's.
nonisolated enum BackupFile {
    enum Problem: Error, Equatable, Sendable {
        /// Not a file of this app.
        case notOurs
        /// Made by a later version.
        case tooNew
        /// The passphrase is wrong, or the file was changed: the two cannot be told apart.
        case cannotOpen
        /// It can be opened, but what is in it is not what it should be.
        case damaged
        case cannotWrite
        case tooLarge
    }

    static let fileExtension = "simbridgebackup"
    static let magic = Data("SBBK".utf8)
    static let version: UInt8 = 1
    /// PBKDF2-HMAC-SHA256.
    static let derivation: UInt8 = 1
    static let iterations: UInt32 = 600_000
    /// What is read: no file may make this iPhone calculate for minutes.
    static let readableIterations: ClosedRange<UInt32> = 100_000...5_000_000
    static let saltBytes = 16
    static let headerBytes = 26
    static let pieceBytes = 256 << 10
    static let tagBytes = 16
    static let largest = 1 << 30

    static let shortestPassphrase = 8

    static func header(salt: Data, iterations: UInt32) -> Data {
        var header = magic
        header.append(version)
        header.append(derivation)
        header.append(contentsOf: withUnsafeBytes(of: iterations.bigEndian) { Data($0) })
        header.append(salt)
        return header
    }

    static func key(_ passphrase: String, salt: Data, iterations: UInt32) throws -> SymmetricKey {
        // The same letters from another keyboard.
        let secret = Data(passphrase.precomposedStringWithCompatibilityMapping.utf8)
        var derived = Data(count: 32)
        let status = derived.withUnsafeMutableBytes { out in
            salt.withUnsafeBytes { salt in
                secret.withUnsafeBytes { secret in
                    CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2), secret.bindMemory(to: CChar.self).baseAddress, secret.count,
                        salt.bindMemory(to: UInt8.self).baseAddress, salt.count, CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), iterations,
                        out.bindMemory(to: UInt8.self).baseAddress, 32
                    )
                }
            }
        }
        guard status == kCCSuccess else { throw Problem.cannotOpen }
        defer { derived.resetBytes(in: 0..<derived.count) }
        return SymmetricKey(data: derived)
    }

    /// Never twice under one key: the salt is new for each file.
    static func nonce(_ number: UInt64) throws -> AES.GCM.Nonce {
        try AES.GCM.Nonce(data: Data(count: 4) + withUnsafeBytes(of: number.bigEndian) { Data($0) })
    }

    static func context(_ header: Data, isLast: Bool) -> Data { header + [isLast ? 1 : 0] }
}

/// Writes a file piece by piece. Nothing unencrypted reaches the disk.
nonisolated final class BackupWriter {
    private let handle: FileHandle
    private let header: Data
    private let key: SymmetricKey
    private var buffer = Data()
    private var number: UInt64 = 0

    init(to url: URL, passphrase: String, iterations: UInt32 = BackupFile.iterations) throws {
        var salt = Data(count: BackupFile.saltBytes)
        for index in salt.indices { salt[index] = UInt8.random(in: 0...255) } // SystemRandomNumberGenerator
        header = BackupFile.header(salt: salt, iterations: iterations)
        key = try BackupFile.key(passphrase, salt: salt, iterations: iterations)
        guard FileManager.default.createFile(atPath: url.path, contents: nil, attributes: [.protectionKey: FileProtectionType.complete]) else { throw BackupFile.Problem.cannotWrite }
        handle = try FileHandle(forWritingTo: url)
        try handle.write(contentsOf: header)
    }

    func write(_ line: Data) throws {
        buffer.append(line)
        buffer.append(0x0A)
        while buffer.count > BackupFile.pieceBytes {
            try seal(buffer.prefix(BackupFile.pieceBytes), isLast: false)
            buffer = Data(buffer.dropFirst(BackupFile.pieceBytes))
        }
    }

    func finish() throws {
        try seal(buffer, isLast: true)
        buffer = Data()
        try handle.close()
    }

    private func seal(_ plain: Data, isLast: Bool) throws {
        let box = try AES.GCM.seal(plain, using: key, nonce: BackupFile.nonce(number), authenticating: BackupFile.context(header, isLast: isLast))
        number += 1
        let sealed = box.ciphertext + box.tag
        try handle.write(contentsOf: withUnsafeBytes(of: UInt32(sealed.count).bigEndian) { Data($0) } + sealed)
    }
}

/// Reads a file piece by piece, line by line.
nonisolated struct BackupReader {
    let url: URL
    private let header: Data
    private let key: SymmetricKey

    init(_ url: URL, passphrase: String) throws {
        self.url = url
        let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? Int) ?? 0
        guard size <= BackupFile.largest else { throw BackupFile.Problem.tooLarge }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        guard let header = try handle.read(upToCount: BackupFile.headerBytes), header.count == BackupFile.headerBytes, header.prefix(4) == BackupFile.magic else { throw BackupFile.Problem.notOurs }
        guard header[4] == BackupFile.version, header[5] == BackupFile.derivation else { throw BackupFile.Problem.tooNew }
        let iterations = header[6..<10].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        guard BackupFile.readableIterations.contains(iterations) else { throw BackupFile.Problem.notOurs }
        self.header = header
        key = try BackupFile.key(passphrase, salt: Data(header[10..<26]), iterations: iterations)
    }

    /// Every line, in order. Throws at the first piece that is not as it was written; what came before was.
    func lines(_ body: (Data) async throws -> Void) async throws {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        let end = try handle.seekToEnd()
        var position = UInt64(BackupFile.headerBytes)
        try handle.seek(toOffset: position)
        var rest = Data()
        var number: UInt64 = 0
        var isLast = false
        while !isLast {
            try Task.checkCancellation()
            guard let size = try handle.read(upToCount: 4), size.count == 4 else { throw BackupFile.Problem.cannotOpen }
            let count = Int(size.reduce(UInt32(0)) { $0 << 8 | UInt32($1) })
            guard (BackupFile.tagBytes...BackupFile.pieceBytes + BackupFile.tagBytes).contains(count),
                  let sealed = try handle.read(upToCount: count), sealed.count == count else { throw BackupFile.Problem.cannotOpen }
            let box = try AES.GCM.SealedBox(nonce: BackupFile.nonce(number), ciphertext: sealed.dropLast(BackupFile.tagBytes), tag: sealed.suffix(BackupFile.tagBytes))
            number += 1
            position += 4 + UInt64(count)
            let isEnd = position == end
            do {
                // Where the file ends, its last piece must be.
                rest += try AES.GCM.open(box, using: key, authenticating: BackupFile.context(header, isLast: isEnd))
            } catch {
                throw BackupFile.Problem.cannotOpen
            }
            isLast = isEnd
            var start = rest.startIndex
            while let newline = rest[start...].firstIndex(of: 0x0A) {
                try await body(Data(rest[start..<newline]))
                start = newline + 1
            }
            rest = Data(rest[start...])
        }
        guard rest.isEmpty else { throw BackupFile.Problem.damaged }
    }
}
