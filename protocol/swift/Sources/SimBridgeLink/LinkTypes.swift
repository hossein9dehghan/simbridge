import Foundation
import SimBridgeProtocol

/// Errors of the link layer. They never carry message content, numbers or keys.
public enum LinkError: Error, Sendable, Equatable {
    /// No authenticated session right now.
    case notConnected
    /// The session ended before the reply arrived. The phone may or may not have acted on the request.
    case connectionLost
    /// No reply in time. The phone may or may not have acted on the request.
    case timedOut
    /// The phone answered the request with an Error message.
    case remote(SBError.Code)
    /// The message is larger than a record may be.
    case messageTooLarge
    /// Too much unsent data, or too many requests waiting.
    case busy
    /// A phone is already paired; unpair first.
    case alreadyPaired
    /// Another pairing is running.
    case pairingInProgress
    /// The scanned code is not a valid pairing code.
    case invalidPairingCode
    /// The scanned code needs a newer app.
    case unsupportedPairingCode
    /// Not used any more: only the phone decides that a code is too old, and then pairing fails.
    case expiredPairingCode
    /// Pairing did not finish in time, or was cancelled.
    case pairingFailed
    /// The Keychain is not readable before the first unlock after a restart.
    case deviceLocked
    /// The Keychain or the Secure Enclave failed.
    case storage(OSStatus)
    /// The Secure Enclave is missing or refused the operation.
    case secureEnclave
    /// The transport broke or the operation is not possible on it.
    case transport
    /// This phone offers no audio channel on the current transport, or refused it.
    case audioUnavailable
}

public enum BluetoothAvailability: Sendable, Equatable {
    case unknown, ready, poweredOff, unauthorized, unsupported
}

public enum WifiAvailability: Sendable, Equatable {
    case unknown, ready
    /// The user denied Local Network access.
    case denied
}

/// What the app shows about the connection.
public struct LinkState: Sendable, Equatable {
    public enum Phase: Sendable, Equatable {
        /// Not started.
        case stopped
        /// Paired data is not readable until the device is unlocked for the first time after a restart.
        case locked
        case unpaired
        /// Looking for the phone, or waiting before the next attempt.
        case searching
        /// Connected to a candidate, authenticating it.
        case connecting(TransportKind)
        /// The phone answered on an authenticated session; this is the active one.
        case connected(TransportKind)
    }

    public var phase: Phase = .stopped
    /// Grows with every session; which one is active now, nil without one. A lost connection can be replaced so fast that nothing
    /// else shows it.
    public var activeSession: UInt64?
    /// The session over Wi-Fi, active or not: files stay there while messages are on Bluetooth (files.md).
    public var wifiSession: UInt64?
    /// Transports with a usable session; the one that is not active is the standby.
    public var open: Set<TransportKind> = []
    /// True from ``LinkClient/pair(with:timeout:)`` until it returns.
    public var isPairing = false
    public var bluetooth: BluetoothAvailability = .unknown
    public var wifi: WifiAvailability = .unknown
    public var mode = ConnectionMode.automatic
    /// While Wi-Fi is looked for and does not work.
    public var wifiProblem: WifiProblem?
    /// A VPN takes part in this iPhone's connections. Only then can it be a reason for ``wifiProblem``.
    public var hasTunnel = false
    /// Where the sound of a call goes, and why; nil without any.
    public var sound: SoundWay?
}

/// A message from the phone.
public struct IncomingEnvelope: Sendable {
    public let envelope: SBEnvelope
    /// The session it came on; larger for a session that opened later. For `CallTracker`: CallStates come on every session.
    public let session: UInt64
    /// The transport it came on.
    public let transport: TransportKind
    let acknowledgement: (@Sendable () async -> Void)?
    var refusal: (@Sendable (SBError.Code) async -> Void)?
    /// Set for FilePull, the one request of the phone that the app answers.
    var answer: (@Sendable (SBEnvelope) async -> Void)?

    /// SmsReceived, SmsStatus, and pages of the call log and contacts that were not asked for: the phone repeats them until
    /// ``acknowledge()`` was called, and ends a Bluetooth session that leaves one without an answer for 20 s.
    public var needsAcknowledgement: Bool { acknowledgement != nil }

    /// Answers with an Error instead: handled, and not sent again. Does nothing where no answer is expected.
    public func refuse(_ code: SBError.Code) async { await refusal?(code) }

    /// FilePull only, and ``refuse(_:)`` instead if there is nothing to give: the answer goes back on the session that the request came on.
    public var needsReply: Bool { answer != nil }
    public func reply(_ envelope: SBEnvelope) async { await answer?(envelope) }

    /// Call once the message is stored. Repeats are recognized and never delivered twice in one run of the app;
    /// after a relaunch the same message can arrive again, so store SmsReceived by `SmsMessage.id` and `dateMs`
    /// (Android may reuse the id of a deleted message).
    /// Does nothing for other messages.
    public func acknowledge() async { await acknowledgement?() }
}

/// A peer to try: which BLE peripheral or which Wi-Fi advertisement.
enum Candidate: Hashable, Sendable {
    case peripheral(UUID)
    case service(String)
}

/// One open connection, before any authentication. Carries chunks: ATT values or stream bytes.
protocol LinkTransport: Sendable {
    var kind: TransportKind { get }
    var framing: LinkFraming { get }
    var candidate: Candidate { get }
    /// When connecting succeeded (BLE) or started (TCP); the handshake timeout counts from here.
    var connectedAt: Duration { get }
    /// The next chunk, nil once the connection is closed. One caller at a time.
    func receive() async throws -> Data?
    /// Returns when the next chunk may be written. One caller at a time.
    func write(_ chunk: Data) async throws
    func close()
    /// The phone at the other end is ours. At once: the connection may be lost before anything that is queued has run.
    func authenticated()
    /// How strong the phone is heard, in dBm. Nil where nobody can tell.
    func signal() async -> Int?
    /// Opens the matching stream connection for audio.
    func openAudio() async throws -> any LinkTransport
    /// Written, but not known to have arrived. 0 where the transport cannot tell.
    var unacknowledgedBytes: Int { get }
}

extension LinkTransport {
    var unacknowledgedBytes: Int { 0 }
    func authenticated() {}
    func signal() async -> Int? { nil }
}

/// Finds the phone and opens connections of one kind.
protocol LinkConnector: Sendable {
    /// Waits until a candidate is connected. Cancel the task to stop.
    func connect() async throws -> any LinkTransport
    /// The candidate did not authenticate; try others first.
    func penalize(_ candidate: Candidate) async
    /// The candidate authenticated.
    func forgive(_ candidate: Candidate) async
}
