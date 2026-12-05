import Foundation

/// Limits and constants of transport.md.
public enum TransportLimits {
    /// Largest message before the handshake is complete.
    public static let maxHandshakeMessage = 1024
    /// Largest message afterwards on streams.
    public static let maxMessage = 1 << 20
    /// Largest message afterwards on GATT: a larger one could take longer than ``idleTimeout``.
    public static let maxGattMessage = 1 << 16
    /// The handshake must complete within this time of connecting.
    public static let handshakeTimeout: Duration = .seconds(10)
    /// Both sides send Ping on a control session idle for this long.
    public static let pingInterval: Duration = .seconds(15)
    /// Either side closes when nothing valid was received on a control session for this long.
    public static let idleTimeout: Duration = .seconds(45)
}

/// BLE identifiers of transport.md.
public enum BLEIdentifiers {
    public static let service = UUID(uuidString: "DB199043-95B1-4520-A3F4-E9A7EAFC90E2")!
    public static let info = UUID(uuidString: "65B3ABD4-74AA-4AB0-9AFF-1A6279BF132A")!
    public static let rx = UUID(uuidString: "12E4B6BC-7F9D-450E-A2CE-FC325BCC2409")!
    public static let tx = UUID(uuidString: "193FCBEA-68DA-472A-BAF9-CB0051DAFA27")!
}

/// The value of the INFO characteristic: `version=0x01 (1) || audio PSM (2, BE, 0 = none)`.
public struct BLEInfo: Sendable, Equatable {
    /// PSM of the audio L2CAP channel, nil when the phone offers none.
    public let audioPSM: UInt16?

    /// Parses the characteristic value; exactly 3 bytes, version 1.
    public init(value: Data) throws {
        guard let version = value.first else { throw TransportError.malformedInfo }
        guard version == 0x01 else { throw TransportError.unsupportedVersion }
        guard value.count == 3 else { throw TransportError.malformedInfo }
        let psm = UInt16(value.readBigEndian(offset: 1, length: 2))
        audioPSM = psm == 0 ? nil : psm
    }
}

/// First byte I sends on a stream connection (TCP or L2CAP).
public enum StreamPreface: UInt8, Sendable, CaseIterable {
    case control = 0x43
    case audio = 0x41

    public init(channel: Channel) {
        self = channel == .control ? .control : .audio
    }

    public var channel: Channel { self == .control ? .control : .audio }

    /// Parses the preface byte; any other value must close the connection.
    public init(byte: UInt8) throws {
        guard let preface = StreamPreface(rawValue: byte) else { throw TransportError.badPreface }
        self = preface
    }
}

/// Violations of transport.md. For logging and tests only; on the wire the connection just closes.
public enum TransportError: Error, Sendable, Equatable {
    /// A fragment is too short for its header.
    case malformedFragment
    /// A fragment's sequence number is not the next expected one.
    case wrongSequence
    /// FIRST arrived inside an unfinished message.
    case unexpectedFirst
    /// A continuation arrived without FIRST.
    case missingFirst
    /// A fragment carries no payload.
    case emptyPayload
    /// The total length is 0 or above the limit.
    case badTotalLength
    /// More payload bytes than the announced total.
    case tooManyBytes
    /// LAST without completing the total, or missing when the total is complete.
    case badLast
    /// The unknown first byte of a stream connection.
    case badPreface
    /// INFO is not 3 bytes.
    case malformedInfo
    /// INFO carries a version other than 1.
    case unsupportedVersion
    /// A message to send is empty or above the limit.
    case badMessageLength
    /// The phone has ended the session; the connection must be replaced.
    case reset
    /// The decoder failed earlier; the connection must be closed.
    case closed
}
