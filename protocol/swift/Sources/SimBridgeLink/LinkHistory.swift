import Foundation
import SimBridgeProtocol

/// What happened to the connection: kinds only, never a number, a name, an address or content. For the app's own history,
/// which the user may look at and share.
public enum LinkHistoryEvent: Sendable, Equatable {
    case bluetoothOn, bluetoothOff
    /// A Bluetooth connection to some SimBridge phone, not yet authenticated.
    case connected
    case disconnected(DisconnectReason)
    /// iOS had ended the app and started it again for Bluetooth.
    case restored
    /// The app had been suspended for about this long.
    case woken(after: Duration)
    case sessionOpened(TransportKind)
    case sessionClosed(TransportKind, SessionCloseReason)
    case soundOpened(TransportKind)
    case soundClosed(TransportKind)
    /// The sound of a call went on there, without an end.
    case soundMoved(TransportKind, WayReason)
    /// Messages go there now, because the other way is slow or good again.
    case messagesMoved(TransportKind)
    /// The phone was asked whether it is there.
    case checked(TransportKind, answered: Bool)
}
