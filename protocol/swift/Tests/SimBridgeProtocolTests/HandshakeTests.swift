import CryptoKit
import Foundation
import Testing
@testable import SimBridgeProtocol

@Suite("Handshake", .timeLimit(.minutes(2)))
struct HandshakeTests {
    @Test("full handshake", arguments: [HandshakeMode.pair, .resume])
    func fullHandshake(mode: HandshakeMode) throws {
        let run = try runHandshake(mode: mode)

        #expect(run.clientHello.count == 165)
        #expect(run.serverHello.count == 99)
        #expect(run.serverFinished.count == 33)
        #expect(run.clientFinished.count == 33)
        #expect(Array(run.clientHello.prefix(3)) == [0x01, 0x01, mode.rawValue])
        #expect(Array(run.serverHello.prefix(2)) == [0x02, 0x01])
        #expect(run.serverFinished.first == 0x03)
        #expect(run.clientFinished.first == 0x04)

        let i = run.initiatorSession
        let r = run.responderSession
        #expect(i.sessionID.count == 16)
        #expect(i.sessionID == r.sessionID)
        #expect(i.mode == mode && r.mode == mode)
        #expect(i.peerStaticPublicKey == Fixed.responderStatic.publicKey)
        #expect(r.peerStaticPublicKey == Fixed.initiatorStatic.publicKey)

        for channel in Channel.allCases {
            for n in 0..<3 {
                let up = Data("i2r \(channel) \(n)".utf8)
                #expect(try r.opener(for: channel).open(i.sealer(for: channel).seal(up)) == up)
                let down = Data("r2i \(channel) \(n)".utf8)
                #expect(try i.opener(for: channel).open(r.sealer(for: channel).seal(down)) == down)
            }
        }
    }

    @Test func freshEphemeralsGiveFreshSessions() throws {
        let a = try runHandshake(mode: .resume)
        let b = try runHandshake(mode: .resume)
        #expect(a.initiatorSession.sessionID != b.initiatorSession.sessionID)
    }

    @Test func modesDeriveDifferentKeys() throws {
        let pair = try runHandshake(mode: .pair, deterministic: true)
        let resume = try runHandshake(mode: .resume, deterministic: true)
        #expect(pair.initiatorSchedule.prk != resume.initiatorSchedule.prk)
    }

    @Test func wrongPairingSecret() throws {
        var initiator = try Initiator(
            mode: .pair,
            staticKey: Fixed.initiatorStatic,
            responderStaticKey: Fixed.responderStatic.publicKey,
            pairingSecret: Data(repeating: 0x42, count: 16)
        )
        var responder = try Responder(staticKey: Fixed.responderStatic)
        let hello = try initiator.makeClientHello()
        let (serverHello, serverFinished) = try responder.receiveClientHello(
            hello, pairedInitiatorKeys: [], pairingSecret: Fixed.pairingSecret
        )
        try initiator.receiveServerHello(serverHello)

        // R must also reject a ClientFinished computed with the wrong secret.
        let forgedMac = try #require(initiator.keySchedule).macI
        var forged = responder
        #expect(throws: SimBridgeError.authenticationFailed) {
            try forged.receiveClientFinished(Data([0x04]) + forgedMac)
        }

        #expect(throws: SimBridgeError.authenticationFailed) {
            try initiator.receiveServerFinished(serverFinished)
        }
        // A failed initiator stays failed.
        #expect(throws: SimBridgeError.invalidState) {
            try initiator.receiveServerFinished(serverFinished)
        }
    }

    @Test("tampered ServerFinished", arguments: [1, 16, 32])
    func tamperedServerFinished(offset: Int) throws {
        var (initiator, serverHello, serverFinished) = try initiatorAwaitingFinished(mode: .resume)
        try initiator.receiveServerHello(serverHello)
        #expect(throws: SimBridgeError.authenticationFailed) {
            try initiator.receiveServerFinished(flipped(serverFinished, at: offset))
        }
    }

    @Test func malformedServerFinished() throws {
        var (initiator, serverHello, serverFinished) = try initiatorAwaitingFinished(mode: .pair)
        try initiator.receiveServerHello(serverHello)
        var copy = initiator
        #expect(throws: SimBridgeError.malformedMessage) {
            try copy.receiveServerFinished(Data([0x04]) + serverFinished.dropFirst())
        }
        copy = initiator
        #expect(throws: SimBridgeError.malformedMessage) {
            try copy.receiveServerFinished(serverFinished.dropLast())
        }
        // The untouched original still succeeds.
        _ = try initiator.receiveServerFinished(serverFinished)
    }

    @Test("tampered ServerHello", arguments: [10, 70, 98])
    func tamperedServerHello(offset: Int) throws {
        var (initiator, serverHello, serverFinished) = try initiatorAwaitingFinished(mode: .resume)
        do {
            try initiator.receiveServerHello(flipped(serverHello, at: offset))
        } catch {
            // A flipped coordinate usually leaves the curve.
            #expect(error as? SimBridgeError == .invalidPublicKey)
            return
        }
        #expect(throws: SimBridgeError.authenticationFailed) {
            try initiator.receiveServerFinished(serverFinished)
        }
    }

    @Test("tampered ClientFinished", arguments: [1, 16, 32])
    func tamperedClientFinished(offset: Int) throws {
        var initiator = try Initiator(
            mode: .resume, staticKey: Fixed.initiatorStatic, responderStaticKey: Fixed.responderStatic.publicKey
        )
        var responder = try Responder(staticKey: Fixed.responderStatic)
        let (serverHello, serverFinished) = try responder.receiveClientHello(
            initiator.makeClientHello(), pairedInitiatorKeys: [Fixed.initiatorStatic.publicKey], pairingSecret: nil
        )
        try initiator.receiveServerHello(serverHello)
        let (clientFinished, _) = try initiator.receiveServerFinished(serverFinished)
        #expect(throws: SimBridgeError.authenticationFailed) {
            try responder.receiveClientFinished(flipped(clientFinished, at: offset))
        }
        #expect(throws: SimBridgeError.invalidState) {
            try responder.receiveClientFinished(clientFinished)
        }
    }

    @Test func unknownInitiatorInResumeMode() throws {
        var initiator = try Initiator(
            mode: .resume, staticKey: SoftwareStaticKey(), responderStaticKey: Fixed.responderStatic.publicKey
        )
        var responder = try Responder(staticKey: Fixed.responderStatic)
        let hello = try initiator.makeClientHello()
        #expect(throws: SimBridgeError.unknownInitiator) {
            try responder.receiveClientHello(
                hello, pairedInitiatorKeys: [Fixed.initiatorStatic.publicKey], pairingSecret: Fixed.pairingSecret
            )
        }
    }

    @Test func pairModeWithoutPairingSecret() throws {
        var initiator = try Initiator(
            mode: .pair,
            staticKey: Fixed.initiatorStatic,
            responderStaticKey: Fixed.responderStatic.publicKey,
            pairingSecret: Fixed.pairingSecret
        )
        var responder = try Responder(staticKey: Fixed.responderStatic)
        let hello = try initiator.makeClientHello()
        #expect(throws: SimBridgeError.pairingUnavailable) {
            try responder.receiveClientHello(
                hello, pairedInitiatorKeys: [Fixed.initiatorStatic.publicKey], pairingSecret: nil
            )
        }
    }

    @Test("bad ClientHello", arguments: [
        (1, 0x02, SimBridgeError.unsupportedVersion),
        (1, 0x00, SimBridgeError.unsupportedVersion),
        (2, 0x00, SimBridgeError.unsupportedMode),
        (2, 0x03, SimBridgeError.unsupportedMode),
        (0, 0x02, SimBridgeError.malformedMessage),
    ])
    func badClientHello(offset: Int, value: UInt8, expected: SimBridgeError) throws {
        var initiator = try Initiator(
            mode: .resume, staticKey: Fixed.initiatorStatic, responderStaticKey: Fixed.responderStatic.publicKey
        )
        var hello = try initiator.makeClientHello()
        hello[offset] = value
        var responder = try Responder(staticKey: Fixed.responderStatic)
        #expect(throws: expected) {
            try responder.receiveClientHello(
                hello, pairedInitiatorKeys: [Fixed.initiatorStatic.publicKey], pairingSecret: nil
            )
        }
    }

    @Test func clientHelloWrongLengthOrInvalidPoints() throws {
        var initiator = try Initiator(
            mode: .resume, staticKey: Fixed.initiatorStatic, responderStaticKey: Fixed.responderStatic.publicKey
        )
        let hello = try initiator.makeClientHello()
        let paired: Set<Data> = [Fixed.initiatorStatic.publicKey]

        var responder = try Responder(staticKey: Fixed.responderStatic)
        #expect(throws: SimBridgeError.malformedMessage) {
            try responder.receiveClientHello(hello.dropLast(), pairedInitiatorKeys: paired, pairingSecret: nil)
        }

        // E_I off the curve (last byte of Y changed).
        responder = try Responder(staticKey: Fixed.responderStatic)
        #expect(throws: SimBridgeError.invalidPublicKey) {
            try responder.receiveClientHello(flipped(hello, at: 67), pairedInitiatorKeys: paired, pairingSecret: nil)
        }

        // S_I not in uncompressed form.
        var compressed = hello
        compressed[68] = 0x02
        responder = try Responder(staticKey: Fixed.responderStatic)
        #expect(throws: SimBridgeError.invalidPublicKey) {
            try responder.receiveClientHello(compressed, pairedInitiatorKeys: paired, pairingSecret: nil)
        }
    }

    @Test func badServerHello() throws {
        var (initiator, serverHello, _) = try initiatorAwaitingFinished(mode: .resume)
        var badVersion = serverHello
        badVersion[1] = 0x02
        var copy = initiator
        #expect(throws: SimBridgeError.unsupportedVersion) { try copy.receiveServerHello(badVersion) }
        copy = initiator
        #expect(throws: SimBridgeError.malformedMessage) { try copy.receiveServerHello(serverHello + [0]) }
        var badType = serverHello
        badType[0] = 0x01
        #expect(throws: SimBridgeError.malformedMessage) { try initiator.receiveServerHello(badType) }
    }

    @Test func argumentAndOrderChecks() throws {
        let sR = Fixed.responderStatic.publicKey
        let sI = Fixed.initiatorStatic
        #expect(throws: SimBridgeError.invalidArgument) {
            try Initiator(mode: .pair, staticKey: sI, responderStaticKey: sR)
        }
        #expect(throws: SimBridgeError.invalidArgument) {
            try Initiator(mode: .pair, staticKey: sI, responderStaticKey: sR, pairingSecret: Data(count: 15))
        }
        #expect(throws: SimBridgeError.invalidArgument) {
            try Initiator(mode: .resume, staticKey: sI, responderStaticKey: sR, pairingSecret: Fixed.pairingSecret)
        }
        #expect(throws: SimBridgeError.invalidArgument) {
            try Initiator(mode: .resume, staticKey: sI, responderStaticKey: sR, nonce: Data(count: 31))
        }
        #expect(throws: SimBridgeError.invalidPublicKey) {
            try Initiator(mode: .resume, staticKey: sI, responderStaticKey: flipped(sR, at: 64))
        }
        #expect(throws: SimBridgeError.invalidPublicKey) {
            try Initiator(mode: .resume, staticKey: sI, responderStaticKey: sR.dropFirst())
        }

        var initiator = try Initiator(mode: .resume, staticKey: sI, responderStaticKey: sR)
        #expect(throws: SimBridgeError.invalidState) { try initiator.receiveServerHello(Data(count: 99)) }
        #expect(throws: SimBridgeError.invalidState) { try initiator.makeClientHello() }

        var responder = try Responder(staticKey: Fixed.responderStatic)
        #expect(throws: SimBridgeError.invalidState) { try responder.receiveClientFinished(Data(count: 33)) }
    }

    @Test(.enabled(if: SecureEnclave.isAvailable, "needs a Secure Enclave"))
    func secureEnclaveInitiator() throws {
        let key = try SecureEnclaveStaticKey()
        #expect(key.publicKey.count == 65)
        let restored = try SecureEnclaveStaticKey(dataRepresentation: key.dataRepresentation)
        #expect(restored.publicKey == key.publicKey)

        let peer = SoftwareStaticKey()
        #expect(try key.agree(peerPublic: peer.publicKey) == peer.agree(peerPublic: key.publicKey))

        for mode in [HandshakeMode.pair, .resume] {
            let run = try runHandshake(mode: mode, initiatorKey: restored)
            #expect(run.initiatorSession.sessionID == run.responderSession.sessionID)
        }
    }

    /// An initiator that has sent ClientHello, plus the responder's two replies.
    private func initiatorAwaitingFinished(mode: HandshakeMode) throws -> (Initiator, Data, Data) {
        let secret = mode == .pair ? Fixed.pairingSecret : nil
        var initiator = try Initiator(
            mode: mode,
            staticKey: Fixed.initiatorStatic,
            responderStaticKey: Fixed.responderStatic.publicKey,
            pairingSecret: secret
        )
        var responder = try Responder(staticKey: Fixed.responderStatic)
        let (serverHello, serverFinished) = try responder.receiveClientHello(
            initiator.makeClientHello(), pairedInitiatorKeys: [Fixed.initiatorStatic.publicKey], pairingSecret: secret
        )
        return (initiator, serverHello, serverFinished)
    }
}
