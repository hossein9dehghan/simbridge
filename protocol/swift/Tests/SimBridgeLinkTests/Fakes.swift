import Foundation
import Network
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// Time that moves only when the test says so.
final class ManualClock: LinkClock {
    private struct State {
        var now: Duration = .seconds(1000)
        var sleepers: [UInt64: (deadline: Duration, continuation: CheckedContinuation<Void, any Error>)] = [:]
        var nextID: UInt64 = 0
    }
    private let state = OSAllocatedUnfairLock(initialState: State())

    var now: Duration { state.withLock { $0.now } }

    func sleep(until deadline: Duration) async throws {
        let id = state.withLock { state in
            state.nextID += 1
            return state.nextID
        }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                let result: Result<Void, any Error>? = state.withLock { state in
                    if Task.isCancelled { return .failure(CancellationError()) }
                    if deadline <= state.now { return .success(()) }
                    state.sleepers[id] = (deadline, continuation)
                    return nil
                }
                if let result { continuation.resume(with: result) }
            }
        } onCancel: {
            state.withLock { $0.sleepers.removeValue(forKey: id) }?.continuation.resume(throwing: CancellationError())
        }
    }

    /// Time passes while the process does not run: no timer fires.
    func jump(_ duration: Duration) { state.withLock { $0.now += duration } }

    func advance(_ duration: Duration) {
        let due = state.withLock { state in
            state.now += duration
            let due = state.sleepers.filter { $0.value.deadline <= state.now }
            for id in due.keys { state.sleepers[id] = nil }
            return due.values.sorted { $0.deadline < $1.deadline }.map(\.continuation)
        }
        for continuation in due { continuation.resume() }
    }
}

struct SoftwareKeys: StaticKeyProvider {
    var fails = false
    func create() throws -> (key: any StaticKeyAgreement, handle: Data) {
        if fails { throw SimBridgeError.secureEnclaveUnavailable }
        let key = SoftwareStaticKey()
        return (key, key.privateKey.rawRepresentation)
    }
    func restore(handle: Data) throws -> any StaticKeyAgreement {
        SoftwareStaticKey(privateKey: try .init(rawRepresentation: handle))
    }
}

final class MemoryStorage: PairingStorage {
    struct State {
        var record: PairingRecord?
        var loadError: LinkError?
        var saveError: LinkError?
        var deletes = 0
    }
    let state: OSAllocatedUnfairLock<State>
    init(_ record: PairingRecord? = nil) { state = .init(initialState: State(record: record)) }

    var record: PairingRecord? { state.withLock { $0.record } }
    func set(_ change: @Sendable (inout State) -> Void) { state.withLock { change(&$0) } }

    func load() throws(LinkError) -> PairingRecord? {
        let (record, error) = state.withLock { ($0.record, $0.loadError) }
        if let error { throw error }
        return record
    }
    func save(_ record: PairingRecord) throws(LinkError) {
        let error = state.withLock { state in
            if state.saveError == nil { state.record = record }
            return state.saveError
        }
        if let error { throw error }
    }
    func delete() throws(LinkError) {
        state.withLock {
            $0.record = nil
            $0.deletes += 1
        }
    }
}

final class FakeBrowser: WifiBrowser {
    let events: AsyncStream<WifiBrowserEvent>
    private let continuation: AsyncStream<WifiBrowserEvent>.Continuation
    private let state = OSAllocatedUnfairLock(initialState: (running: false, services: [WifiService]()))

    init() { (events, continuation) = AsyncStream.makeStream() }

    var isRunning: Bool { state.withLock { $0.running } }

    func start() {
        let services = state.withLock { state in
            state.running = true
            return state.services
        }
        continuation.yield(.availability(.ready))
        continuation.yield(.services(services))
    }
    func stop() { state.withLock { $0.running = false } }

    func show(_ services: [WifiService]) {
        let running = state.withLock { state in
            state.services = services
            return state.running
        }
        if running { continuation.yield(.services(services)) }
    }
    func report(_ availability: WifiAvailability) { continuation.yield(.availability(availability)) }
}

final class FakePaths: PathObserver {
    let paths: AsyncStream<NetworkPath>
    private let continuation: AsyncStream<NetworkPath>.Continuation
    init() { (paths, continuation) = AsyncStream.makeStream() }
    func start() {}
    func show(_ path: NetworkPath) { continuation.yield(path) }
}

/// How the Android side behaves. Thread-safe; shared by the BLE and the TCP fakes.
final class FakePhone: Sendable {
    struct Behavior: Sendable {
        var staticKey: any StaticKeyAgreement = Fixed.responderStatic
        var paired: Set<Data> = [Fixed.initiatorStatic.publicKey]
        var secret: Data?
        /// Never answers.
        var silent = false
        /// Closes when it gets ClientFinished, without storing anything.
        var dropsClientFinished = false
        /// Never answers after the handshake.
        var muteAfterHandshake = false
        /// Closes right after it verified ClientFinished.
        var closesAfterHandshake = false
        var keepsOldAudio = false
        /// Speaks audio.md for these calls, and sends MEDIA back; otherwise every audio frame comes back as it is.
        var audioCalls: [String]?
        /// Knows "Two ways" of audio.md and Ping.use: MEDIA goes back on every way that flows, once.
        var knowsTwoWays = false
        /// Closes every JOIN.
        var refusesJoin = false
        /// Answers START with this instead.
        var startAnswer: Data?
        /// Sends no MEDIA back.
        var swallowsMedia = false
        /// Never answers START.
        var ignoresStart = false
        /// Stops reading after the handshake of an audio connection.
        var stallsAudio = false
        /// Does not see Acks, as if they were lost.
        var ignoresAcks = false
        /// Does not close when the other side sends Unpair.
        var ignoresUnpair = false
        /// Connections of these kinds neither answer nor send, and stay open: the network between is gone without a word.
        var frozen: Set<TransportKind> = []
        /// Writes for a session that is dead (see `State.dead`) fail, as transport.md asks.
        var refusesDead = false
        /// Flips a bit in the next chunk it sends once established.
        var tampersRecords = false
    }
    struct State {
        var behavior = Behavior()
        var received: [SBEnvelope] = []
        /// When each record of `audio` came.
        var audioTimes: [ContinuousClock.Instant] = []
        /// The transport of each received message.
        var receivedOn: [TransportKind] = []
        var audio: [Data] = []
        var handshakes = 0
        var connections = 0
        /// Connections whose session the phone has ended, with the connection below still up.
        var dead: Set<Int> = []
        /// Connections that sent anything.
        var hellos = 0
        var prefaces: [StreamPreface] = []
        var modes: [UInt8] = []
        /// Authenticated links, newest last: how to push bytes and how to close.
        var links: [Link] = []
        var audioLinks: [Link] = []
        /// Of the sound that is open, the ids of connections that flow.
        var flowing: Set<Int> = []
        var joins = 0
        var lastEchoed: UInt32?
    }
    struct Link: Sendable {
        let kind: TransportKind
        let id: Int
        let isOpen: @Sendable () -> Bool
        let send: @Sendable (SBEnvelope) -> Void
        let sendRaw: @Sendable (Data) -> Void
        let sendAudio: @Sendable (Data) -> Void
        let close: @Sendable () -> Void
    }

    let state = OSAllocatedUnfairLock(initialState: State())
    private let echo = DispatchQueue(label: "phone")

    /// On every way that flows.
    func sendBack(_ media: Data, index: UInt32) {
        let links = state.withLock { state -> [Link] in
            if let last = state.lastEchoed, index <= last { return [] }
            state.lastEchoed = index
            return state.audioLinks.filter { state.flowing.contains($0.id) }
        }
        echo.async { for link in links { link.sendAudio(media) } }
    }

    init(_ change: @Sendable (inout Behavior) -> Void = { _ in }) { state.withLock { change(&$0.behavior) } }

    func set(_ change: @Sendable (inout Behavior) -> Void) { state.withLock { change(&$0.behavior) } }
    var received: [SBEnvelope] { state.withLock { $0.received } }
    var texts: [String] {
        received.compactMap { if case .sendSms(let sms) = $0.payload { sms.body } else { nil } }
    }
    var audio: [Data] { state.withLock { $0.audio } }
    var handshakes: Int { state.withLock { $0.handshakes } }
    var connections: Int { state.withLock { $0.connections } }
    var modes: [UInt8] { state.withLock { $0.modes } }
    var prefaces: [StreamPreface] { state.withLock { $0.prefaces } }
    var links: [Link] { state.withLock { $0.links } }
    func open(_ kind: TransportKind) -> Link? { links.last { $0.kind == kind && $0.isOpen() } }
    var openKinds: Set<TransportKind> { Set(links.filter { $0.isOpen() }.map(\.kind)) }
    /// transport.md: the receiver of Unpair deletes the key and closes every session.
    func unpaired(by key: Data) {
        let others = state.withLock { state -> [Link] in
            state.behavior.paired.remove(key)
            return state.links + state.audioLinks
        }
        Task { for link in others { link.close() } }
    }
    /// The field bug of 2026-11-23: the sessions end and the connections stay.
    func endSessionsQuietly() { state.withLock { state in state.dead.formUnion(state.links.map(\.id)) } }
    /// transport.md: unsolicited messages go on IP when it is open, otherwise on BLE.
    func send(_ envelope: SBEnvelope) { (open(.tcp) ?? open(.ble))?.send(envelope) }
    /// Everything received of one kind of message, with its transport.
    func acks() -> [(kind: TransportKind, inReplyTo: UInt64, requestID: UInt64)] {
        state.withLock { state in
            zip(state.received, state.receivedOn).compactMap { envelope, kind in
                envelope.payload == .ack(SBAck()) ? (kind, envelope.inReplyTo, envelope.requestID) : nil
            }
        }
    }
    func kinds(of text: String) -> [TransportKind] {
        state.withLock { state in
            zip(state.received, state.receivedOn).filter { $0.0.sendSms.body == text }.map(\.1)
        }
    }
}

/// One connection of a ``FakePhone`` on any transport.
final class FakePhoneConnection: Sendable {
    private struct State {
        var side: PhoneSide
        var established = false
        var closed = false
        var started = false
    }
    private let phone: FakePhone
    private let kind: TransportKind
    private let state: OSAllocatedUnfairLock<State>
    private let write: @Sendable (Data) -> Void
    private let hangUp: @Sendable () -> Void
    private let id: Int

    init(
        phone: FakePhone, kind: TransportKind, framing: LinkFraming,
        write: @escaping @Sendable (Data) -> Void, hangUp: @escaping @Sendable () -> Void
    ) {
        self.phone = phone
        self.kind = kind
        self.write = write
        self.hangUp = hangUp
        let behavior = phone.state.withLock { state in
            state.connections += 1
            return (state.behavior, state.connections)
        }
        id = behavior.1
        state = .init(initialState: State(side: try! PhoneSide(
            framing: framing, staticKey: behavior.0.staticKey, paired: behavior.0.paired, secret: behavior.0.secret
        )))
    }

    func receive(_ chunk: Data) {
        let behavior = phone.state.withLock { $0.behavior }
        if behavior.silent || behavior.frozen.contains(kind) || isDead { return }
        // Writing under the lock keeps the chunks in order.
        let ok = state.withLock { state -> Bool in
            guard !state.closed else { return true }
            if !state.started {
                state.started = true
                phone.state.withLock { $0.hellos += 1 }
            }
            let hadSession = state.side.session != nil
            do {
                let hadPreface = state.side.preface != nil
                let output = try state.side.receive(chunk)
                if !hadPreface, let preface = state.side.preface {
                    phone.state.withLock { $0.prefaces.append(preface) }
                }
                if output.established {
                    if behavior.dropsClientFinished { return false }
                    state.established = true
                    register(&state)
                    if behavior.closesAfterHandshake { return false }
                }
                output.chunks.forEach(write)
                if behavior.muteAfterHandshake, hadSession || output.established { return true }
                for envelope in output.envelopes {
                    if behavior.ignoresAcks, envelope.payload == .ack(SBAck()) { continue }
                    phone.state.withLock {
                        $0.received.append(envelope)
                        $0.receivedOn.append(kind)
                    }
                    if envelope.payload == .unpair(SBUnpair()), !behavior.ignoresUnpair {
                        phone.unpaired(by: state.side.initiatorKey!)
                        return false
                    }
                    if var answer = PhoneSide.answer(to: envelope) {
                        if behavior.knowsTwoWays, case .pong = answer.payload { answer.pong.features = 3 }
                        var chunks = try state.side.seal(answer)
                        if behavior.tampersRecords { chunks[chunks.count - 1][chunks[chunks.count - 1].count - 1] ^= 1 }
                        chunks.forEach(write)
                    }
                }
                for frame in output.audio {
                    phone.state.withLock {
                        $0.audio.append(frame)
                        $0.audioTimes.append(.now)
                    }
                    guard let calls = behavior.audioCalls else {
                        try state.side.seal(frame).forEach(write)
                        continue
                    }
                    switch try AudioMessage(plaintext: frame) {
                    case .start(let codec, let callID):
                        guard calls.contains(callID), codec == AudioCodec(for: kind) else { return false }
                        phone.state.withLock {
                            $0.flowing = [id]
                            $0.lastEchoed = nil
                        }
                        if !behavior.ignoresStart { try state.side.seal(behavior.startAnswer ?? frame).forEach(write) }
                    case .media(let index, _) where behavior.knowsTwoWays: if !behavior.swallowsMedia { phone.sendBack(frame, index: index) }
                    case .join(let codec, let callID) where behavior.knowsTwoWays:
                        phone.state.withLock { $0.joins += 1 }
                        guard calls.contains(callID), codec == AudioCodec(for: kind), !behavior.refusesJoin else { return false }
                        try state.side.seal(frame).forEach(write)
                    case .flow(let on) where behavior.knowsTwoWays:
                        phone.state.withLock { if on { $0.flowing.insert(id) } else { $0.flowing.remove(id) } }
                    case .media: if !behavior.swallowsMedia { try state.side.seal(frame).forEach(write) }
                    case .stop: return false
                    case .join, .flow, .report: return false // a phone that knows one way only
                    }
                }
                return true
            } catch {
                return false
            }
        }
        if !ok { close() }
    }

    var isDead: Bool { phone.state.withLock { $0.dead.contains(id) } }

    var isStalled: Bool {
        phone.state.withLock { $0.behavior.stallsAudio } && state.withLock { $0.established && $0.side.channel == .audio }
    }

    /// The other end went away.
    func ended() { state.withLock { $0.closed = true } }

    func close() {
        let first = state.withLock { state in
            defer { state.closed = true }
            return !state.closed
        }
        if first { hangUp() }
    }

    private func register(_ state: inout State) {
        let link = FakePhone.Link(
            kind: kind, id: id, isOpen: { self.state.withLock { !$0.closed } },
            send: { envelope in
                self.state.withLock { state in
                    var envelope = envelope
                    if envelope.requestID == 0 { envelope.requestID = 900_000 }
                    guard !state.closed, let chunks = try? state.side.seal(envelope) else { return }
                    chunks.forEach(self.write)
                }
            },
            sendRaw: { data in self.state.withLock { _ in self.write(data) } },
            sendAudio: { plaintext in
                self.state.withLock { state in
                    guard !state.closed, let chunks = try? state.side.seal(plaintext) else { return }
                    chunks.forEach(self.write)
                }
            },
            close: { self.close() }
        )
        let key = state.side.initiatorKey!
        let secret = state.side.session?.mode == .pair
        let isControl = state.side.channel == .control
        let replaced = phone.state.withLock { phone -> [FakePhone.Link] in
            phone.handshakes += 1
            phone.modes.append(secret ? 1 : 2)
            if secret {
                phone.behavior.paired.insert(key)
                phone.behavior.secret = nil
            }
            guard isControl else {
                // transport.md: at most one audio connection, or one on each way.
                let older = phone.behavior.knowsTwoWays ? phone.audioLinks.filter { $0.kind == link.kind } : phone.audioLinks
                defer { phone.audioLinks = phone.audioLinks.filter { open in !older.contains { $0.id == open.id } } + [link] }
                return phone.behavior.keepsOldAudio ? [] : older
            }
            defer { phone.links.append(link) }
            // transport.md: a newer control session replaces only the older one of the same kind.
            return phone.links.filter { $0.kind == link.kind }
        }
        for old in replaced { old.close() }
    }
}

/// An in-memory BLE world.
final class FakeCentral: BLECentral {
    struct Peripheral: Sendable {
        var phone: FakePhone
        /// In radio range: connecting completes.
        var reachable = true
        /// Found by scanning.
        var advertises = true
        var info = Data([1, 0, 0])
        var completeService = true
        var notifyFails = false
        var discoverHangs = false
        var connectFails = false
        var writeFails = false
        var limit = 182
        var l2cap = false
        /// Only this one; nil accepts any.
        var psm: UInt16?
        /// How its L2CAP channels carry bytes; nil at once.
        var radio: RadioPipe.Air?
    }
    struct State {
        var peripherals: [UUID: Peripheral] = [:]
        var powered = true
        var scanning = false
        var pendingConnects: Set<UUID> = []
        var connections: [UUID: FakePhoneConnection] = [:]
        var log: [String] = []
        var hintsKnown: Set<UUID> = []
        var connectCounts: [UUID: Int] = [:]
        var maxPending = 0
        var writes: [Data] = []
        var hanging: [UUID: CheckedContinuation<Void, any Error>] = [:]
        var pipes: [UUID: [MemoryPipe]] = [:]
        var radios: [RadioPipe] = []
        /// iOS reports each peripheral once in a scan.
        var reported: Set<UUID> = []
        var handler: (@Sendable (BLEEvent) -> Void)?
        var early: [BLEEvent] = []
        /// What is asked of the system while it calls back, after the name of the event.
        var callback: String?
        var inCallbacks: [String] = []
        var delays: [Duration?] = []
        /// Asked to begin later; `elapse()` is later.
        var delayed: Set<UUID> = []
    }

    let queue = DispatchSerialQueue(label: "fake-ble")
    let state = OSAllocatedUnfairLock(initialState: State())

    func handleEvents(_ handler: @escaping @Sendable (BLEEvent) -> Void) {
        queue.async { [self] in
            let early = state.withLock { state in
                state.handler = handler
                defer { state.early = [] }
                return state.early
            }
            early.forEach(call)
        }
    }

    private func send(_ event: BLEEvent) { queue.async { [self] in call(event) } }

    private func call(_ event: BLEEvent) {
        let handler = state.withLock { state -> (@Sendable (BLEEvent) -> Void)? in
            if case .discovered(let id) = event, !state.reported.insert(id).inserted { return { _ in } }
            if state.handler == nil { state.early.append(event) }
            state.callback = String("\(event)".prefix { $0 != "(" })
            return state.handler
        }
        handler?(event)
        state.withLock { $0.callback = nil }
    }

    /// What was asked inside the callback of this event, all times together.
    func asked(in event: String) -> [String] {
        state.withLock { $0.inCallbacks.filter { $0.hasPrefix(event + " ") }.map { String($0.dropFirst(event.count + 1)) } }
    }
    func forgetCallbacks() { state.withLock { $0.inCallbacks = [] } }
    var delays: [Duration?] { state.withLock { $0.delays } }

    // MARK: test controls

    func add(_ phone: FakePhone, _ change: (inout Peripheral) -> Void = { _ in }) -> UUID {
        let id = UUID()
        var peripheral = Peripheral(phone: phone)
        change(&peripheral)
        let scanning = state.withLock { [peripheral] state in
            state.peripherals[id] = peripheral
            return state.scanning
        }
        if scanning, peripheral.advertises { send(.discovered(id)) }
        return id
    }
    func change(_ id: UUID, _ change: @Sendable (inout Peripheral) -> Void) {
        state.withLock { change(&$0.peripherals[id]!) }
        completeConnects()
    }
    func dropLink(_ id: UUID) { dropLink(id, .other) }
    func dropLink(_ id: UUID, _ reason: DisconnectReason) {
        closeRadios()
        guard let connection = state.withLock({ $0.connections.removeValue(forKey: id) }) else { return }
        connection.ended()
        send(.disconnected(id, reason))
    }
    var radios: [RadioPipe] { state.withLock { $0.radios } }
    /// L2CAP channels end with the connection below them.
    private func closeRadios() { for radio in radios { radio.close() } }
    func setPower(_ on: Bool) {
        if !on { closeRadios() }
        state.withLock { state in
            state.powered = on
            if !on {
                for connection in state.connections.values { connection.ended() }
                state.connections = [:]
                state.pendingConnects = []
                state.scanning = false
            }
        }
        send(.availability(on ? .ready : .poweredOff))
    }
    func emit(_ event: BLEEvent) { send(event) }
    /// A connection that exists before the app does anything, as after state restoration.
    func restoreConnected(_ id: UUID) {
        let connection = makeConnection(id)
        state.withLock { $0.connections[id] = connection }
        send(.restored(connected: [id], connecting: []))
    }
    /// Was pending when the app was ended; the system goes on with it.
    func restorePending(_ id: UUID) {
        state.withLock { _ = $0.pendingConnects.insert(id) }
        send(.restored(connected: [], connecting: [id]))
        completeConnects()
    }
    /// In range again, or for the first time, during a scan that has not reported it.
    func appear(_ id: UUID) {
        if state.withLock({ $0.scanning && $0.peripherals[id]?.advertises == true }) { send(.discovered(id)) }
    }
    func elapse() {
        state.withLock { $0.delayed = [] }
        completeConnects()
    }
    func rename(_ id: UUID, to new: UUID) { state.withLock { $0.peripherals[new] = $0.peripherals.removeValue(forKey: id) } }
    var log: [String] { state.withLock { $0.log } }
    var connected: Set<UUID> { state.withLock { Set($0.connections.keys) } }
    func connects(_ id: UUID) -> Int { state.withLock { $0.connectCounts[id] ?? 0 } }
    var isScanning: Bool { state.withLock { $0.scanning } }
    var pending: Set<UUID> { state.withLock { $0.pendingConnects } }

    // MARK: BLECentral

    func start() {
        record("start")
        send(.availability(state.withLock { $0.powered } ? .ready : .poweredOff))
    }
    func scan() {
        record("scan")
        let found = state.withLock { state -> [UUID] in
            guard state.powered else { return [] }
            state.scanning = true
            state.reported = []
            return state.peripherals.filter { $0.value.advertises }
                .map(\.key)
        }
        for id in found { send(.discovered(id)) }
    }
    func stopScan() { state.withLock { $0.scanning = false } }
    func connectedPeripherals() async -> [UUID] { [] }
    func connect(_ id: UUID, delay: Duration?) {
        record("connect")
        state.withLock { state in
            state.delays.append(delay)
            state.connectCounts[id, default: 0] += 1
            state.pendingConnects.insert(id)
            if delay != nil { state.delayed.insert(id) } else { state.delayed.remove(id) }
            state.maxPending = max(state.maxPending, state.pendingConnects.count)
        }
        completeConnects()
    }
    func cancel(_ id: UUID) {
        record("cancel")
        if connected.contains(id) { closeRadios() }
        let (connection, hanging, pipes) = state.withLock { state in
            state.pendingConnects.remove(id)
            return (state.connections.removeValue(forKey: id), state.hanging.removeValue(forKey: id),
                    state.pipes.removeValue(forKey: id))
        }
        hanging?.resume(throwing: LinkError.transport)
        pipes?.forEach { $0.close() }
        guard let connection else { return }
        connection.ended()
        send(.disconnected(id))
    }
    func discover(_ id: UUID) async throws {
        record("discover")
        let peripheral = try peripheral(id)
        if peripheral.discoverHangs {
            try await withTaskCancellationHandler {
                try await withCheckedThrowingContinuation { continuation in
                    state.withLock { $0.hanging[id] = continuation }
                }
            } onCancel: {
                state.withLock { $0.hanging.removeValue(forKey: id) }?.resume(throwing: CancellationError())
            }
        }
        guard peripheral.completeService else { throw LinkError.transport }
    }
    func readInfo(_ id: UUID) async throws -> Data {
        record("readInfo")
        return try peripheral(id).info
    }
    func enableNotifications(_ id: UUID) async throws {
        record("notify")
        if try peripheral(id).notifyFails { throw LinkError.transport }
    }
    func writeLimit(_ id: UUID) async throws -> Int { try peripheral(id).limit }
    nonisolated(nonsending) func write(_ value: Data, to id: UUID) async throws {
        record("write")
        if try peripheral(id).writeFails { throw LinkError.transport }
        guard let connection = state.withLock({ state in
            state.writes.append(value)
            return state.connections[id]
        }) else { throw LinkError.transport }
        if connection.isDead, try peripheral(id).phone.state.withLock({ $0.behavior.refusesDead }) { throw LinkError.transport }
        connection.receive(value)
    }
    func openL2CAP(_ id: UUID, psm: UInt16) async throws -> any ByteStream {
        record("l2cap \(psm)")
        let peripheral = try peripheral(id)
        guard peripheral.l2cap, peripheral.psm == nil || peripheral.psm == psm else { throw LinkError.transport }
        if let air = peripheral.radio {
            let pipe = RadioPipe(air)
            let connection = FakePhoneConnection(
                phone: peripheral.phone, kind: .ble, framing: .l2cap, write: { pipe.reply($0) }, hangUp: { pipe.close() }
            )
            pipe.start { connection.receive($0) }
            state.withLock { $0.radios.append(pipe) }
            return pipe
        }
        let (near, far) = MemoryPipe.pair()
        let connection = FakePhoneConnection(
            phone: peripheral.phone, kind: .ble, framing: .l2cap,
            write: { far.inbox.push($0) }, hangUp: { far.close() }
        )
        far.onReceive = { connection.receive($0) }
        near.startFar(far)
        state.withLock { $0.pipes[id, default: []].append(near) }
        return near
    }

    // MARK: internals

    private func record(_ entry: String) {
        state.withLock {
            $0.log.append(entry)
            if let callback = $0.callback { $0.inCallbacks.append("\(callback) \(entry)") }
        }
    }

    private func peripheral(_ id: UUID) throws -> Peripheral {
        guard let peripheral = state.withLock({ state in
            state.connections[id] == nil ? nil : state.peripherals[id]
        }) else { throw LinkError.transport }
        return peripheral
    }

    private func makeConnection(_ id: UUID) -> FakePhoneConnection {
        let peripheral = state.withLock { $0.peripherals[id]! }
        return FakePhoneConnection(
            phone: peripheral.phone, kind: .ble, framing: .gatt(limit: max(20, min(peripheral.limit, 512))),
            write: { [weak self] in self?.send(.notification(id, $0)) },
            hangUp: { [weak self] in self?.dropLink(id) }
        )
    }

    private func completeConnects() {
        let due = state.withLock { state in
            state.pendingConnects.filter { state.peripherals[$0]?.reachable == true && !state.delayed.contains($0) }
        }
        for id in due {
            guard let peripheral = state.withLock({ state -> Peripheral? in
                state.pendingConnects.remove(id) == nil ? nil : state.peripherals[id]
            }) else { continue }
            if peripheral.connectFails {
                send(.connectFailed(id))
                continue
            }
            let connection = makeConnection(id)
            state.withLock { $0.connections[id] = connection }
            send(.connected(id))
        }
    }
}

/// One end of an in-memory byte stream.
final class MemoryPipe: ByteStream, @unchecked Sendable {
    let inbox = ChunkInbox()
    private var peer: MemoryPipe?
    var onReceive: (@Sendable (Data) -> Void)?

    /// `near` is used by the code under test; `far.inbox` holds what `near` receives.
    static func pair() -> (near: MemoryPipe, far: MemoryPipe) { (MemoryPipe(), MemoryPipe()) }

    func startFar(_ far: MemoryPipe) { peer = far }
    func receive() async throws -> Data? { await peer?.inbox.next() }
    func write(_ data: Data) async throws { peer?.onReceive?(data) }
    func close() {
        inbox.finish()
        peer?.inbox.finish()
    }
}

/// A real TCP server on the loopback interface.
final class TCPPhone: Sendable {
    let phone: FakePhone
    private let listener: NWListener
    private let connections = OSAllocatedUnfairLock(initialState: [NWConnection]())
    let port: NWEndpoint.Port

    /// `greeting` is sent raw to every connection at once.
    init(_ phone: FakePhone, greeting: Data? = nil) async throws {
        self.phone = phone
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        let listener = try NWListener(using: parameters)
        self.listener = listener
        let (states, continuation) = AsyncStream<NWListener.State>.makeStream()
        listener.stateUpdateHandler = { continuation.yield($0) }
        let box = connections
        listener.newConnectionHandler = { connection in
            box.withLock { $0.append(connection) }
            Self.serve(connection, phone, greeting)
        }
        listener.start(queue: DispatchQueue(label: "tcp-phone"))
        for await state in states {
            if case .ready = state { break }
            if case .failed(let error) = state { throw error }
        }
        port = listener.port!
    }

    deinit { stop() }

    func stop() {
        listener.cancel()
        for connection in connections.withLock({ $0 }) { connection.cancel() }
    }

    /// What our mDNS advertisement would look like.
    func service(
        _ name: String = "a1b2c3d4e5f60718", deviceID: Data = Fixture.deviceID, nonce: UInt8 = 7
    ) -> WifiService {
        WifiService(
            id: name, endpoint: .hostPort(host: "127.0.0.1", port: port),
            txt: WifiDiscovery.txtRecord(deviceID: deviceID, nonce: Data(repeating: nonce, count: 8))
        )
    }

    private static func serve(_ connection: NWConnection, _ phone: FakePhone, _ greeting: Data?) {
        let handler = FakePhoneConnection(
            phone: phone, kind: .tcp, framing: .tcp,
            write: { connection.send(content: $0, completion: .idempotent) },
            hangUp: {
                connection.send(content: nil, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                    connection.cancel()
                })
            }
        )
        connection.start(queue: DispatchQueue(label: "tcp-phone-connection"))
        if let greeting { connection.send(content: greeting, completion: .idempotent) }
        @Sendable func read() {
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, complete, error in
                if let data { handler.receive(data) }
                if handler.isStalled { return }
                if complete || error != nil {
                    handler.ended()
                    connection.cancel()
                } else {
                    read()
                }
            }
        }
        read()
    }
}

enum Fixture {
    static let deviceID = Data(hex: "000102030405060708090a0b0c0d0e0f")

    static var record: PairingRecord {
        PairingRecord(
            responderStaticKey: Fixed.responderStatic.publicKey, deviceID: deviceID,
            staticKeyHandle: Fixed.sI, confirmed: true
        )
    }
    static var offer: PairingOffer {
        PairingOffer(
            responderStaticKey: Fixed.responderStatic.publicKey, deviceID: deviceID,
            pairingSecret: Fixed.pairingSecret, expiry: 1_800_000_000
        )
    }
    static func sms(_ body: String) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.sendSms.body = body
        return envelope
    }
    static func received(_ id: Int64, _ body: String = "x", requestID: UInt64 = 1) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.requestID = requestID
        envelope.smsReceived.message.id = id
        envelope.smsReceived.message.body = body
        return envelope
    }
    static func status(_ id: String, _ state: SBSmsStatus.State, requestID: UInt64 = 1) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.requestID = requestID
        envelope.smsStatus.clientMessageID = id
        envelope.smsStatus.state = state
        return envelope
    }
    static func battery(_ percent: UInt32) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.deviceStatus.batteryPercent = percent
        return envelope
    }
}

/// A client with fakes around it.
final class World: Sendable {
    let clock = ManualClock()
    let central = FakeCentral()
    let browser = FakeBrowser()
    let paths = FakePaths()
    let storage: MemoryStorage
    let client: LinkClient
    private let collected = OSAllocatedUnfairLock(initialState: [IncomingEnvelope]())

    /// - Parameter realTime: The client's time is the real one, and `clock` means nothing.
    init(
        _ record: PairingRecord? = Fixture.record, keys: SoftwareKeys = SoftwareKeys(), mode: ConnectionMode = .automatic,
        realTime: Bool = false, sleepy: Bool = false, storage given: MemoryStorage? = nil
    ) {
        storage = given ?? MemoryStorage(record)
        let awake = sleepy ? AwakeClock(clock) : nil
        let clock: any LinkClock = if let awake { awake } else if realTime { SystemLinkClock() } else { clock }
        client = LinkClient(dependencies: .init(
            central: central, browser: browser, paths: paths, storage: storage, keys: keys, clock: clock,
            random: { 0 }, mode: mode, wakes: awake?.wakes
        ))
        Task { [collected, envelopes = client.envelopes] in
            for await envelope in envelopes { collected.withLock { $0.append(envelope) } }
        }
        Task { [happened, history = client.history] in
            for await event in history { happened.withLock { $0.append(event) } }
        }
    }

    private let happened = OSAllocatedUnfairLock(initialState: [LinkHistoryEvent]())
    var history: [LinkHistoryEvent] { happened.withLock { $0 } }

    var incoming: [IncomingEnvelope] { collected.withLock { $0 } }
    var envelopes: [SBEnvelope] { incoming.map(\.envelope) }
    var batteries: [UInt32] {
        envelopes.compactMap { if case .deviceStatus(let status) = $0.payload { status.batteryPercent } else { nil } }
    }
    var phase: LinkState.Phase { get async { await client.state.phase } }

    /// In the foreground, without Wi-Fi.
    func startBLEOnly() async throws {
        await client.setMode(.bluetoothOnly)
        try await client.start()
    }

    func reaches(_ phase: LinkState.Phase, _ location: SourceLocation = #_sourceLocation) async {
        await eventually("phase \(phase)", location) { await self.phase == phase }
    }

    /// A session of this kind was opened so many times. A lost connection is replaced so fast that nothing else shows it.
    func opened(_ kind: TransportKind, _ times: Int, _ location: SourceLocation = #_sourceLocation) async {
        await eventually("opened \(kind) \(times)x", location) { self.history.count { $0 == .sessionOpened(kind) } == times }
    }

    /// Moves time in small steps until the condition holds.
    func advance(upTo limit: Duration, step: Duration = .milliseconds(500),
                 _ location: SourceLocation = #_sourceLocation, until condition: () async -> Bool) async {
        var moved = Duration.zero
        while moved < limit {
            if await condition() { return }
            clock.advance(step)
            moved += step
            await settle()
        }
        // Time stands still now; a loaded machine may need a while to catch up.
        await eventually("condition after \(limit)", location, condition)
    }
}

func settle() async { try? await Task.sleep(for: .milliseconds(15)) }

/// Waits for real, but short, time.
func eventually(
    _ what: String = "condition", _ location: SourceLocation = #_sourceLocation, _ condition: () async -> Bool
) async {
    let end = ContinuousClock.now + .seconds(10)
    while ContinuousClock.now < end {
        if await condition() { return }
        try? await Task.sleep(for: .milliseconds(2))
    }
    Issue.record("\(what) not reached", sourceLocation: location)
}
