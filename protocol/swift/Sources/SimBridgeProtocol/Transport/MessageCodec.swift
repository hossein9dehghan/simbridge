import Foundation

/// How a connection carries messages.
public enum LinkFraming: Sendable, Equatable {
    /// GATT RX/TX with fragments of at most `limit` bytes.
    case gatt(limit: Int)
    /// A TCP connection with a preface byte and length framing.
    case tcp
    /// An L2CAP channel with a preface byte and length framing.
    case l2cap

    var isStream: Bool {
        switch self {
        case .gatt: false
        case .tcp, .l2cap: true
        }
    }
}

/// Converts between messages and the chunks of one connection (one ATT value, or a piece of a stream).
struct MessageCodec: Sendable {
    /// Largest message once the handshake is complete.
    let maxMessage: Int
    /// Nil on streams.
    private var fragmenter: Fragmenter?
    private var reassembler = Reassembler(maxMessageLength: TransportLimits.maxHandshakeMessage)
    private var decoder = FrameDecoder(maxLength: TransportLimits.maxHandshakeMessage)
    /// GATT: the message completed by the last fragment.
    private var ready: Data?

    init(framing: LinkFraming) throws {
        if case .gatt(let limit) = framing {
            fragmenter = try Fragmenter(limit: limit)
            maxMessage = TransportLimits.maxGattMessage
        } else {
            maxMessage = TransportLimits.maxMessage
        }
    }

    /// Switches to the limit that applies once the handshake is complete.
    mutating func handshakeCompleted() {
        reassembler.maxMessageLength = maxMessage
        decoder.maxLength = maxMessage
    }

    mutating func encode(_ message: Data) throws -> [Data] {
        guard !message.isEmpty, message.count <= maxMessage else { throw TransportError.badMessageLength }
        if let fragments = try fragmenter?.fragments(of: message) { return fragments }
        return [try Framing.frame(message)]
    }

    /// Takes in one received chunk; then call ``next()`` until it returns nil.
    mutating func feed(_ chunk: Data) throws {
        if fragmenter != nil {
            ready = try reassembler.append(chunk)
        } else {
            try decoder.feed(chunk)
        }
    }

    mutating func next() throws -> Data? {
        guard fragmenter != nil else { return try decoder.next() }
        defer { ready = nil }
        return ready
    }
}
