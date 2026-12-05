import CryptoKit
import Foundation

/// Every value derived during one handshake (crypto.md, "Key schedule").
/// Internal: the state machines keep it only until the handshake finishes.
struct KeySchedule: Sendable {
    let th: Data
    let dh1: Data
    let dh2: Data
    let dh3: Data
    let prk: Data
    let fkR: Data
    let fkI: Data
    let macR: Data
    let macI: Data
    let sessionID: Data
    private let keys: [String: Data]

    init(
        clientHello: Data,
        serverHello: Data,
        responderStaticKey: Data,
        dh1: Data,
        dh2: Data,
        dh3: Data,
        pairingSecret: Data?
    ) {
        var transcript = Data(ascii: "SimBridge-v1 handshake")
        transcript.append(clientHello)
        transcript.append(serverHello)
        transcript.append(responderStaticKey)
        th = Data(SHA256.hash(data: transcript))

        var ikm = dh1 + dh2 + dh3
        if let pairingSecret { ikm.append(pairingSecret) }

        self.dh1 = dh1
        self.dh2 = dh2
        self.dh3 = dh3
        prk = HKDFSHA256.extract(salt: th, ikm: ikm)
        fkR = HKDFSHA256.expand(prk: prk, info: Data(ascii: "SimBridge-v1 finished R"), length: 32)
        fkI = HKDFSHA256.expand(prk: prk, info: Data(ascii: "SimBridge-v1 finished I"), length: 32)
        macR = Data(HMAC<SHA256>.authenticationCode(for: th, using: SymmetricKey(data: fkR)))
        macI = Data(HMAC<SHA256>.authenticationCode(for: th, using: SymmetricKey(data: fkI)))
        sessionID = HKDFSHA256.expand(prk: prk, info: Data(ascii: "SimBridge-v1 session id"), length: 16)

        var keys: [String: Data] = [:]
        for channel in Channel.allCases {
            for direction in Direction.allCases {
                let label = "SimBridge-v1 \(channel.label) \(direction.rawValue)"
                keys[label] = HKDFSHA256.expand(prk: prk, info: Data(ascii: label), length: 32)
            }
        }
        self.keys = keys
    }

    func key(_ channel: Channel, _ direction: Direction) -> Data {
        keys["SimBridge-v1 \(channel.label) \(direction.rawValue)"]!
    }
}
