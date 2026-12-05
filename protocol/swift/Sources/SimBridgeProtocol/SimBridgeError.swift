/// Errors thrown by the SimBridge protocol library.
///
/// The cases exist for logging and tests only. On the wire every failure is handled the same way:
/// close the connection without sending any detail to the peer.
public enum SimBridgeError: Error, Sendable, Equatable {
    /// A handshake message has the wrong length or type byte.
    case malformedMessage
    /// ClientHello or ServerHello carries a protocol version other than 1.
    case unsupportedVersion
    /// ClientHello carries a mode other than pair (0x01) or resume (0x02).
    case unsupportedMode
    /// A public key is not a 65-byte SEC1 uncompressed P-256 point on the curve.
    case invalidPublicKey
    /// A caller-supplied value has the wrong size or does not fit the handshake mode.
    case invalidArgument
    /// Resume mode: the initiator's static key is not paired. Close without replying.
    case unknownInitiator
    /// Pair mode: no unexpired pairing secret exists. Close without replying.
    case pairingUnavailable
    /// The peer's Finished MAC did not verify.
    case authenticationFailed
    /// A method was called out of order, or after an earlier failure.
    case invalidState
    /// A record is shorter than type + counter + tag.
    case malformedRecord
    /// A record's type is not allowed on this channel.
    case unexpectedRecordType
    /// A record's counter is not exactly the next expected value.
    case unexpectedCounter
    /// A record's AES-GCM tag did not verify.
    case recordAuthenticationFailed
    /// The record counter for this direction is used up; reconnect to re-key.
    case counterExhausted
    /// A stream frame announces a record longer than the maximum.
    case frameTooLarge
    /// A stream frame has length 0.
    case emptyFrame
    /// Too many requests are waiting for a reply.
    case tooManyRequests
    /// The Secure Enclave is not available on this device.
    case secureEnclaveUnavailable
}
