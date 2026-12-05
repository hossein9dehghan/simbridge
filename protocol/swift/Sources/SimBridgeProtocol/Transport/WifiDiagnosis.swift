import Foundation

/// Why Wi-Fi does not carry the connection, as far as this iPhone can see it. What cannot be seen is not guessed: a network
/// that keeps its devices apart looks like one that the phone is not on, unless the phone still shows up on it.
public enum WifiProblem: Sendable, Hashable, CaseIterable {
    /// This iPhone is not on a Wi-Fi, and the phone does not show up on any other local network.
    case notOnWifi
    /// The phone does not show up on this network.
    case notFound
    /// The phone shows up, and connections to it get no answer: the network, or a VPN, keeps the two apart.
    case unreachable
    /// The phone shows up, and refuses connections: the network is fine, the app there is not listening.
    case refused
}

/// How a TCP connection failed.
public enum ConnectFailure: Sendable, Hashable {
    /// The device answered, and nothing listens.
    case refused
    /// Nobody answered, or there is no way.
    case noAnswer
    case other
}

/// What this iPhone is connected to.
public struct NetworkPath: Sendable, Hashable {
    /// On a Wi-Fi, as a client.
    public var isOnWifi: Bool
    /// A tunnel (VPN) takes part in carrying this iPhone's connections.
    public var hasTunnel: Bool
    /// The interfaces in use. Only to notice that something changed.
    public var interfaces: [String]

    public init(isOnWifi: Bool, hasTunnel: Bool = false, interfaces: [String] = []) {
        self.isOnWifi = isOnWifi
        self.hasTunnel = hasTunnel
        self.interfaces = interfaces
    }
}

/// Collects what is observed. Pure: the caller passes the time in.
public struct WifiDiagnosis: Sendable {
    /// Answers to a Bonjour query take up to a few seconds; before that nothing is missing.
    public static let searchTime: Duration = .seconds(8)
    /// One failure is a coincidence: the phone may just have left or come.
    public static let failuresNeeded = 2

    private var path: NetworkPath?
    private var searchingSince: Duration?
    private var isFound = false
    private var failures: [ConnectFailure] = []

    public init() {}

    public var hasTunnel: Bool { path?.hasTunnel ?? false }

    public mutating func changed(_ new: NetworkPath, now: Duration) {
        guard new != path else { return }
        path = new
        failures = []
        if searchingSince != nil { searchingSince = now }
    }

    /// The browser runs and is allowed to.
    public mutating func searching(_ isSearching: Bool, now: Duration) {
        if !isSearching {
            searchingSince = nil
            failures = []
        } else if searchingSince == nil {
            searchingSince = now
        }
    }

    public mutating func found(_ isFound: Bool, isNew: Bool, now: Duration) {
        // Gone: it gets the time to come back under a new name.
        if self.isFound, !isFound, searchingSince != nil { searchingSince = now }
        if isNew || !isFound { failures = [] }
        self.isFound = isFound
    }

    public mutating func connected() { failures = [] }
    public mutating func failed(_ failure: ConnectFailure) {
        failures.append(failure)
        if failures.count > Self.failuresNeeded { failures.removeFirst() }
    }

    /// - Parameter isOpen: A session over Wi-Fi is there, so nothing is wrong.
    public func problem(isOpen: Bool, now: Duration) -> WifiProblem? {
        guard !isOpen, let searchingSince else { return nil }
        if isFound {
            guard failures.count >= Self.failuresNeeded else { return nil }
            if failures.allSatisfy({ $0 == .noAnswer }) { return .unreachable }
            return failures.allSatisfy { $0 == .refused } ? .refused : nil
        }
        guard now - searchingSince >= Self.searchTime else { return nil }
        return path.map { $0.isOnWifi ? .notFound : .notOnWifi }
    }

    /// When ``problem(isOpen:now:)`` may change by itself.
    public func wakeAt(now: Duration) -> Duration? {
        guard let searchingSince, !isFound else { return nil }
        let due = searchingSince + Self.searchTime
        return due > now ? due : nil
    }
}
