import Foundation

/// Length-prefixed framing for stream transports (L2CAP, sockets): `length (4, big-endian) || record`.
public enum Framing {
    /// Largest record a frame may carry: 1 MiB.
    public static let maxRecordLength = 1 << 20

    /// Prefixes `record` with its 4-byte big-endian length.
    public static func frame(_ record: Data) throws -> Data {
        guard !record.isEmpty else { throw SimBridgeError.emptyFrame }
        guard record.count <= maxRecordLength else { throw SimBridgeError.frameTooLarge }
        var frame = Data(capacity: 4 + record.count)
        Swift.withUnsafeBytes(of: UInt32(record.count).bigEndian) { frame.append(contentsOf: $0) }
        frame.append(record)
        return frame
    }
}

/// Reassembles messages from a byte stream framed with ``Framing``.
///
/// Feed bytes as they arrive; complete messages come back in order. A frame longer than ``maxLength`` throws
/// ``SimBridgeError/frameTooLarge``, an empty one ``SimBridgeError/emptyFrame``, and the decoder stays failed.
public struct FrameDecoder: Sendable {
    /// Largest message accepted. May be raised between calls to ``next()`` (handshake complete).
    public var maxLength: Int
    private var buffer = Data()
    private var offset = 0
    private var failed = false

    public init(maxLength: Int = Framing.maxRecordLength) {
        self.maxLength = min(maxLength, Framing.maxRecordLength)
    }

    /// Appends `bytes` and returns every message completed by them.
    public mutating func append(_ bytes: Data) throws -> [Data] {
        try feed(bytes)
        var messages: [Data] = []
        while let message = try next() { messages.append(message) }
        return messages
    }

    /// Appends `bytes` without decoding; call ``next()`` until it returns nil.
    public mutating func feed(_ bytes: Data) throws {
        guard !failed else { throw SimBridgeError.invalidState }
        if offset > 0 {
            buffer = buffer.bytes(from: offset)
            offset = 0
        }
        buffer.append(bytes)
    }

    /// The next complete message, if any.
    public mutating func next() throws -> Data? {
        guard !failed else { throw SimBridgeError.invalidState }
        guard buffer.count - offset >= 4 else { return nil }
        let length = Int(buffer.readBigEndian(offset: offset, length: 4))
        guard length > 0, length <= maxLength else {
            failed = true
            buffer = Data()
            offset = 0
            throw length == 0 ? SimBridgeError.emptyFrame : SimBridgeError.frameTooLarge
        }
        guard buffer.count - offset - 4 >= length else { return nil }
        defer { offset += 4 + length }
        return buffer.bytes(at: offset + 4, length)
    }
}
