import Foundation
@testable import SimBridgeProtocol

/// The Android side of one connection, for tests: framing, the Swift Responder, records.
/// Shared with SimBridgeLinkTests through a symbolic link.
struct PhoneSide {
    struct Output {
        var chunks: [Data] = []
        var envelopes: [SBEnvelope] = []
        var audio: [Data] = []
        var established = false
    }

    let framing: LinkFraming
    let paired: Set<Data>
    let secret: Data?
    private(set) var preface: StreamPreface?
    private(set) var session: Session?
    private(set) var initiatorKey: Data?
    private var codec: MessageCodec
    private var responder: Responder
    private var helloSeen = false

    init(
        framing: LinkFraming,
        staticKey: any StaticKeyAgreement = Fixed.responderStatic,
        paired: Set<Data> = [Fixed.initiatorStatic.publicKey],
        secret: Data? = nil
    ) throws {
        self.framing = framing
        self.paired = paired
        self.secret = secret
        codec = try MessageCodec(framing: framing)
        responder = try Responder(staticKey: staticKey)
    }

    var channel: Channel { preface?.channel ?? .control }

    mutating func receive(_ chunk: Data) throws -> Output {
        var output = Output()
        var chunk = chunk
        if framing != .tcp, framing != .l2cap {
            // GATT has no preface.
        } else if preface == nil, let byte = chunk.first {
            let parsed = try StreamPreface(byte: byte)
            // Control is GATT on BLE.
            guard framing != .l2cap || parsed == .audio else { throw TransportError.badPreface }
            preface = parsed
            chunk = Data(chunk.dropFirst())
        }
        guard !chunk.isEmpty else { return output }
        try codec.feed(chunk)
        while let message = try codec.next() {
            if let session {
                let plaintext = try session.opener(for: channel).open(message)
                if channel == .control {
                    output.envelopes.append(try SBEnvelope(serializedBytes: plaintext))
                } else {
                    output.audio.append(plaintext)
                }
            } else if !helloSeen {
                helloSeen = true
                let (hello, finished) = try responder.receiveClientHello(
                    message, pairedInitiatorKeys: paired, pairingSecret: secret
                )
                output.chunks += try codec.encode(hello) + codec.encode(finished)
            } else {
                session = try responder.receiveClientFinished(message)
                initiatorKey = session?.peerStaticPublicKey
                codec.handshakeCompleted()
                output.established = true
            }
        }
        return output
    }

    /// Any message, framed for this connection.
    mutating func frame(_ message: Data) throws -> [Data] { try codec.encode(message) }

    mutating func seal(_ envelope: SBEnvelope) throws -> [Data] {
        guard let session else { throw SimBridgeError.invalidState }
        return try frame(session.sealer(for: .control).seal(envelope))
    }

    mutating func seal(_ plaintext: Data) throws -> [Data] {
        guard let session else { throw SimBridgeError.invalidState }
        return try frame(session.sealer(for: channel).seal(plaintext))
    }

    /// What a well-behaved phone answers.
    static func answer(to envelope: SBEnvelope) -> SBEnvelope? {
        var reply = SBEnvelope()
        reply.requestID = 1_000_000 + envelope.requestID
        reply.inReplyTo = envelope.requestID
        switch envelope.payload {
        case .ping(let ping): reply.pong.pingSentAtMs = ping.sentAtMs
        case .sendSms: reply.ack = SBAck()
        case .placeCall: reply.error.code = .permissionDenied
        default: return nil
        }
        return reply
    }
}
