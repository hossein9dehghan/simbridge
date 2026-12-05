import CryptoKit
import Foundation

/// Why a session ended. For state and tests only; the peer is never told.
public enum SessionCloseReason: Error, Sendable, Equatable {
    /// The handshake did not complete in time.
    case handshakeTimeout
    /// Nothing was received for too long.
    case idleTimeout
    /// The peer is not the paired phone, or the pairing secret does not match.
    case authenticationFailed
    /// The peer broke crypto.md or transport.md.
    case protocolViolation
    /// The peer closed the connection, or it broke.
    case transportClosed
    /// The phone said that it has ended the session, and the connection was still up.
    case reset
    /// Asked whether it is there, the phone did not answer in time.
    case unresponsive
    /// This side closed it.
    case closedLocally
}

/// The iPhone side of one connection: handshake, records, limits, timeouts, ping and request matching.
///
/// Pure state machine. The caller feeds received chunks and the current time and executes the
/// returned events in order. `now` is any monotonic time that keeps counting while the device sleeps.
/// After `.closed` the instance is dead: every call returns nothing or throws.
public struct InitiatorSession: Sendable {
    public enum Event: Sendable, Equatable {
        /// Write this chunk to the connection: one ATT value, or stream bytes.
        case write(Data)
        /// The phone is authenticated and records may flow.
        case established
        /// First authenticated record from the phone. In pair mode it proves the phone stored our key.
        case confirmed
        /// A control message that is not a reply to a waiting request: an unsolicited one, or the first reply
        /// to a message that was sent without waiting.
        case received(SBEnvelope)
        /// The reply to the request with this id.
        case reply(UInt64, SBEnvelope)
        /// No reply arrived in time.
        case requestTimedOut(UInt64)
        /// The answer to a Ping.
        case pong(UInt64)
        /// A decrypted audio frame.
        case audioFrame(Data)
        /// Close the connection now.
        case closed(SessionCloseReason)
    }

    /// Who to connect to and how to authenticate.
    public struct Credentials: Sendable, CustomReflectable, CustomStringConvertible {
        public let staticKey: any StaticKeyAgreement
        public let responderStaticKey: Data
        /// Non-nil selects pair mode.
        public let pairingSecret: Data?

        public init(staticKey: any StaticKeyAgreement, responderStaticKey: Data, pairingSecret: Data? = nil) {
            self.staticKey = staticKey
            self.responderStaticKey = responderStaticKey
            self.pairingSecret = pairingSecret
        }

        public var description: String { "Credentials(redacted)" }
        public var customMirror: Mirror { Mirror(self, children: [:]) }
    }

    private enum State: Sendable {
        case idle
        case awaitingServerHello(Initiator)
        case awaitingServerFinished(Initiator)
        case established(Session)
        case closed
    }

    private let channel: Channel
    private let framing: LinkFraming
    private let credentials: Credentials
    private let handshakeDeadline: Duration
    private var codec: MessageCodec
    private var state = State.idle
    private var requests = RequestTracker()
    private var confirmed = false
    private var establishedAt: Duration = .zero
    private var lastReceived: Duration
    private var lastSent: Duration
    private var lastPing: Duration?
    /// What the phone can do beyond version 1, as its last Pong said.
    public private(set) var features: PhoneFeatures = []

    /// - Parameter connectedAt: When the connection was made; the handshake timeout counts from here.
    /// Throws ``SimBridgeError/invalidArgument`` for a combination the spec forbids
    /// (audio over GATT, control over L2CAP, pair mode on audio) and for a GATT limit below 20.
    public init(
        channel: Channel = .control,
        framing: LinkFraming,
        credentials: Credentials,
        connectedAt: Duration
    ) throws {
        switch channel {
        case .audio:
            guard framing.isStream, credentials.pairingSecret == nil else { throw SimBridgeError.invalidArgument }
        case .control:
            guard framing != .l2cap else { throw SimBridgeError.invalidArgument }
        }
        self.channel = channel
        self.framing = framing
        self.credentials = credentials
        self.codec = try MessageCodec(framing: framing)
        self.handshakeDeadline = connectedAt + TransportLimits.handshakeTimeout
        self.lastReceived = connectedAt
        self.lastSent = connectedAt
    }

    public var isEstablished: Bool {
        if case .established = state { return true }
        return false
    }

    public var isClosed: Bool {
        if case .closed = state { return true }
        return false
    }

    /// When ``tick(now:)`` must be called next, nil if nothing is pending.
    public var nextDeadline: Duration? {
        switch state {
        case .idle, .awaitingServerHello, .awaitingServerFinished:
            return handshakeDeadline
        case .established:
            guard channel == .control else { return nil }
            // GATT: the link layer notices a loss, and nothing may depend on a timer while the phones sleep.
            guard watchesSilence else { return [confirmed ? nil : confirmDeadline, requests.nextDeadline].compactMap { $0 }.min() }
            let idle = lastReceived + TransportLimits.idleTimeout
            return [pingDue, idle, requests.nextDeadline].compactMap { $0 }.min()
        case .closed:
            return nil
        }
    }

    /// Sends the stream preface and ClientHello. Call once.
    public mutating func start(now: Duration) -> [Event] {
        guard case .idle = state else { return isClosed ? [] : close(.protocolViolation) }
        guard now < handshakeDeadline else { return close(.handshakeTimeout) }
        do {
            var initiator = try Initiator(
                mode: credentials.pairingSecret == nil ? .resume : .pair,
                staticKey: credentials.staticKey,
                responderStaticKey: credentials.responderStaticKey,
                pairingSecret: credentials.pairingSecret
            )
            var chunks = try codec.encode(initiator.makeClientHello())
            if framing.isStream {
                chunks[0] = Data([StreamPreface(channel: channel).rawValue]) + chunks[0]
            }
            state = .awaitingServerHello(initiator)
            return chunks.map(Event.write)
        } catch {
            return close(.protocolViolation)
        }
    }

    /// Processes one received chunk: one notification value, or any piece of the stream.
    public mutating func receive(_ chunk: Data, now: Duration) -> [Event] {
        if isClosed { return [] }
        if case .idle = state { return close(.protocolViolation) }
        // On BLE what arrived is handled first: a deadline may have passed while nobody could run.
        if framing.isStream, let timeout = checkTimeouts(now: now) { return close(timeout) }
        var events: [Event] = []
        do {
            try codec.feed(chunk)
            while let message = try codec.next() {
                try process(message, now: now, events: &events)
                if isClosed { return events }
            }
        } catch SimBridgeError.authenticationFailed {
            events += close(.authenticationFailed)
        } catch TransportError.reset {
            events += close(.reset)
        } catch {
            events += close(.protocolViolation)
        }
        return events
    }

    /// Runs whatever is due at `now`: timeouts, ping, request expiry.
    public mutating func tick(now: Duration) -> [Event] {
        if isClosed { return [] }
        if let timeout = checkTimeouts(now: now) { return close(timeout) }
        guard channel == .control, isEstablished else { return [] }
        var events: [Event] = requests.expire(now: now).map(Event.requestTimedOut)
        if watchesSilence, pingDue <= now {
            lastPing = now
            var ping = SBEnvelope()
            ping.requestID = requests.allocateID()
            ping.ping = Self.ping(at: now)
            do { events += try seal(ping, now: now) } catch { events += close(.protocolViolation) }
        }
        return events
    }

    /// Seals a control message. The request id is assigned here; `in_reply_to` is kept.
    /// With `replyWithin`, the id is tracked and ends in `.reply` or `.requestTimedOut`.
    public mutating func send(
        _ envelope: SBEnvelope,
        replyWithin timeout: Duration? = nil,
        now: Duration
    ) throws -> (id: UInt64, events: [Event]) {
        guard channel == .control, isEstablished else { throw SimBridgeError.invalidState }
        if timeout != nil, requests.isFull { throw SimBridgeError.tooManyRequests }
        var envelope = envelope
        envelope.requestID = requests.allocateID()
        let events = try seal(envelope, now: now)
        if let timeout {
            requests.expectReply(to: envelope.requestID, by: now + timeout)
        } else if envelope.inReplyTo == 0 {
            requests.sentWithoutWaiting(envelope.requestID)
        }
        return (envelope.requestID, events)
    }

    /// Asks for a sign of life now: `.pong` with this id answers it.
    /// - Parameter use: This session is the active one from now on (transport.md). Only towards a phone that knows it.
    public mutating func ping(use: Bool = false, now: Duration) throws -> (id: UInt64, events: [Event]) {
        guard channel == .control, case .established = state else { throw SimBridgeError.invalidState }
        lastPing = now
        var ping = SBEnvelope()
        ping.requestID = requests.allocateID()
        ping.ping = Self.ping(at: now)
        ping.ping.use = use
        return (ping.requestID, try seal(ping, now: now))
    }

    /// Seals an audio frame.
    public mutating func sendAudio(_ frame: Data) throws -> [Event] {
        guard channel == .audio, case .established(let session) = state else { throw SimBridgeError.invalidState }
        try checkRecordSize(frame.count)
        return try codec.encode(session.sealer(for: .audio).seal(frame)).map(Event.write)
    }

    /// The caller gave up waiting for this reply.
    public mutating func cancelRequest(_ id: UInt64) {
        requests.cancel(id)
    }

    /// Ends the session, for example because the connection broke.
    public mutating func close(_ reason: SessionCloseReason) -> [Event] {
        guard !isClosed else { return [] }
        state = .closed
        return [.closed(reason)]
    }

    // MARK: - Internals

    private var pingDue: Duration {
        let quiet = min(lastSent, lastReceived) + TransportLimits.pingInterval
        guard let lastPing else { return quiet }
        return max(quiet, lastPing + TransportLimits.pingInterval)
    }

    private static func ping(at now: Duration) -> SBPing {
        var ping = SBPing()
        ping.sentAtMs = UInt64(max(0, now / .milliseconds(1)))
        return ping
    }

    private func checkTimeouts(now: Duration) -> SessionCloseReason? {
        switch state {
        case .idle, .awaitingServerHello, .awaitingServerFinished:
            now >= handshakeDeadline ? .handshakeTimeout : nil
        case .established where !confirmed && !watchesSilence && channel == .control:
            // The phone may have refused ClientFinished, or its answer got lost.
            now >= confirmDeadline ? .handshakeTimeout : nil
        case .established:
            watchesSilence && now >= lastReceived + TransportLimits.idleTimeout ? .idleTimeout : nil
        case .closed:
            nil
        }
    }

    private var confirmDeadline: Duration { establishedAt + TransportLimits.handshakeTimeout }

    /// transport.md: pings and the idle limit exist on TCP only.
    private var watchesSilence: Bool { channel == .control && framing == .tcp }

    private mutating func process(_ message: Data, now: Duration, events: inout [Event]) throws {
        switch state {
        case .idle, .closed:
            throw SimBridgeError.invalidState
        case .awaitingServerHello(var initiator):
            try initiator.receiveServerHello(message)
            state = .awaitingServerFinished(initiator)
        case .awaitingServerFinished(var initiator):
            let (clientFinished, session) = try initiator.receiveServerFinished(message)
            let chunks = try codec.encode(clientFinished)
            codec.handshakeCompleted()
            state = .established(session)
            establishedAt = now
            lastSent = now
            lastReceived = now
            events += chunks.map(Event.write)
            events.append(.established)
            if channel == .control {
                // Ask for a record right away: it proves that the phone accepted ClientFinished.
                lastPing = now
                var ping = SBEnvelope()
                ping.requestID = requests.allocateID()
                ping.ping = Self.ping(at: now)
                events += try seal(ping, now: now)
            }
        case .established(let session):
            try process(record: message, session: session, now: now, events: &events)
        }
    }

    private mutating func process(record: Data, session: Session, now: Duration, events: inout [Event]) throws {
        let opener = session.opener(for: channel)
        guard channel == .control else {
            let frame = try opener.open(record)
            accepted(now: now, events: &events)
            events.append(.audioFrame(frame))
            return
        }
        let envelope = try opener.openEnvelope(record)
        accepted(now: now, events: &events)
        if envelope.requestID == 0, envelope.inReplyTo == 0 {
            // Never answer an Error with an Error.
            if case .error = envelope.payload { return }
            var error = SBEnvelope()
            error.requestID = requests.allocateID()
            error.error.code = .invalidArgument
            events += try seal(error, now: now)
            return
        }
        switch envelope.payload {
        case .ping(let ping):
            var pong = SBEnvelope()
            pong.requestID = requests.allocateID()
            pong.inReplyTo = envelope.requestID
            pong.pong.pingSentAtMs = ping.sentAtMs
            events += try seal(pong, now: now)
        case .pong(let pong):
            features = PhoneFeatures(rawValue: pong.features)
            events.append(.pong(envelope.inReplyTo))
        default:
            if envelope.inReplyTo != 0 {
                switch requests.reply(to: envelope.inReplyTo) {
                case .awaited: events.append(.reply(envelope.inReplyTo, envelope))
                case .unawaited where envelope.payload != nil: events.append(.received(envelope))
                // Late, a duplicate, or nothing this side ever sent.
                case .unawaited, nil: break
                }
            } else if envelope.payload != nil {
                events.append(.received(envelope))
            } else {
                // A payload kind this version does not know. Without an answer R would wait for one, and end the session over it.
                var error = SBEnvelope()
                error.requestID = requests.allocateID()
                error.inReplyTo = envelope.requestID
                error.error.code = .unsupported
                events += try seal(error, now: now)
            }
        }
    }

    /// Only valid records count as a sign of life.
    private mutating func accepted(now: Duration, events: inout [Event]) {
        lastReceived = now
        guard !confirmed else { return }
        confirmed = true
        events.append(.confirmed)
    }

    private mutating func seal(_ envelope: SBEnvelope, now: Duration) throws -> [Event] {
        guard case .established(let session) = state else { throw SimBridgeError.invalidState }
        let plaintext: Data = try envelope.serializedBytes()
        // Before sealing: a sealed record that is never sent would leave a gap in the counters.
        try checkRecordSize(plaintext.count)
        let chunks = try codec.encode(session.sealer(for: .control).seal(plaintext))
        lastSent = now
        return chunks.map(Event.write)
    }

    private func checkRecordSize(_ plaintextLength: Int) throws {
        guard plaintextLength + RecordWire.minimumLength <= codec.maxMessage else {
            throw SimBridgeError.frameTooLarge
        }
    }
}

/// What a phone says in every Pong (transport.md).
public struct PhoneFeatures: OptionSet, Sendable {
    public let rawValue: UInt32
    public init(rawValue: UInt32) { self.rawValue = rawValue }

    /// Sound on two ways at once (audio.md).
    public static let twoWays = PhoneFeatures(rawValue: 1)
    /// Ping.use.
    public static let use = PhoneFeatures(rawValue: 2)
}
