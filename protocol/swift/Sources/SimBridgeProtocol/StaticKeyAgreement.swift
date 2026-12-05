import CryptoKit
import Foundation
import Security

/// A long-term P-256 key-agreement key, accessed only through ECDH so it can live in hardware.
public protocol StaticKeyAgreement: Sendable {
    /// The public key in SEC1 uncompressed (x963) form: `0x04 || X || Y`, 65 bytes.
    var publicKey: Data { get }

    /// P-256 ECDH with `peerPublic` (65-byte SEC1 uncompressed). Returns the 32-byte shared X coordinate.
    /// Throws ``SimBridgeError/invalidPublicKey`` if `peerPublic` is not a valid point.
    func agree(peerPublic: Data) throws -> Data
}

/// A ``StaticKeyAgreement`` backed by a software CryptoKit key. Intended for tests and tools.
public struct SoftwareStaticKey: StaticKeyAgreement {
    /// The underlying CryptoKit key.
    public let privateKey: P256.KeyAgreement.PrivateKey

    /// Wraps `privateKey`, or generates a new random key.
    public init(privateKey: P256.KeyAgreement.PrivateKey = .init()) {
        self.privateKey = privateKey
    }

    public var publicKey: Data { privateKey.publicKey.x963Representation }

    public func agree(peerPublic: Data) throws -> Data {
        try ECDH.agree(privateKey, try ECDH.publicKey(peerPublic))
    }
}

/// A ``StaticKeyAgreement`` whose private key lives in the Secure Enclave.
///
/// Persist ``dataRepresentation`` (an opaque blob only this device's Secure Enclave can use)
/// and restore the key with ``init(dataRepresentation:)``.
public struct SecureEnclaveStaticKey: StaticKeyAgreement {
    private let privateKey: SecureEnclave.P256.KeyAgreement.PrivateKey

    /// Creates a new key in the Secure Enclave.
    ///
    /// The default access control allows use after the first unlock (so calls and reconnects work
    /// while the device is locked) and never leaves this device.
    public init(accessControl: SecAccessControl? = nil) throws {
        guard SecureEnclave.isAvailable else { throw SimBridgeError.secureEnclaveUnavailable }
        if let accessControl {
            privateKey = try SecureEnclave.P256.KeyAgreement.PrivateKey(accessControl: accessControl)
        } else {
            privateKey = try SecureEnclave.P256.KeyAgreement.PrivateKey()
        }
    }

    /// Restores a key previously created on this device from its ``dataRepresentation``.
    public init(dataRepresentation: Data) throws {
        guard SecureEnclave.isAvailable else { throw SimBridgeError.secureEnclaveUnavailable }
        privateKey = try SecureEnclave.P256.KeyAgreement.PrivateKey(dataRepresentation: dataRepresentation)
    }

    /// Opaque, device-bound handle to the key; safe to store in the keychain.
    public var dataRepresentation: Data { privateKey.dataRepresentation }

    public var publicKey: Data { privateKey.publicKey.x963Representation }

    public func agree(peerPublic: Data) throws -> Data {
        let peer = try ECDH.publicKey(peerPublic)
        return try privateKey.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
    }
}

/// P-256 helpers shared by the handshake and the key implementations.
enum ECDH {
    static let publicKeyLength = 65

    /// Parses a SEC1 uncompressed point and checks it is on the curve.
    static func publicKey(_ bytes: Data) throws -> P256.KeyAgreement.PublicKey {
        guard bytes.count == publicKeyLength, bytes.first == 0x04 else {
            throw SimBridgeError.invalidPublicKey
        }
        do {
            return try P256.KeyAgreement.PublicKey(x963Representation: Data(bytes))
        } catch {
            throw SimBridgeError.invalidPublicKey
        }
    }

    static func agree(_ privateKey: P256.KeyAgreement.PrivateKey, _ peer: P256.KeyAgreement.PublicKey) throws -> Data {
        try privateKey.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
    }
}
