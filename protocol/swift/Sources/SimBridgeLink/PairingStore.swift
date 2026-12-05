import CryptoKit
import Foundation
import Security
import SimBridgeProtocol

/// Everything about the paired phone, stored as one item so it is always consistent.
struct PairingRecord: Codable, Sendable, Equatable, CustomStringConvertible, CustomReflectable {
    /// `S_R`.
    var responderStaticKey: Data
    var deviceID: Data
    /// Opaque handle of `s_I`; with the Secure Enclave it is useless on any other device.
    var staticKeyHandle: Data
    /// False until the phone proved that it stored our key.
    var confirmed: Bool
    /// Hint for a direct reconnect. Android changes its address, so it can become stale.
    var peripheralID: UUID?

    var description: String { "PairingRecord(redacted)" }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

protocol PairingStorage: Sendable {
    /// Throws ``LinkError/deviceLocked`` before the first unlock, never treat that as "not paired".
    func load() throws(LinkError) -> PairingRecord?
    func save(_ record: PairingRecord) throws(LinkError)
    func delete() throws(LinkError)
}

/// Keychain storage: readable after the first unlock, never leaves this device, not synchronized.
struct KeychainPairingStorage: PairingStorage {
    var service = "dev.simbridge.link.pairing"

    var identity: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "phone",
            kSecAttrSynchronizable as String: false,
            kSecUseDataProtectionKeychain as String: true,
        ]
    }

    func attributes(for data: Data) -> [String: Any] {
        [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
    }

    func load() throws(LinkError) -> PairingRecord? {
        var query = identity
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let data = result as? Data,
                  let record = try? PropertyListDecoder().decode(PairingRecord.self, from: data) else {
                throw .storage(errSecDecode)
            }
            return record
        case errSecItemNotFound:
            return nil
        default:
            throw Self.error(status)
        }
    }

    func save(_ record: PairingRecord) throws(LinkError) {
        let encoder = PropertyListEncoder()
        encoder.outputFormat = .binary
        guard let data = try? encoder.encode(record) else { throw .storage(errSecParam) }
        let attributes = attributes(for: data)
        var status = SecItemUpdate(identity as CFDictionary, attributes as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(identity.merging(attributes) { $1 } as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw Self.error(status) }
    }

    func delete() throws(LinkError) {
        let status = SecItemDelete(identity as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw Self.error(status) }
    }

    static func error(_ status: OSStatus) -> LinkError {
        status == errSecInteractionNotAllowed ? .deviceLocked : .storage(status)
    }
}

/// Creates and restores `s_I`.
protocol StaticKeyProvider: Sendable {
    func create() throws -> (key: any StaticKeyAgreement, handle: Data)
    func restore(handle: Data) throws -> any StaticKeyAgreement
}

/// Secure Enclave keys, usable after the first unlock. There is no software fallback.
struct SecureEnclaveKeyProvider: StaticKeyProvider {
    func create() throws -> (key: any StaticKeyAgreement, handle: Data) {
        var error: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(
            nil, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly, .privateKeyUsage, &error
        ) else {
            error?.release()
            throw LinkError.secureEnclave
        }
        let key = try SecureEnclaveStaticKey(accessControl: access)
        return (key, key.dataRepresentation)
    }

    func restore(handle: Data) throws -> any StaticKeyAgreement {
        try SecureEnclaveStaticKey(dataRepresentation: handle)
    }
}
