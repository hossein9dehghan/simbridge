import Foundation
import SimBridgeProtocol

/// The user's choice of "Connection", kept across launches.
nonisolated enum ConnectionSetting {
    static let key = "connectionMode"

    /// Automatic for a value that this version does not know.
    static func load(_ defaults: UserDefaults) -> ConnectionMode {
        defaults.string(forKey: key).flatMap(ConnectionMode.init(rawValue:)) ?? .automatic
    }

    static func save(_ mode: ConnectionMode, _ defaults: UserDefaults) { defaults.set(mode.rawValue, forKey: key) }
}
