import Foundation

/// The transports of v1.
public enum TransportKind: Sendable, Hashable, CaseIterable {
    case tcp
    case ble
}

/// What the user allows.
public enum ConnectionMode: String, Sendable, Hashable, CaseIterable {
    case automatic, bluetoothOnly, wifiOnly

    public func allows(_ kind: TransportKind) -> Bool {
        switch self {
        case .automatic: true
        case .bluetoothOnly: kind == .ble
        case .wifiOnly: kind == .tcp
        }
    }
}

/// Decides which transports to connect. Pure: the caller passes the time in and runs the attempts.
///
/// Rules (transport.md, "Session rules"):
/// - One control session per transport kind; both may be open together, and BLE stays open as the standby.
/// - TCP is the active one when it is open, otherwise BLE.
/// - iOS suspends the app's sockets in the background. There, TCP is not connected, and an open TCP session is
///   closed once BLE is ready, so that the phone does not keep sending to a socket nobody reads.
///   A call keeps TCP: v1 does not move a call between transports.
/// - What the user does not allow is not connected, and closed when it is open.
public struct TransportSelector: Sendable {
    public struct Plan: Sendable, Equatable {
        /// Attempts that should be running now. Anything else must be cancelled.
        public var attempts: Set<TransportKind> = []
        /// Sessions to close.
        public var close: Set<TransportKind> = []
        /// When to ask again if nothing else changes.
        public var wakeAt: Duration?
    }

    /// Sessions shorter than this count as failures for the backoff.
    public static let stableAfter: Duration = .seconds(10)

    private struct Session: Sendable {
        let since: Duration
        var confirmed = false
    }

    private var backoff: [TransportKind: ReconnectBackoff]
    private var blockedUntil: [TransportKind: Duration] = [:]
    private var sessions: [TransportKind: Session] = [:]

    /// The phone was found on Wi-Fi.
    public private(set) var tcpAvailable = false
    /// Bluetooth is powered on and allowed.
    public var bleAvailable = false
    public var mode = ConnectionMode.automatic
    /// In the background nothing may wait for a timer: iOS may suspend the app at any moment.
    public var foreground = true {
        didSet {
            guard oldValue, !foreground else { return }
            blockedUntil[.ble] = nil
        }
    }
    public var callActive = false
    /// False until started, and while unpaired.
    public private(set) var enabled = false

    public init(backoff: ReconnectBackoff = .init()) {
        self.backoff = [.tcp: backoff, .ble: backoff]
    }

    /// Set while the rule would choose the worse one.
    public var preferred: TransportKind?

    /// Where unsolicited messages go: TCP when it is open and accepted by the phone, otherwise BLE.
    public var active: TransportKind? {
        if let preferred, sessions[preferred]?.confirmed == true { return preferred }
        if sessions[.tcp]?.confirmed == true { return .tcp }
        return sessions[.ble]?.confirmed == true ? .ble : nil
    }

    /// Whether Wi-Fi is of any use now.
    public var wantsWifi: Bool { mode.allows(.tcp) && (foreground || callActive) }

    /// Whether Bluetooth is allowed. It is wanted all the time then: it wakes the app.
    public var wantsBluetooth: Bool { mode.allows(.ble) }

    /// Transports with a session that the phone accepted.
    public var confirmed: Set<TransportKind> { Set(sessions.filter(\.value.confirmed).keys) }

    public mutating func setEnabled(_ on: Bool) {
        guard on != enabled else { return }
        enabled = on
        sessions = [:]
        preferred = nil
        retryNow()
    }

    /// - Parameter isNew: A new advertisement appeared, so earlier failures say nothing about it.
    public mutating func setTCPAvailable(_ available: Bool, isNew: Bool) {
        tcpAvailable = available
        if available, isNew {
            blockedUntil[.tcp] = nil
            backoff[.tcp]?.reset()
        }
    }

    /// Forgets all waiting periods, for example because the user opened the app.
    public mutating func retryNow() {
        blockedUntil = [:]
        for kind in TransportKind.allCases { backoff[kind]?.reset() }
    }

    /// The network changed, so earlier failures of this kind say nothing.
    public mutating func retryNow(_ kind: TransportKind) {
        blockedUntil[kind] = nil
        backoff[kind]?.reset()
    }

    /// A session verified ServerFinished.
    public mutating func established(_ kind: TransportKind, now: Duration) {
        sessions[kind] = Session(since: now)
    }

    /// The phone sent a record on the session, so it verified ClientFinished.
    public mutating func confirmed(_ kind: TransportKind) {
        sessions[kind]?.confirmed = true
    }

    /// A session ended, not by this side's choice.
    public mutating func closed(_ kind: TransportKind, now: Duration, random: Double = .random(in: 0..<1)) {
        guard let session = sessions.removeValue(forKey: kind) else { return }
        // A choice between two ends with one of them.
        preferred = nil
        if kind == .ble, session.confirmed {
            // A lost connection is looked for at once, always.
            backoff[kind]?.reset()
            return
        }
        if session.confirmed, now - session.since >= Self.stableAfter { backoff[kind]?.reset() }
        block(kind, now: now, random: random)
    }

    /// This side closed the session.
    public mutating func closedLocally(_ kind: TransportKind) {
        sessions[kind] = nil
        preferred = nil
    }

    /// A connection attempt failed.
    public mutating func failed(_ kind: TransportKind, now: Duration, random: Double = .random(in: 0..<1)) {
        block(kind, now: now, random: random)
    }

    public func plan(now: Duration) -> Plan {
        var plan = Plan()
        guard enabled else { return plan }
        if !wantsWifi, sessions[.tcp] != nil, sessions[.ble]?.confirmed == true { plan.close.insert(.tcp) }
        for kind in sessions.keys where !mode.allows(kind) { plan.close.insert(kind) }
        for kind in TransportKind.allCases where sessions[kind] == nil {
            guard kind == .tcp ? tcpAvailable && wantsWifi : bleAvailable && wantsBluetooth else { continue }
            if let until = blockedUntil[kind], until > now {
                plan.wakeAt = min(plan.wakeAt ?? until, until)
            } else {
                plan.attempts.insert(kind)
            }
        }
        return plan
    }

    private mutating func block(_ kind: TransportKind, now: Duration, random: Double) {
        if kind == .ble, !foreground { return }
        let delay = backoff[kind]!.nextDelay(random: random)
        blockedUntil[kind] = now + delay
    }
}
