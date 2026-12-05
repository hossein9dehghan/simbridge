import SimBridgeLink
import SwiftUI

/// Why pairing did not work, in words that say what to do.
nonisolated enum PairingProblem: Error, Equatable, Sendable {
    /// Another app's or a damaged code.
    case notAPairingCode
    case newerApp
    case expired
    case bluetoothOff
    case bluetoothDenied
    /// The phone did not answer, or refused.
    case noAnswer
    case alreadyPaired
    /// Keychain or Secure Enclave.
    case thisPhone

    init(_ error: any Error, status: LinkStatus) {
        self = switch error as? LinkError {
        case .invalidPairingCode: .notAPairingCode
        case .unsupportedPairingCode: .newerApp
        case .expiredPairingCode: .expired
        case .alreadyPaired: .alreadyPaired
        case .storage, .secureEnclave, .deviceLocked: .thisPhone
        default:
            // Wi-Fi alone can be enough, so Bluetooth is only blamed when nothing answered.
            switch status.bluetooth {
            case .poweredOff: .bluetoothOff
            case .unauthorized: .bluetoothDenied
            default: .noAnswer
            }
        }
    }

    @MainActor var title: LocalizedStringKey {
        switch self {
        case .notAPairingCode: "Not a pairing code"
        case .newerApp: "Update needed"
        case .expired: "The code expired"
        case .bluetoothOff: "Bluetooth is off"
        case .bluetoothDenied: "Bluetooth is not allowed"
        case .noAnswer: "The Android phone didn’t answer"
        case .alreadyPaired: "Already paired"
        case .thisPhone: "Couldn’t save the pairing"
        }
    }

    @MainActor var message: LocalizedStringKey {
        switch self {
        case .notAPairingCode: "Scan the code that \(AppBrand.displayName) shows on your Android phone."
        case .newerApp: "This code needs a newer version of \(AppBrand.displayName) on this iPhone."
        case .expired: "Show a new code on the Android phone and scan it, with the phones close together."
        case .bluetoothOff: "Turn on Bluetooth in Control Center, show a new code on the Android phone and scan it."
        case .bluetoothDenied: "Allow Bluetooth for \(AppBrand.displayName) in Settings, then scan a new code."
        case .noAnswer: "Keep the phones close, with Bluetooth on or on the same Wi‑Fi. Then show a new code and scan it."
        case .alreadyPaired: "This iPhone already knows an Android phone. Unpair it in Settings first."
        case .thisPhone: "This iPhone couldn’t store the key. Restart it and try again."
        }
    }

    /// Whether the way out is in the Settings app.
    var needsSettings: Bool { self == .bluetoothDenied }
}

/// Decides what to do with each code the camera sees. The camera reports the same code many times a second.
nonisolated struct ScannedCodeFilter: Sendable {
    enum Verdict: Equatable, Sendable {
        /// Try to pair with it.
        case pair(String)
        /// Some other QR code: say so.
        case reject
        case ignore
    }

    private static let prefix = "simbridge://pair?"
    private var isPairing = false
    /// The code that failed: pairing codes work once, so it is not tried again.
    private var used: String?

    mutating func scanned(_ code: String) -> Verdict {
        guard !isPairing else { return .ignore }
        guard code.hasPrefix(Self.prefix) else { return .reject }
        guard code != used else { return .ignore }
        isPairing = true
        used = code
        return .pair(code)
    }

    /// Ready for the next code, after a failure. `mayRepeat` for failures that did not use the code up.
    mutating func reset(mayRepeat: Bool) {
        isPairing = false
        if mayRepeat { used = nil }
    }
}

nonisolated extension PairingProblem {
    /// The code was never offered to the phone, so the same one may work after the fix.
    var keepsCode: Bool {
        switch self {
        case .alreadyPaired, .thisPhone: true
        // The phone might have seen an attempt; but one that never connected is still valid there.
        case .noAnswer, .bluetoothOff, .bluetoothDenied: true
        case .notAPairingCode, .newerApp, .expired: false
        }
    }
}
