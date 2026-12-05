import CryptoKit
import Foundation
import Testing
@testable import SimBridgeProtocol

extension Data {
    init(hex: String) {
        precondition(hex.count.isMultiple(of: 2), "odd hex length")
        var bytes: [UInt8] = []
        bytes.reserveCapacity(hex.count / 2)
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            bytes.append(UInt8(hex[index..<next], radix: 16)!)
            index = next
        }
        self.init(bytes)
    }

    var hex: String { map { String(format: "%02x", $0) }.joined() }
}

/// Deterministic inputs from crypto.md, "Test vectors".
enum Fixed {
    static let sI = Data(hex: "4cc7b0331a3f2d0ab6a9c42c330f66c3290c05a9543cc0fbdaa9c2fa6ed18276")
    static let sR = Data(hex: "83e194d25242e383b2dad1522f61bb4d01506740a3e12bb032f35d2e7c8cd2df")
    static let eI = Data(hex: "8224199911f394c999099165d9f53224d6126ba1479d8e434ec06368753d5cc4")
    static let eR = Data(hex: "48b1257f0feeb503ec692c50558b9453007fdb137f7e11900f48af58950ce690")
    static let nonceI = Data(hex: "3248af49253a6ad52e87d4e7a50ffc79ca570e2fccb15266c7bc772ff588ff73")
    static let nonceR = Data(hex: "247d7b73197c8ccb3e0c7ad1e20cb432480c293d18a41a91089730a9b39fdc34")
    static let pairingSecret = Data(hex: "325d729bc09e269a1387fbaa16f304b8")

    static func key(_ scalar: Data) -> P256.KeyAgreement.PrivateKey {
        try! P256.KeyAgreement.PrivateKey(rawRepresentation: scalar)
    }

    static var initiatorStatic: SoftwareStaticKey { SoftwareStaticKey(privateKey: key(sI)) }
    static var responderStatic: SoftwareStaticKey { SoftwareStaticKey(privateKey: key(sR)) }
}

/// Everything produced by one complete handshake.
struct HandshakeRun {
    var initiator: Initiator
    var responder: Responder
    var clientHello: Data
    var serverHello: Data
    var serverFinished: Data
    var clientFinished: Data
    var initiatorSchedule: KeySchedule
    var responderSchedule: KeySchedule
    var initiatorSession: Session
    var responderSession: Session
}

/// Runs a full handshake. `deterministic` uses the fixed ephemerals and nonces from crypto.md.
func runHandshake(
    mode: HandshakeMode,
    initiatorKey: any StaticKeyAgreement = Fixed.initiatorStatic,
    responderKey: any StaticKeyAgreement = Fixed.responderStatic,
    deterministic: Bool = false
) throws -> HandshakeRun {
    let secret = mode == .pair ? Fixed.pairingSecret : nil
    var initiator = try Initiator(
        mode: mode,
        staticKey: initiatorKey,
        responderStaticKey: responderKey.publicKey,
        pairingSecret: secret,
        ephemeralKey: deterministic ? Fixed.key(Fixed.eI) : .init(),
        nonce: deterministic ? Fixed.nonceI : nil
    )
    var responder = try Responder(
        staticKey: responderKey,
        ephemeralKey: deterministic ? Fixed.key(Fixed.eR) : .init(),
        nonce: deterministic ? Fixed.nonceR : nil
    )
    let clientHello = try initiator.makeClientHello()
    let (serverHello, serverFinished) = try responder.receiveClientHello(
        clientHello,
        pairedInitiatorKeys: mode == .resume ? [initiatorKey.publicKey] : [],
        pairingSecret: secret
    )
    let responderSchedule = try #require(responder.keySchedule)
    try initiator.receiveServerHello(serverHello)
    let initiatorSchedule = try #require(initiator.keySchedule)
    let (clientFinished, initiatorSession) = try initiator.receiveServerFinished(serverFinished)
    let responderSession = try responder.receiveClientFinished(clientFinished)
    return HandshakeRun(
        initiator: initiator,
        responder: responder,
        clientHello: clientHello,
        serverHello: serverHello,
        serverFinished: serverFinished,
        clientFinished: clientFinished,
        initiatorSchedule: initiatorSchedule,
        responderSchedule: responderSchedule,
        initiatorSession: initiatorSession,
        responderSession: responderSession
    )
}

/// Returns `data` with one bit flipped at `offset`.
func flipped(_ data: Data, at offset: Int) -> Data {
    var copy = Data(data)
    copy[offset] ^= 0x01
    return copy
}
