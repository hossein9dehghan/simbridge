import ActivityKit
import Foundation

// Compiled into the app and into the widget extension.

/// What the Lock Screen and the Dynamic Island say about a call.
///
/// CallKit shows every call of this iPhone already: the caller, the time, mute and end. None of that is repeated here. Two
/// things are unknown to it: a call that only the Android phone handles (no CallKit call exists for it), and the line that
/// carries a call of this iPhone.
nonisolated struct CallActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable, Sendable {
        enum Place: String, Codable, Sendable {
            /// CallKit shows the call. Only the line, the SIM and the sound are said here.
            case thisPhone
            /// Nothing else shows this call on this iPhone.
            case androidPhone
        }

        enum Phase: String, Codable, Sendable { case ringing, dialing, connected, held, ending }

        /// Where the sound is; only for a call of this iPhone.
        enum Sound: String, Codable, Sendable { case connecting, here, listenOnly, onAndroidPhone }

        enum Route: String, Codable, Sendable { case bluetooth, wifi }

        var place: Place
        /// The phone's id of the call, for the End button.
        var callID: String
        /// Empty: withheld, hidden by the setting, or CallKit shows it.
        var name = ""
        var isNumber = false
        var sim: Int?
        var phase: Phase
        /// Only for a call of the Android phone.
        var connectedAt: Date?
        var isLinkLost = false
        var sound: Sound?
        var route: Route?
        var endFailed = false

        var line: GlanceLine {
            if isLinkLost { return .broken }
            return switch phase {
            case .ringing, .dialing, .ending: .searching
            case .connected, .held: sound == .connecting ? .searching : .carried
            }
        }
    }
}

/// The line between the phones, as the widgets and the Live Activity draw it.
nonisolated enum GlanceLine: String, Codable, Sendable {
    case carried, searching, broken
}
