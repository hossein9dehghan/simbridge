import Foundation

/// Splits messages into GATT fragments (transport.md, "GATT fragmentation").
///
/// `fragment = header (1) || [total length (4, BE), first fragment only] || payload`.
/// One instance per connection and direction: the sequence number runs across messages.
public struct Fragmenter: Sendable {
    /// Smallest fragment size the spec allows.
    public static let minimumLimit = 20
    /// Largest value an ATT attribute can hold.
    public static let maximumLimit = 512

    static let first: UInt8 = 0x80
    static let last: UInt8 = 0x40
    static let sequenceMask: UInt8 = 0x3f

    /// Largest fragment including its header.
    public let limit: Int
    private var sequence: UInt8

    /// - Parameters:
    ///   - limit: Negotiated ATT value size, at least 20.
    ///   - firstSequence: 0 on a new connection; injectable for tests.
    public init(limit: Int, firstSequence: UInt8 = 0) throws {
        guard limit >= Self.minimumLimit else { throw SimBridgeError.invalidArgument }
        self.limit = limit
        self.sequence = firstSequence & Self.sequenceMask
    }

    /// Returns the fragments of `message`, to be sent in order.
    /// Nothing is consumed when this throws.
    public mutating func fragments(of message: Data) throws -> [Data] {
        guard !message.isEmpty, message.count <= TransportLimits.maxGattMessage else {
            throw TransportError.badMessageLength
        }
        var fragments: [Data] = []
        var offset = 0
        repeat {
            var header = sequence
            let overhead: Int
            if offset == 0 {
                header |= Self.first
                overhead = 5
            } else {
                overhead = 1
            }
            let payloadLength = min(limit - overhead, message.count - offset)
            let isLast = offset + payloadLength == message.count
            if isLast { header |= Self.last }
            var fragment = Data(capacity: overhead + payloadLength)
            fragment.append(header)
            if offset == 0 {
                Swift.withUnsafeBytes(of: UInt32(message.count).bigEndian) { fragment.append(contentsOf: $0) }
            }
            fragment.append(message.bytes(at: offset, payloadLength))
            fragments.append(fragment)
            offset += payloadLength
            sequence = (sequence + 1) & Self.sequenceMask
        } while offset < message.count
        return fragments
    }
}

/// Rebuilds messages from GATT fragments and rejects everything transport.md lists.
///
/// After any error the instance stays closed and every later call throws.
public struct Reassembler: Sendable {
    /// Largest message accepted. Checked when a message starts.
    public var maxMessageLength: Int
    private var expected: UInt8
    private var message: Data?
    private var total = 0
    private var closed = false

    public init(maxMessageLength: Int = TransportLimits.maxHandshakeMessage, firstSequence: UInt8 = 0) {
        self.maxMessageLength = maxMessageLength
        self.expected = firstSequence & Fragmenter.sequenceMask
    }

    /// R has ended the session while the link is up (transport.md). It can never be a fragment: a payload is missing.
    public static let reset = Data([0x00])

    /// Consumes one fragment; returns the message when this fragment completes it.
    public mutating func append(_ fragment: Data) throws -> Data? {
        guard !closed else { throw TransportError.closed }
        do {
            return try consume(fragment)
        } catch {
            closed = true
            message = nil
            throw error
        }
    }

    private mutating func consume(_ fragment: Data) throws -> Data? {
        // Before everything else: it has no place in the sequence.
        if fragment == Self.reset { throw TransportError.reset }
        guard let header = fragment.first else { throw TransportError.malformedFragment }
        guard header & Fragmenter.sequenceMask == expected else { throw TransportError.wrongSequence }
        expected = (expected + 1) & Fragmenter.sequenceMask

        let payload: Data
        if header & Fragmenter.first != 0 {
            guard message == nil else { throw TransportError.unexpectedFirst }
            guard fragment.count >= 5 else { throw TransportError.malformedFragment }
            let length = Int(fragment.readBigEndian(offset: 1, length: 4))
            guard length > 0, length <= maxMessageLength else { throw TransportError.badTotalLength }
            total = length
            message = Data()
            payload = fragment.bytes(from: 5)
        } else {
            guard message != nil else { throw TransportError.missingFirst }
            payload = fragment.bytes(from: 1)
        }
        guard !payload.isEmpty else { throw TransportError.emptyPayload }
        let received = (message?.count ?? 0) + payload.count
        guard received <= total else { throw TransportError.tooManyBytes }
        message?.append(payload)
        let isLast = header & Fragmenter.last != 0
        guard isLast == (received == total) else { throw TransportError.badLast }
        guard isLast else { return nil }
        defer { message = nil }
        return message
    }
}
