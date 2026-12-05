import CryptoKit
import Foundation

/// Handshake mode carried in ClientHello.
public enum HandshakeMode: UInt8, Sendable {
    /// First connection after scanning the pairing QR; authenticated by the pairing secret.
    case pair = 0x01
    /// Reconnection of an already paired initiator.
    case resume = 0x02
}

/// Byte layout of the four handshake messages (crypto.md, "Handshake").
enum HandshakeWire {
    static let version: UInt8 = 0x01

    static let clientHelloType: UInt8 = 0x01
    static let serverHelloType: UInt8 = 0x02
    static let serverFinishedType: UInt8 = 0x03
    static let clientFinishedType: UInt8 = 0x04

    static let nonceLength = 32
    static let macLength = 32
    static let pairingSecretLength = 16

    static let clientHelloLength = 3 + ECDH.publicKeyLength * 2 + nonceLength  // 165
    static let serverHelloLength = 2 + ECDH.publicKeyLength + nonceLength      // 99
    static let finishedLength = 1 + macLength                                  // 33

    static func clientHello(mode: HandshakeMode, ephemeral: Data, staticKey: Data, nonce: Data) -> Data {
        var message = Data([clientHelloType, version, mode.rawValue])
        message.append(ephemeral)
        message.append(staticKey)
        message.append(nonce)
        return message
    }

    static func serverHello(ephemeral: Data, nonce: Data) -> Data {
        var message = Data([serverHelloType, version])
        message.append(ephemeral)
        message.append(nonce)
        return message
    }

    static func finished(type: UInt8, mac: Data) -> Data {
        var message = Data([type])
        message.append(mac)
        return message
    }

    /// Checks length and type byte of a Finished message and returns its MAC.
    static func parseFinished(_ message: Data, type: UInt8) throws -> Data {
        guard message.count == finishedLength, message.first == type else {
            throw SimBridgeError.malformedMessage
        }
        return message.bytes(from: 1)
    }

    static func checkPairingSecret(_ secret: Data?, mode: HandshakeMode) throws {
        switch mode {
        case .pair:
            guard let secret, secret.count == pairingSecretLength else { throw SimBridgeError.invalidArgument }
        case .resume:
            guard secret == nil else { throw SimBridgeError.invalidArgument }
        }
    }

    static func nonce(_ injected: Data?) throws -> Data {
        guard let injected else { return SecureRandom.bytes(nonceLength) }
        guard injected.count == nonceLength else { throw SimBridgeError.invalidArgument }
        return Data(injected)
    }
}

/// The iPhone side of the handshake.
///
/// Usage: ``makeClientHello()``, send it; ``receiveServerHello(_:)``;
/// ``receiveServerFinished(_:)``, send the returned ClientFinished, then use the session.
/// On any thrown error, close the connection; the instance cannot be reused.
public struct Initiator: Sendable {
    private enum State: Sendable {
        case start
        case awaitingServerHello(clientHello: Data)
        case awaitingServerFinished(KeySchedule)
        case finished
        case failed
    }

    private let mode: HandshakeMode
    private let staticKey: any StaticKeyAgreement
    private let responderStaticKey: Data
    private let responderStaticPoint: P256.KeyAgreement.PublicKey
    private let pairingSecret: Data?
    private let ephemeralKey: P256.KeyAgreement.PrivateKey
    private let nonce: Data
    private var state = State.start

    /// - Parameters:
    ///   - mode: `.pair` right after scanning the QR (requires `pairingSecret`), `.resume` afterwards.
    ///   - staticKey: The iPhone's long-term key `s_I`.
    ///   - responderStaticKey: The Android static public key `S_R` from the QR (65 bytes).
    ///   - pairingSecret: The 16-byte secret from the QR; required in pair mode, must be nil in resume mode.
    ///   - ephemeralKey: Injectable for deterministic tests; random by default.
    ///   - nonce: 32 bytes, injectable for deterministic tests; random by default.
    public init(
        mode: HandshakeMode,
        staticKey: any StaticKeyAgreement,
        responderStaticKey: Data,
        pairingSecret: Data? = nil,
        ephemeralKey: P256.KeyAgreement.PrivateKey = .init(),
        nonce: Data? = nil
    ) throws {
        try HandshakeWire.checkPairingSecret(pairingSecret, mode: mode)
        guard staticKey.publicKey.count == ECDH.publicKeyLength else { throw SimBridgeError.invalidPublicKey }
        self.mode = mode
        self.staticKey = staticKey
        self.responderStaticPoint = try ECDH.publicKey(responderStaticKey)
        self.responderStaticKey = Data(responderStaticKey)
        self.pairingSecret = pairingSecret.map { Data($0) }
        self.ephemeralKey = ephemeralKey
        self.nonce = try HandshakeWire.nonce(nonce)
    }

    /// Returns ClientHello (165 bytes).
    public mutating func makeClientHello() throws -> Data {
        guard case .start = state else { throw fail(SimBridgeError.invalidState) }
        let hello = HandshakeWire.clientHello(
            mode: mode,
            ephemeral: ephemeralKey.publicKey.x963Representation,
            staticKey: staticKey.publicKey,
            nonce: nonce
        )
        state = .awaitingServerHello(clientHello: hello)
        return hello
    }

    /// Consumes ServerHello (99 bytes) and derives the handshake keys.
    public mutating func receiveServerHello(_ message: Data) throws {
        guard case .awaitingServerHello(let clientHello) = state else { throw fail(SimBridgeError.invalidState) }
        do {
            guard message.count == HandshakeWire.serverHelloLength,
                  message.first == HandshakeWire.serverHelloType else {
                throw SimBridgeError.malformedMessage
            }
            guard message.byte(at: 1) == HandshakeWire.version else {
                throw SimBridgeError.unsupportedVersion
            }
            let serverHello = Data(message)
            let responderEphemeral = try ECDH.publicKey(serverHello.bytes(at: 2, ECDH.publicKeyLength))
            let schedule = KeySchedule(
                clientHello: clientHello,
                serverHello: serverHello,
                responderStaticKey: responderStaticKey,
                dh1: try ECDH.agree(ephemeralKey, responderEphemeral),
                dh2: try ECDH.agree(ephemeralKey, responderStaticPoint),
                dh3: try staticKey.agree(peerPublic: responderEphemeral.x963Representation),
                pairingSecret: pairingSecret
            )
            state = .awaitingServerFinished(schedule)
        } catch {
            throw fail(error)
        }
    }

    /// Verifies ServerFinished (33 bytes). On success returns ClientFinished to send and the session.
    /// Records may be sent as soon as this returns.
    public mutating func receiveServerFinished(_ message: Data) throws -> (clientFinished: Data, session: Session) {
        guard case .awaitingServerFinished(let schedule) = state else { throw fail(SimBridgeError.invalidState) }
        do {
            let mac = try HandshakeWire.parseFinished(message, type: HandshakeWire.serverFinishedType)
            guard ConstantTime.equals(mac, schedule.macR) else { throw SimBridgeError.authenticationFailed }
            state = .finished
            return (
                HandshakeWire.finished(type: HandshakeWire.clientFinishedType, mac: schedule.macI),
                Session(role: .initiator, mode: mode, peerStaticPublicKey: responderStaticKey, schedule: schedule)
            )
        } catch {
            throw fail(error)
        }
    }

    /// Test hook: the key schedule between ServerHello and ServerFinished.
    var keySchedule: KeySchedule? {
        if case .awaitingServerFinished(let schedule) = state { return schedule }
        return nil
    }

    private mutating func fail(_ error: any Error) -> any Error {
        state = .failed
        return error
    }
}

/// The Android side of the handshake. The production responder is the Kotlin implementation;
/// this one exists for tests and tools.
///
/// Usage: ``receiveClientHello(_:pairedInitiatorKeys:pairingSecret:)``, send ServerHello then
/// ServerFinished; ``receiveClientFinished(_:)``. In pair mode, after success store
/// ``Session/peerStaticPublicKey`` as paired and discard the pairing secret.
public struct Responder: Sendable {
    private enum State: Sendable {
        case start
        case awaitingClientFinished(KeySchedule, mode: HandshakeMode, initiatorStaticKey: Data)
        case finished
        case failed
    }

    private let staticKey: any StaticKeyAgreement
    private let ephemeralKey: P256.KeyAgreement.PrivateKey
    private let nonce: Data
    private var state = State.start

    /// - Parameters:
    ///   - staticKey: The Android long-term key `s_R`.
    ///   - ephemeralKey: Injectable for deterministic tests; random by default.
    ///   - nonce: 32 bytes, injectable for deterministic tests; random by default.
    public init(
        staticKey: any StaticKeyAgreement,
        ephemeralKey: P256.KeyAgreement.PrivateKey = .init(),
        nonce: Data? = nil
    ) throws {
        guard staticKey.publicKey.count == ECDH.publicKeyLength else { throw SimBridgeError.invalidPublicKey }
        self.staticKey = staticKey
        self.ephemeralKey = ephemeralKey
        self.nonce = try HandshakeWire.nonce(nonce)
    }

    /// Consumes ClientHello (165 bytes) and returns ServerHello and ServerFinished, to be sent in that order.
    ///
    /// Throws ``SimBridgeError/unknownInitiator`` (resume mode, `S_I` not in `pairedInitiatorKeys`) or
    /// ``SimBridgeError/pairingUnavailable`` (pair mode, `pairingSecret` is nil); close without replying.
    /// - Parameters:
    ///   - pairedInitiatorKeys: Static public keys (65 bytes each) of paired initiators.
    ///   - pairingSecret: The current unexpired 16-byte pairing secret, if any.
    public mutating func receiveClientHello(
        _ message: Data,
        pairedInitiatorKeys: Set<Data>,
        pairingSecret: Data?
    ) throws -> (serverHello: Data, serverFinished: Data) {
        guard case .start = state else { throw fail(SimBridgeError.invalidState) }
        do {
            guard message.count == HandshakeWire.clientHelloLength,
                  message.first == HandshakeWire.clientHelloType else {
                throw SimBridgeError.malformedMessage
            }
            let clientHello = Data(message)
            guard clientHello.byte(at: 1) == HandshakeWire.version else { throw SimBridgeError.unsupportedVersion }
            guard let mode = HandshakeMode(rawValue: clientHello.byte(at: 2)) else {
                throw SimBridgeError.unsupportedMode
            }
            let initiatorEphemeral = try ECDH.publicKey(clientHello.bytes(at: 3, ECDH.publicKeyLength))
            let initiatorStaticBytes = clientHello.bytes(at: 3 + ECDH.publicKeyLength, ECDH.publicKeyLength)
            let initiatorStatic = try ECDH.publicKey(initiatorStaticBytes)

            let ikmSecret: Data?
            switch mode {
            case .resume:
                guard pairedInitiatorKeys.contains(initiatorStaticBytes) else { throw SimBridgeError.unknownInitiator }
                ikmSecret = nil
            case .pair:
                guard let pairingSecret else { throw SimBridgeError.pairingUnavailable }
                guard pairingSecret.count == HandshakeWire.pairingSecretLength else {
                    throw SimBridgeError.invalidArgument
                }
                ikmSecret = Data(pairingSecret)
            }

            let serverHello = HandshakeWire.serverHello(
                ephemeral: ephemeralKey.publicKey.x963Representation,
                nonce: nonce
            )
            let schedule = KeySchedule(
                clientHello: clientHello,
                serverHello: serverHello,
                responderStaticKey: staticKey.publicKey,
                dh1: try ECDH.agree(ephemeralKey, initiatorEphemeral),
                dh2: try staticKey.agree(peerPublic: initiatorEphemeral.x963Representation),
                dh3: try ECDH.agree(ephemeralKey, initiatorStatic),
                pairingSecret: ikmSecret
            )
            state = .awaitingClientFinished(schedule, mode: mode, initiatorStaticKey: initiatorStaticBytes)
            return (serverHello, HandshakeWire.finished(type: HandshakeWire.serverFinishedType, mac: schedule.macR))
        } catch {
            throw fail(error)
        }
    }

    /// Verifies ClientFinished (33 bytes) and returns the session.
    public mutating func receiveClientFinished(_ message: Data) throws -> Session {
        guard case .awaitingClientFinished(let schedule, let mode, let initiatorStaticKey) = state else {
            throw fail(SimBridgeError.invalidState)
        }
        do {
            let mac = try HandshakeWire.parseFinished(message, type: HandshakeWire.clientFinishedType)
            guard ConstantTime.equals(mac, schedule.macI) else { throw SimBridgeError.authenticationFailed }
            state = .finished
            return Session(role: .responder, mode: mode, peerStaticPublicKey: initiatorStaticKey, schedule: schedule)
        } catch {
            throw fail(error)
        }
    }

    /// Test hook: the key schedule between ClientHello and ClientFinished.
    var keySchedule: KeySchedule? {
        if case .awaitingClientFinished(let schedule, _, _) = state { return schedule }
        return nil
    }

    private mutating func fail(_ error: any Error) -> any Error {
        state = .failed
        return error
    }
}
