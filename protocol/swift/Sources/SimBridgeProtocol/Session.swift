import CryptoKit
import Foundation
import os

/// A logical channel. Each channel has its own key and counter per direction.
public enum Channel: Sendable, CaseIterable {
    /// Protobuf `simbridge.v1.Envelope` records (type 0x10).
    case control
    /// Opus frame records (type 0x20).
    case audio

    /// The only record type allowed on this channel.
    public var recordType: UInt8 {
        switch self {
        case .control: 0x10
        case .audio: 0x20
        }
    }

    var label: String {
        switch self {
        case .control: "control"
        case .audio: "audio"
        }
    }
}

enum Direction: String, Sendable, CaseIterable {
    case i2r
    case r2i
}

enum Role: Sendable {
    case initiator
    case responder

    var outgoing: Direction { self == .initiator ? .i2r : .r2i }
    var incoming: Direction { self == .initiator ? .r2i : .i2r }
}

/// The result of a successful handshake: record sealers and openers for each channel.
///
/// Sealers and openers are shared references; copying a `Session` never duplicates a counter.
/// Any error from an opener means the connection must be closed.
public struct Session: Sendable {
    /// 16-byte session identifier, identical on both sides.
    public let sessionID: Data
    /// The mode the handshake ran in.
    public let mode: HandshakeMode
    /// The peer's static public key (`S_R` on the initiator, `S_I` on the responder).
    public let peerStaticPublicKey: Data

    private let controlSealer: RecordSealer
    private let controlOpener: RecordOpener
    private let audioSealer: RecordSealer
    private let audioOpener: RecordOpener

    init(role: Role, mode: HandshakeMode, peerStaticPublicKey: Data, schedule: KeySchedule) {
        self.sessionID = schedule.sessionID
        self.mode = mode
        self.peerStaticPublicKey = peerStaticPublicKey
        controlSealer = RecordSealer(channel: .control, key: schedule.key(.control, role.outgoing))
        controlOpener = RecordOpener(channel: .control, key: schedule.key(.control, role.incoming))
        audioSealer = RecordSealer(channel: .audio, key: schedule.key(.audio, role.outgoing))
        audioOpener = RecordOpener(channel: .audio, key: schedule.key(.audio, role.incoming))
    }

    /// Seals outgoing records on `channel`.
    public func sealer(for channel: Channel) -> RecordSealer {
        channel == .control ? controlSealer : audioSealer
    }

    /// Opens incoming records on `channel`.
    public func opener(for channel: Channel) -> RecordOpener {
        channel == .control ? controlOpener : audioOpener
    }
}

/// Record layout (crypto.md, "Records").
enum RecordWire {
    static let headerLength = 1 + 8
    static let tagLength = 16
    static let minimumLength = headerLength + tagLength

    static func header(type: UInt8, counter: UInt64) -> Data {
        var header = Data([type])
        header.appendBigEndian(counter)
        return header
    }

    static func nonce(counter: UInt64) throws -> AES.GCM.Nonce {
        var nonce = Data(count: 4)
        nonce.appendBigEndian(counter)
        return try AES.GCM.Nonce(data: nonce)
    }
}

/// Encrypts outgoing records for one channel and direction, numbering them 0, 1, 2, ...
///
/// Thread-safe. Send records in the order they were sealed.
public final class RecordSealer: Sendable {
    /// The channel this sealer belongs to.
    public let channel: Channel
    private let key: SymmetricKey
    /// Next counter to use; nil once the counter space is used up.
    private let nextCounter: OSAllocatedUnfairLock<UInt64?>

    init(channel: Channel, key: Data, firstCounter: UInt64 = 0) {
        self.channel = channel
        self.key = SymmetricKey(data: key)
        self.nextCounter = OSAllocatedUnfairLock(initialState: firstCounter)
    }

    /// Returns the record `type | counter | ciphertext | tag` for `plaintext`.
    /// Throws ``SimBridgeError/counterExhausted`` after 2^64 records; reconnect to re-key.
    public func seal(_ plaintext: Data) throws -> Data {
        let counter = try nextCounter.withLock { next -> UInt64 in
            guard let counter = next else { throw SimBridgeError.counterExhausted }
            next = counter == .max ? nil : counter + 1
            return counter
        }
        var record = RecordWire.header(type: channel.recordType, counter: counter)
        let box = try AES.GCM.seal(plaintext, using: key, nonce: RecordWire.nonce(counter: counter), authenticating: record)
        record.append(box.ciphertext)
        record.append(box.tag)
        return record
    }
}

/// Decrypts incoming records for one channel and direction, accepting only the next counter.
///
/// Thread-safe. After any error the opener stays closed and every later call throws.
public final class RecordOpener: Sendable {
    /// The channel this opener belongs to.
    public let channel: Channel
    private let key: SymmetricKey
    /// Next expected counter; nil once closed by an error or after counter 2^64-1.
    private let expectedCounter: OSAllocatedUnfairLock<UInt64?>

    init(channel: Channel, key: Data, firstCounter: UInt64 = 0) {
        self.channel = channel
        self.key = SymmetricKey(data: key)
        self.expectedCounter = OSAllocatedUnfairLock(initialState: firstCounter)
    }

    /// Verifies and decrypts `record`, returning its plaintext.
    public func open(_ record: Data) throws -> Data {
        try expectedCounter.withLock { expected -> Data in
            guard let counter = expected else { throw SimBridgeError.invalidState }
            do {
                let plaintext = try decrypt(record, counter: counter)
                expected = counter == .max ? nil : counter + 1
                return plaintext
            } catch {
                expected = nil
                throw error
            }
        }
    }

    private func decrypt(_ record: Data, counter: UInt64) throws -> Data {
        guard record.count >= RecordWire.minimumLength else { throw SimBridgeError.malformedRecord }
        guard record.byte(at: 0) == channel.recordType else { throw SimBridgeError.unexpectedRecordType }
        guard record.readBigEndian(offset: 1, length: 8) == counter else { throw SimBridgeError.unexpectedCounter }
        let header = record.bytes(at: 0, RecordWire.headerLength)
        let ciphertextLength = record.count - RecordWire.minimumLength
        do {
            let box = try AES.GCM.SealedBox(
                nonce: RecordWire.nonce(counter: counter),
                ciphertext: record.bytes(at: RecordWire.headerLength, ciphertextLength),
                tag: record.bytes(from: RecordWire.headerLength + ciphertextLength)
            )
            return try AES.GCM.open(box, using: key, authenticating: header)
        } catch {
            throw SimBridgeError.recordAuthenticationFailed
        }
    }
}

extension RecordSealer {
    /// Serializes and seals a control message. Only valid on the control channel.
    public func seal(_ envelope: SBEnvelope) throws -> Data {
        guard channel == .control else { throw SimBridgeError.invalidArgument }
        return try seal(envelope.serializedBytes() as Data)
    }
}

extension RecordOpener {
    /// Opens a control record and parses its `Envelope`. Only valid on the control channel.
    /// A record that verifies but does not parse throws a SwiftProtobuf decoding error.
    public func openEnvelope(_ record: Data) throws -> SBEnvelope {
        guard channel == .control else { throw SimBridgeError.invalidArgument }
        return try SBEnvelope(serializedBytes: open(record))
    }
}
