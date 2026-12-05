import Foundation
import Network
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// The real Kotlin responder in its own process: `android/link/harness.sh`.
final class KotlinPhone: @unchecked Sendable {
    /// Set by `scripts/interop.sh`. Plain `swift test` needs no Java.
    static let isEnabled = ProcessInfo.processInfo.environment["SIMBRIDGE_INTEROP"] != nil

    private static let script: URL = {
        if let path = ProcessInfo.processInfo.environment["SIMBRIDGE_HARNESS"] { return URL(fileURLWithPath: path) }
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        return root.appendingPathComponent("android/link/harness.sh")
    }()

    private let process = Process()
    private let input = Pipe()
    private let output = Pipe()
    private let state = OSAllocatedUnfairLock(initialState: (lines: [String](), rest: Data()))

    /// Times in milliseconds; nil is what the spec says.
    init(ping: Int? = nil, idle: Int? = nil, handshake: Int? = nil, options: [String] = []) async throws {
        signal(SIGPIPE, SIG_IGN)
        process.executableURL = URL(fileURLWithPath: "/bin/sh")
        var arguments = [Self.script.path, "--minutes", "10"] + options
        for (name, value) in [("--ping-ms", ping), ("--idle-ms", idle), ("--handshake-ms", handshake)] {
            if let value { arguments += [name, "\(value)"] }
        }
        process.arguments = arguments
        process.environment = ProcessInfo.processInfo.environment.merging(["HARNESS_SKIP_BUILD": "1"]) { $1 }
        process.standardInput = input
        // Inherited, it would keep `swift test` waiting for ever when the test process dies without ending this one.
        process.standardError = FileHandle.nullDevice
        process.standardOutput = output
        output.fileHandleForReading.readabilityHandler = { [state] handle in
            let data = handle.availableData
            if data.isEmpty { handle.readabilityHandler = nil }
            state.withLock { state in
                state.rest += data
                while let end = state.rest.firstIndex(of: 0x0a) {
                    state.lines.append(String(decoding: state.rest[..<end], as: UTF8.self))
                    state.rest = Data(state.rest[(end + 1)...])
                }
            }
        }
        try process.run()
        await wait("PAIR_URL ")
    }

    deinit {
        output.fileHandleForReading.readabilityHandler = nil
        // Also when it was frozen by the test.
        kill(process.processIdentifier, SIGKILL)
    }

    var lines: [String] { state.withLock { $0.lines } }
    func lines(_ prefix: String) -> [String] { lines.filter { $0.hasPrefix(prefix) } }

    func wait(_ prefix: String, count: Int = 1, _ location: SourceLocation = #_sourceLocation) async {
        await soon("\(count)x \(prefix) in \(self.lines.suffix(8))", location) { self.lines(prefix).count >= count }
    }

    func command(_ line: String) { input.fileHandleForWriting.write(Data((line + "\n").utf8)) }

    /// Sends exactly this message, with the request id it has.
    func send(_ envelope: SBEnvelope, on kind: String = "TCP") throws {
        command("envelope \(kind) \(try (envelope.serializedBytes() as Data).hex)")
    }

    func freeze() { kill(process.processIdentifier, SIGSTOP) }
    func thaw() { kill(process.processIdentifier, SIGCONT) }

    /// A new server with the same keys on a new port. Returns when it listens.
    func restart() async {
        let before = lines("BONJOUR ").count
        command("restart")
        await wait("BONJOUR ", count: before + 1)
    }

    /// `status` as of now: everything the phone was told before is done.
    func status(_ location: SourceLocation = #_sourceLocation) async -> String {
        let before = lines("STATUS ").count
        command("status")
        await wait("STATUS ", count: before + 1, location)
        return lines("STATUS ").last ?? ""
    }

    var pairURLs: [String] { lines("PAIR_URL ").map { String($0.dropFirst(9)) } }
    var url: String { pairURLs.last ?? "" }
    var offer: PairingOffer { get throws { try PairingOffer(url: url) } }

    /// A new code.
    func newURL() async -> String {
        let before = pairURLs.count
        command("pair")
        await wait("PAIR_URL ", count: before + 1)
        return url
    }

    var port: UInt16 { UInt16(lines("PORT ").last!.dropFirst(5))! }
    private func radio(_ name: String) -> UInt16 {
        let field = lines("RADIO ").last!.split(separator: " ").first { $0.hasPrefix(name + "=") }!
        return UInt16(field.dropFirst(name.count + 1))!
    }
    var gattPort: UInt16 { radio("gatt") }
    var l2capPort: UInt16 { radio("l2cap") }

    /// What the advertisement of the phone looks like, with the port of a proxy if there is one.
    func service(port: UInt16? = nil, name: String = "") -> WifiService {
        let txt = lines("TXT ").last!.dropFirst(4).split(separator: " ").map { $0.split(separator: "=", maxSplits: 1) }
        return WifiService(
            id: txt.map(String.init(describing:)).joined() + name, endpoint: local(port ?? self.port),
            txt: Dictionary(uniqueKeysWithValues: txt.map { (String($0[0]), String($0[1])) })
        )
    }
}

/// Like `eventually`, with time for a loaded machine and another process.
func soon(
    _ what: @autoclosure () -> String = "condition", _ location: SourceLocation = #_sourceLocation,
    _ condition: () async -> Bool
) async {
    let end = ContinuousClock.now + .seconds(20)
    while ContinuousClock.now < end {
        if await condition() { return }
        try? await Task.sleep(for: .milliseconds(5))
    }
    Issue.record("not reached: \(what())", sourceLocation: location)
}

func local(_ port: UInt16) -> NWEndpoint { .hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!) }

/// Real time, `factor` times as fast: every time limit of this side becomes that much shorter.
struct FastClock: LinkClock {
    let factor: Double
    private let origin = ContinuousClock.now

    var now: Duration { origin.duration(to: .now) * factor }
    func sleep(until deadline: Duration) async throws {
        try await Task.sleep(until: origin.advanced(by: deadline / factor), tolerance: .milliseconds(1), clock: .continuous)
    }
}

/// The app: the real `LinkClient`, without a radio, Bonjour and Keychain.
final class App: Sendable {
    enum Acks: Sendable { case atOnce, never }

    let storage: MemoryStorage
    let browser = FakeBrowser()
    let radio: BridgeCentral?
    let client: LinkClient
    private let collected = OSAllocatedUnfairLock(initialState: [IncomingEnvelope]())
    private let happened = OSAllocatedUnfairLock(initialState: [LinkHistoryEvent]())
    var history: [LinkHistoryEvent] { happened.withLock { $0 } }

    init(
        storage: MemoryStorage = MemoryStorage(), speed: Double = 10, radio: BridgeCentral? = nil, acks: Acks = .atOnce
    ) {
        self.storage = storage
        self.radio = radio
        let off = FakeCentral()
        off.setPower(false)
        let clock: any LinkClock = speed == 1 ? SystemLinkClock() : FastClock(factor: speed)
        client = LinkClient(dependencies: .init(
            central: radio ?? off, browser: browser, paths: FakePaths(), storage: storage, keys: SoftwareKeys(), clock: clock, random: { 0 }
        ))
        Task { [happened, history = client.history] in
            for await event in history { happened.withLock { $0.append(event) } }
        }
        Task { [collected, envelopes = client.envelopes] in
            for await incoming in envelopes {
                collected.withLock { $0.append(incoming) }
                if acks == .atOnce { await incoming.acknowledge() }
            }
        }
    }

    /// Paired and connected over TCP.
    static func paired(
        with phone: KotlinPhone, speed: Double = 10, port: UInt16? = nil, acks: Acks = .atOnce
    ) async throws -> App {
        let app = App(speed: speed, acks: acks)
        app.browser.show([phone.service(port: port)])
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.tcp))
        return app
    }

    /// The same device after a relaunch of the app: nothing but the Keychain is left.
    func relaunched(speed: Double = 10, acks: Acks = .atOnce) async -> App {
        await client.stop()
        return App(storage: storage, speed: speed, acks: acks)
    }

    var incoming: [IncomingEnvelope] { collected.withLock { $0 } }
    var envelopes: [SBEnvelope] { incoming.map(\.envelope) }
    var received: [SBSmsMessage] {
        envelopes.compactMap { if case .smsReceived(let sms) = $0.payload { sms.message } else { nil } }
    }
    var statuses: [SBSmsStatus] {
        envelopes.compactMap { if case .smsStatus(let status) = $0.payload { status } else { nil } }
    }
    /// On which sessions a text came.
    func sessions(of text: String) -> [UInt64] {
        collected.withLock { $0.filter { $0.envelope.smsReceived.message.body == text }.map(\.session) }
    }

    func states(of id: String) -> [SBSmsStatus.State] { statuses.filter { $0.clientMessageID == id }.map(\.state) }
    var sims: [SBSimList] {
        envelopes.compactMap { if case .simList(let list) = $0.payload { list } else { nil } }
    }
    var deviceStatuses: [SBDeviceStatus] {
        envelopes.compactMap { if case .deviceStatus(let status) = $0.payload { status } else { nil } }
    }
    /// The call states that count, from CallStates and snapshots.
    var calls: [SBCallState.State] {
        var tracker = CallTracker()
        return incoming.flatMap { message -> [SBCallState.State] in
            switch message.envelope.payload {
            case .callState(let call): tracker.apply(call, on: message.session) ? [call.state] : []
            case .callSnapshot(let snapshot): tracker.apply(snapshot, on: message.session).updated.map(\.state)
            default: []
            }
        }
    }

    func reaches(_ phase: LinkState.Phase, _ location: SourceLocation = #_sourceLocation) async {
        await soon("phase \(phase)", location) { await self.client.state.phase == phase }
    }

    func sms(_ id: String, _ body: String, sim: Int32 = 1, to address: String = "+15550100") -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.sendSms.clientMessageID = id
        envelope.sendSms.body = body
        envelope.sendSms.address = address
        envelope.sendSms.subscriptionID = sim
        return envelope
    }

    func history(before: UInt64 = 0, limit: UInt32 = 0, thread: Int64 = 0) async throws -> SBSmsHistoryPage {
        var envelope = SBEnvelope()
        envelope.smsHistoryRequest.beforeDateMs = before
        envelope.smsHistoryRequest.limit = limit
        envelope.smsHistoryRequest.threadID = thread
        let reply = try await client.request(envelope, timeout: .seconds(300))
        guard case .smsHistoryPage(let page) = reply.payload else { throw LinkError.transport }
        return page
    }

    /// Everything the way the app asks for it.
    func allHistory(limit: UInt32, thread: Int64 = 0) async throws -> [SBSmsHistoryPage] {
        var pages: [SBSmsHistoryPage] = []
        var before: UInt64 = 0
        repeat {
            pages.append(try await history(before: before, limit: limit, thread: thread))
            before = pages.last!.messages.last?.dateMs ?? 0
        } while pages.last!.hasMore_p && pages.count < 1000
        return pages
    }
}

/// A TCP connection on loopback with plain reads and writes.
final class LocalSocket: ByteStream {
    let connection: NWConnection
    private let buffer = OSAllocatedUnfairLock(initialState: Data())

    private init(_ connection: NWConnection) { self.connection = connection }

    /// Takes over an accepted connection.
    init(accepted connection: NWConnection) {
        self.connection = connection
        connection.start(queue: DispatchQueue(label: "local-socket"))
    }

    static func open(_ port: UInt16) async throws -> LocalSocket {
        let parameters = NWParameters.tcp
        (parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options)?.noDelay = true
        let connection = NWConnection(to: local(port), using: parameters)
        let (states, continuation) = AsyncStream<NWConnection.State>.makeStream()
        connection.stateUpdateHandler = { continuation.yield($0) }
        connection.start(queue: DispatchQueue(label: "local-socket"))
        for await state in states {
            switch state {
            case .ready:
                connection.stateUpdateHandler = nil
                return LocalSocket(connection)
            case .failed, .cancelled, .waiting:
                connection.cancel()
                throw LinkError.transport
            default: continue
            }
        }
        throw CancellationError()
    }

    func receive() async throws -> Data? {
        await withCheckedContinuation { continuation in
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, _, _ in
                continuation.resume(returning: data?.isEmpty == false ? data : nil)
            }
        }
    }

    func write(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    func close() { connection.cancel() }

    /// Nil when the connection ended before that.
    func read(_ count: Int) async -> Data? {
        while buffer.withLock({ $0.count }) < count {
            guard let more = try? await receive() else { return nil }
            buffer.withLock { $0 += more }
        }
        return buffer.withLock { buffer in
            defer { buffer = Data(buffer.dropFirst(count)) }
            return Data(buffer.prefix(count))
        }
    }

    func readFrame() async -> Data? {
        guard let length = await read(4) else { return nil }
        return await read(Int(length.readBigEndian(offset: 0, length: 4)))
    }
}

/// An iPhone that follows no rule by itself: the Swift Initiator and whatever the test sends.
final class RawPeer {
    let socket: LocalSocket
    let channel: Channel
    private var initiator: Initiator
    private(set) var session: Session!

    init(
        port: UInt16, key: any StaticKeyAgreement, offer: PairingOffer, secret: Data? = nil, channel: Channel = .control
    ) async throws {
        self.channel = channel
        socket = try await LocalSocket.open(port)
        initiator = try Initiator(
            mode: secret == nil ? .resume : .pair, staticKey: key, responderStaticKey: offer.responderStaticKey,
            pairingSecret: secret
        )
        try await socket.write(Data([StreamPreface(channel: channel).rawValue]))
    }

    deinit { socket.close() }

    func send(_ message: Data) async throws {
        var frame = Data()
        withUnsafeBytes(of: UInt32(message.count).bigEndian) { frame.append(contentsOf: $0) }
        try await socket.write(frame + message)
    }

    /// ClientFinished is returned and not sent. Nil if the phone closed.
    func hello() async throws -> Data? {
        try await send(initiator.makeClientHello())
        guard let hello = await socket.readFrame(), let finished = await socket.readFrame() else { return nil }
        try initiator.receiveServerHello(hello)
        let (clientFinished, session) = try initiator.receiveServerFinished(finished)
        self.session = session
        return clientFinished
    }

    /// False if the phone closed before ClientFinished.
    @discardableResult
    func handshake() async throws -> Bool {
        guard let finished = try await hello() else { return false }
        try await send(finished)
        return true
    }

    func seal(_ plaintext: Data) throws -> Data { try session.sealer(for: channel).seal(plaintext) }

    func send(_ envelope: SBEnvelope) async throws { try await send(seal(envelope.serializedBytes())) }

    /// Nil if the phone closed.
    func receive() async throws -> SBEnvelope? {
        guard let record = await socket.readFrame() else { return nil }
        return try SBEnvelope(serializedBytes: session.opener(for: channel).open(record))
    }

    func receive(where matches: (SBEnvelope) -> Bool) async throws -> SBEnvelope? {
        while let envelope = try await receive() { if matches(envelope) { return envelope } }
        return nil
    }

    /// Everything until the Pong of a new Ping, without it. Pings are answered before what the app has to do.
    func receiveUpToPong() async throws -> [SBEnvelope] { try await receiveUpToReply(ping(0)) }

    /// Everything until the answer to a request, without it: everything that R did before is there.
    func receiveUpToPage() async throws -> [SBEnvelope] {
        var request = SBEnvelope()
        request.smsHistoryRequest.limit = 1
        return try await receiveUpToReply(request)
    }

    private func receiveUpToReply(_ request: SBEnvelope) async throws -> [SBEnvelope] {
        let id = UInt64.random(in: 1_000_000..<2_000_000)
        var request = request
        request.requestID = id
        try await send(request)
        var got: [SBEnvelope] = []
        while let envelope = try await receive() {
            if envelope.inReplyTo == id { return got }
            got.append(envelope)
        }
        throw LinkError.connectionLost
    }

    /// True if the phone closes, whatever it sends before.
    func isClosed() async -> Bool {
        while await socket.readFrame() != nil {}
        return true
    }

    func ping(_ id: UInt64) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.requestID = id
        envelope.ping.sentAtMs = id
        return envelope
    }
}

/// A network between the two that can fail.
final class Proxy: Sendable {
    private struct State {
        var target: UInt16
        var pairs: [(near: LocalSocket, far: LocalSocket)] = []
        /// Bytes that may still pass on the next connections; then they are cut.
        var budgets: [Int] = []
        var accepted = 0
        var air = Air()
    }
    /// How bad it is now.
    struct Air: Sendable {
        /// Nothing passes, and nothing is said.
        var isStalled = false
        /// kbit/s, each direction of each connection.
        var rate: Double?
        /// At most so many ms for each piece.
        var jitter = 0.0
    }
    private let state: OSAllocatedUnfairLock<State>
    private let listener: NWListener
    let port: UInt16

    init(to target: UInt16) async throws {
        state = .init(initialState: State(target: target))
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        let listener = try NWListener(using: parameters)
        let (states, continuation) = AsyncStream<NWListener.State>.makeStream()
        listener.stateUpdateHandler = { continuation.yield($0) }
        let (connections, accepted) = AsyncStream<NWConnection>.makeStream()
        listener.newConnectionHandler = { accepted.yield($0) }
        listener.start(queue: DispatchQueue(label: "proxy"))
        for await state in states {
            if case .ready = state { break }
            if case .failed(let error) = state { throw error }
        }
        self.listener = listener
        port = listener.port!.rawValue
        Task { [state] in
            for await connection in connections {
                let near = LocalSocket(accepted: connection)
                let (target, budget) = state.withLock { state in
                    state.accepted += 1
                    return (state.target, state.budgets.isEmpty ? nil : state.budgets.removeFirst())
                }
                guard let far = try? await LocalSocket.open(target) else {
                    near.close()
                    continue
                }
                let left = OSAllocatedUnfairLock(initialState: budget ?? .max)
                state.withLock { $0.pairs.append((near, far)) }
                for (from, to) in [(near, far), (far, near)] {
                    Task {
                        while let data = try? await from.receive() {
                            let air = state.withLock { $0.air }
                            let wait = (air.rate.map { Double(data.count * 8) / $0 } ?? 0) + (air.jitter > 0 ? .random(in: 0...air.jitter) : 0)
                            if wait > 0 { try? await Task.sleep(for: .milliseconds(wait), tolerance: .zero) }
                            while state.withLock({ $0.air.isStalled }) { try? await Task.sleep(for: .milliseconds(5)) }
                            let allowed = left.withLock { left in
                                defer { left -= min(left, data.count) }
                                return min(left, data.count)
                            }
                            do { if allowed > 0 { try await to.write(data.prefix(allowed)) } } catch { break }
                            if allowed < data.count { break }
                        }
                        near.close()
                        far.close()
                    }
                }
            }
        }
    }

    deinit { listener.cancel() }

    var accepted: Int { state.withLock { $0.accepted } }

    func air(_ change: @Sendable (inout Air) -> Void) { state.withLock { change(&$0.air) } }

    /// The next connections end after so many bytes, in both directions together.
    func limit(_ budgets: [Int]) { state.withLock { $0.budgets = budgets } }

    func cut() {
        let pairs = state.withLock { state in
            defer { state.pairs = [] }
            return state.pairs
        }
        for pair in pairs {
            pair.near.connection.forceCancel()
            pair.far.connection.forceCancel()
        }
    }
}

/// Bluetooth over the loopback sockets of the harness (`RadioBridge.kt`).
final class BridgeCentral: BLECentral {
    private struct State {
        var gattPort: UInt16
        var l2capPort: UInt16
        var powered = true
        var sockets: [UUID: LocalSocket] = [:]
        var writes: [UUID: CheckedContinuation<Void, any Error>] = [:]
        var notifications = 0
        var resets = 0
        var largest = 0
    }
    let queue = DispatchSerialQueue(label: "bridge-ble")
    /// Not the closure itself: every access through the generic lock would wrap it once more, until the chain overflows the stack.
    private struct Handler: Sendable { var call: @Sendable (BLEEvent) -> Void = { _ in } }
    private let handler = OSAllocatedUnfairLock(initialState: Handler())
    private let state: OSAllocatedUnfairLock<State>
    private let id = UUID()
    private let mtu: Int

    init(_ phone: KotlinPhone, mtu: Int = 185) {
        self.mtu = mtu
        state = .init(initialState: State(gattPort: phone.gattPort, l2capPort: phone.l2capPort))
    }

    func handleEvents(_ handler: @escaping @Sendable (BLEEvent) -> Void) { queue.async { [self] in self.handler.withLock { $0.call = handler } } }
    private func send(_ event: BLEEvent) { queue.async { [self] in handler.withLock { $0.call }(event) } }

    /// After a restart of the phone.
    func follow(_ phone: KotlinPhone) {
        let (gatt, l2cap) = (phone.gattPort, phone.l2capPort)
        state.withLock {
            $0.gattPort = gatt
            $0.l2capPort = l2cap
        }
    }

    var notifications: Int { state.withLock { $0.notifications } }
    var resets: Int { state.withLock { $0.resets } }
    var largestNotification: Int { state.withLock { $0.largest } }

    /// Out of range.
    func dropLink() { disconnect(id) }

    func setPower(_ on: Bool) {
        state.withLock { $0.powered = on }
        if !on { disconnect(id) }
        self.send(.availability(on ? .ready : .poweredOff))
    }

    private func disconnect(_ id: UUID) {
        let (socket, write) = state.withLock { ($0.sockets.removeValue(forKey: id), $0.writes.removeValue(forKey: id)) }
        write?.resume(throwing: LinkError.transport)
        guard let socket else { return }
        socket.close()
        self.send(.disconnected(id))
    }

    // MARK: BLECentral

    func start() { self.send(.availability(state.withLock { $0.powered } ? .ready : .poweredOff)) }
    func scan() { if state.withLock({ $0.powered }) { self.send(.discovered(id)) } }
    func stopScan() {}
    func connectedPeripherals() async -> [UUID] { [] }

    func connect(_ id: UUID, delay: Duration?) {
        let port = state.withLock { $0.gattPort }
        Task { [mtu, state] in
            guard let socket = try? await LocalSocket.open(port),
                  (try? await Self.send("M", Data([UInt8(mtu >> 8), UInt8(mtu & 0xff)]), socket)) != nil else {
                self.send(.connectFailed(id))
                return
            }
            state.withLock { $0.sockets[id] = socket }
            self.send(.connected(id))
            while let header = await socket.read(5) {
                guard let value = await socket.read(Int(header.readBigEndian(offset: 1, length: 4))) else { break }
                switch header[0] {
                case UInt8(ascii: "n"):
                    state.withLock {
                        $0.notifications += 1
                        if value == Reassembler.reset { $0.resets += 1 }
                        $0.largest = max($0.largest, value.count)
                    }
                    self.send(.notification(id, value))
                case UInt8(ascii: "w"):
                    let write = state.withLock { $0.writes.removeValue(forKey: id) }
                    if value == Data([1]) { write?.resume() } else { write?.resume(throwing: LinkError.transport) }
                default: break
                }
            }
            if state.withLock({ $0.sockets[id] === socket }) { self.disconnect(id) }
        }
    }

    func cancel(_ id: UUID) { disconnect(id) }
    func discover(_ id: UUID) async throws { _ = try socket(id) }

    func readInfo(_ id: UUID) async throws -> Data {
        _ = try socket(id)
        let psm = state.withLock { $0.l2capPort }
        return Data([1, UInt8(psm >> 8), UInt8(psm & 0xff)])
    }

    func enableNotifications(_ id: UUID) async throws { try await Self.send("N", Data([1]), socket(id)) }
    func writeLimit(_ id: UUID) async throws -> Int { mtu - 3 }

    func write(_ value: Data, to id: UUID) async throws {
        let socket = try socket(id)
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            state.withLock { $0.writes[id] = continuation }
            Task {
                do { try await Self.send("W", value, socket) } catch {
                    state.withLock { $0.writes.removeValue(forKey: id) }?.resume(throwing: error)
                }
            }
        }
    }

    func openL2CAP(_ id: UUID, psm: UInt16) async throws -> any ByteStream {
        _ = try socket(id)
        return try await LocalSocket.open(psm)
    }

    private func socket(_ id: UUID) throws -> LocalSocket {
        guard let socket = state.withLock({ $0.sockets[id] }) else { throw LinkError.transport }
        return socket
    }

    private static func send(_ op: Character, _ value: Data, _ socket: LocalSocket) async throws {
        var bytes = Data([op.asciiValue!])
        withUnsafeBytes(of: UInt32(value.count).bigEndian) { bytes.append(contentsOf: $0) }
        try await socket.write(bytes + value)
    }
}
