import Foundation
import Network
import SimBridgeProtocol

/// One resolved or resolvable advertisement.
struct WifiService: Sendable, Hashable {
    /// Unique per registration.
    let id: String
    let endpoint: NWEndpoint
    let txt: [String: String]
    /// The Wi-Fi it was seen on.
    var interface: NWInterface?
}

/// What ``WifiConnector`` reports, in order.
enum WifiUpdate: Sendable, Equatable {
    case availability(WifiAvailability)
    /// Whether our phone is found; `isNew` when an advertisement appeared that was not there before.
    case matches(available: Bool, isNew: Bool)
    /// A connection was made, or not.
    case connect(ConnectFailure?)
}

enum WifiBrowserEvent: Sendable {
    case availability(WifiAvailability)
    /// The complete current list.
    case services([WifiService])
}

/// Finds `_simbridge._tcp` services. ``BonjourBrowser`` is the real one.
protocol WifiBrowser: Sendable {
    /// Single consumer.
    var events: AsyncStream<WifiBrowserEvent> { get }
    /// The system may ask for Local Network permission now.
    func start()
    func stop()
}

/// Keeps the advertisements of our phone and connects to one of them.
actor WifiConnector: LinkConnector {
    /// Advertisements are unauthenticated; this bounds what others on the network can make us keep.
    private static let maxServices = 64

    private let browser: any WifiBrowser
    private let clock: any LinkClock
    private var eventTask: Task<Void, Never>?
    private var deviceID: Data?
    private var services: [WifiService] = []
    private var matches: [WifiService] = []
    /// Failed advertisements, by order of the last failure.
    private var failures: [String: UInt64] = [:]
    private var failureCount: UInt64 = 0
    /// Advertisements to which the usual way got no answer: the next attempt insists on their Wi-Fi, in case a VPN took the
    /// usual one. And the other way round.
    private var overInterface: Set<String> = []
    /// Single consumer.
    nonisolated let updates: AsyncStream<WifiUpdate>
    private let updateContinuation: AsyncStream<WifiUpdate>.Continuation

    init(browser: any WifiBrowser, clock: any LinkClock) {
        self.browser = browser
        self.clock = clock
        (updates, updateContinuation) = AsyncStream.makeStream()
    }

    /// Looks for the phone with `deviceID`.
    func start(deviceID: Data) {
        if self.deviceID != deviceID {
            self.deviceID = deviceID
            failures = [:]
            updateMatches()
        }
        if eventTask == nil {
            eventTask = Task { [weak self, events = browser.events] in
                for await event in events { await self?.handle(event) }
            }
        }
        browser.start()
    }

    func stop() {
        browser.stop()
        services = []
        updateMatches()
    }

    func connect() async throws -> any LinkTransport {
        // The one that failed longest ago, or never, first.
        guard let service = matches.min(by: { (failures[$0.id] ?? 0, $0.id) < (failures[$1.id] ?? 0, $1.id) }) else {
            throw LinkError.transport
        }
        do {
            let transport = try await TCPTransport.open(
                service.endpoint, on: overInterface.contains(service.id) ? service.interface : nil, candidate: .service(service.id), clock: clock
            )
            updateContinuation.yield(.connect(nil))
            return transport
        } catch {
            if !(error is CancellationError) {
                let failure = Self.failure(error)
                if failure != .refused { overInterface.formSymmetricDifference([service.id]) }
                updateContinuation.yield(.connect(failure))
            }
            penalize(.service(service.id))
            throw error
        }
    }

    private static func failure(_ error: any Error) -> ConnectFailure {
        if case LinkError.timedOut = error { return .noAnswer }
        return (error as? TCPTransport.Failure)?.failure ?? .other
    }

    func penalize(_ candidate: Candidate) {
        guard case .service(let id) = candidate else { return }
        failureCount += 1
        failures[id] = failureCount
    }

    func forgive(_ candidate: Candidate) {
        if case .service(let id) = candidate { failures[id] = nil }
    }

    private func handle(_ event: WifiBrowserEvent) {
        switch event {
        case .availability(let availability):
            updateContinuation.yield(.availability(availability))
        case .services(let found):
            services = Array(found.prefix(Self.maxServices))
            updateMatches()
        }
    }

    private func updateMatches() {
        let known = Set(matches.map(\.id))
        let hadMatches = !matches.isEmpty
        matches = deviceID.map { id in services.filter { WifiDiscovery.matches(txt: $0.txt, deviceID: id) } } ?? []
        let ids = Set(matches.map(\.id))
        failures = failures.filter { ids.contains($0.key) }
        overInterface.formIntersection(ids)
        let isNew = !ids.subtracting(known).isEmpty
        if isNew || hadMatches != !matches.isEmpty { updateContinuation.yield(.matches(available: !matches.isEmpty, isNew: isNew)) }
    }
}

/// `NWBrowser` for the SimBridge service.
final class BonjourBrowser: WifiBrowser, @unchecked Sendable {
    let events: AsyncStream<WifiBrowserEvent>
    private let continuation: AsyncStream<WifiBrowserEvent>.Continuation
    private let queue = DispatchQueue(label: "dev.simbridge.bonjour")
    /// Only touched on `queue`.
    private var browser: NWBrowser?
    /// Only touched on `queue`.
    private var wanted = false

    init() {
        (events, continuation) = AsyncStream.makeStream()
    }

    func start() {
        queue.async { [self] in
            wanted = true
            guard browser == nil else { return }
            startBrowser()
        }
    }

    func stop() {
        queue.async { [self] in
            wanted = false
            browser?.cancel()
            browser = nil
        }
    }

    private func startBrowser() {
        let parameters = NWParameters()
        parameters.prohibitedInterfaceTypes = [.cellular]
        parameters.includePeerToPeer = false
        let browser = NWBrowser(
            for: .bonjourWithTXTRecord(type: WifiDiscovery.serviceType, domain: nil),
            using: parameters
        )
        self.browser = browser
        browser.stateUpdateHandler = { [weak self, weak browser] state in
            guard let self, let browser, browser === self.browser else { return }
            self.stateChanged(state)
        }
        browser.browseResultsChangedHandler = { [weak self, weak browser] results, _ in
            guard let self, let browser, browser === self.browser else { return }
            self.continuation.yield(.services(results.compactMap(Self.service(for:))))
        }
        browser.start(queue: queue)
    }

    private func stateChanged(_ state: NWBrowser.State) {
        switch state {
        case .ready:
            continuation.yield(.availability(.ready))
        case .waiting(let error):
            continuation.yield(.availability(Self.isDenied(error) ? .denied : .unknown))
        case .failed(let error):
            browser?.cancel()
            browser = nil
            continuation.yield(.availability(Self.isDenied(error) ? .denied : .unknown))
            continuation.yield(.services([]))
            queue.asyncAfter(deadline: .now() + 2) { [weak self] in
                guard let self, self.browser == nil, self.wanted else { return }
                self.startBrowser()
            }
        default:
            break
        }
    }

    static func isDenied(_ error: NWError) -> Bool {
        if case .dns(let code) = error { return code == DNSServiceErrorType(kDNSServiceErr_PolicyDenied) }
        return false
    }

    static func service(for result: NWBrowser.Result) -> WifiService? {
        guard case .service(let name, let type, let domain, _) = result.endpoint,
              case .bonjour(let record) = result.metadata else { return nil }
        // `interface` is dropped from the id: the same registration may be seen on several interfaces.
        // Any other kind of interface (this iPhone's own hotspot) is left to the system.
        let wifi = result.interfaces.first { $0.type == .wifi }
        return WifiService(id: "\(name).\(type).\(domain)", endpoint: result.endpoint, txt: record.dictionary, interface: wifi)
    }
}

/// A TCP connection to the phone.
final class TCPTransport: LinkTransport {
    let connectedAt: Duration
    let candidate: Candidate
    private let connection: NWConnection
    private let interface: NWInterface?
    private let clock: any LinkClock

    struct Failure: Error { let failure: ConnectFailure }

    var kind: TransportKind { .tcp }
    var framing: LinkFraming { .tcp }

    private init(connection: NWConnection, interface: NWInterface?, candidate: Candidate, connectedAt: Duration, clock: any LinkClock) {
        self.connection = connection
        self.interface = interface
        self.candidate = candidate
        self.connectedAt = connectedAt
        self.clock = clock
    }

    static var parameters: NWParameters {
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.connectionTimeout = 10
        // Notice a phone that left the Wi-Fi long before the 45 s idle timeout, so Bluetooth takes over.
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 5
        tcp.keepaliveInterval = 2
        tcp.keepaliveCount = 3
        // The same for sent data without an answer; keepalive does not run then.
        tcp.connectionDropTime = 10
        let parameters = NWParameters(tls: nil, tcp: tcp)
        // Local network only, but a personal hotspot counts as Wi-Fi and must work.
        parameters.prohibitedInterfaceTypes = [.cellular]
        parameters.includePeerToPeer = false
        parameters.preferNoProxies = true
        return parameters
    }

    /// Connects within the handshake timeout, which counts from the call.
    static func open(
        _ endpoint: NWEndpoint, on interface: NWInterface? = nil, candidate: Candidate, clock: any LinkClock
    ) async throws -> TCPTransport {
        let start = clock.now
        let parameters = parameters
        parameters.requiredInterface = interface
        let connection = NWConnection(to: endpoint, using: parameters)
        do {
            try await withDeadline(start + TransportLimits.handshakeTimeout, clock: clock) {
                try await connect(connection)
            }
        } catch {
            connection.cancel()
            throw error
        }
        return TCPTransport(connection: connection, interface: interface, candidate: candidate, connectedAt: start, clock: clock)
    }

    private static func connect(_ connection: NWConnection) async throws {
        let (states, continuation) = AsyncStream<NWConnection.State>.makeStream()
        connection.stateUpdateHandler = { continuation.yield($0) }
        connection.start(queue: DispatchQueue(label: "dev.simbridge.tcp", qos: .userInitiated))
        for await state in states {
            switch state {
            case .ready:
                connection.stateUpdateHandler = nil
                // This device left the Wi-Fi.
                connection.viabilityUpdateHandler = { [weak connection] viable in
                    if !viable { connection?.cancel() }
                }
                return
            case .failed(let error), .waiting(let error):
                // Waiting means "not now" (refused, no route); the selector retries.
                throw Failure(failure: Self.failure(error))
            case .cancelled:
                throw LinkError.transport
            default:
                continue
            }
        }
        throw CancellationError()
    }

    static func failure(_ error: NWError) -> ConnectFailure {
        guard case .posix(let code) = error else { return .other }
        switch code {
        case .ECONNREFUSED: return .refused
        case .ETIMEDOUT, .EHOSTUNREACH, .ENETUNREACH, .EHOSTDOWN: return .noAnswer
        default: return .other
        }
    }

    func receive() async throws -> Data? {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                connection.receive(minimumIncompleteLength: 1, maximumLength: 64 * 1024) { data, _, isComplete, error in
                    if let data, !data.isEmpty {
                        continuation.resume(returning: data)
                    } else if let error {
                        continuation.resume(throwing: error)
                    } else if isComplete {
                        continuation.resume(returning: nil)
                    } else {
                        continuation.resume(throwing: LinkError.transport)
                    }
                }
            }
        } onCancel: {
            connection.cancel()
        }
    }

    func write(_ chunk: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            connection.send(content: chunk, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    func close() { connection.cancel() }

    var unacknowledgedBytes: Int {
        (connection.metadata(definition: NWProtocolTCP.definition) as? NWProtocolTCP.Metadata).map { Int($0.availableSendBuffer) } ?? 0
    }

    func openAudio() async throws -> any LinkTransport {
        try await Self.open(connection.endpoint, on: interface, candidate: candidate, clock: clock)
    }
}
