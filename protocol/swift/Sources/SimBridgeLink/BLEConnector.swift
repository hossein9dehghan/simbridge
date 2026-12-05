import Foundation
import SimBridgeProtocol

/// Finds SimBridge peripherals and prepares GATT connections in the order transport.md requires:
/// connect, discover, read INFO, enable notifications. The handshake decides which phone is ours.
///
/// While Bluetooth is wanted and there is no connection, a scan and pending connections are open all the time: iOS keeps
/// them while the app is suspended and wakes it. They are made again inside the callback that reports a loss. The address of
/// the phone changes about every 15 minutes, and iOS gives a new identifier then, so a pending connection alone finds nothing;
/// and it reports a peripheral once in a scan, so each loss begins a new scan. Nothing that must happen in the background
/// waits for a timer of this process.
actor BLEConnector: LinkConnector {
    /// Peripherals being connected at the same time while looking for our phone.
    private static let maxConnecting = 4
    /// In the background: whatever was seen must have a pending connection, because nobody comes back to it later.
    private static let maxPendingInBackground = 16
    /// A pending connect that took this long gives way to another candidate (it may be out of range for good).
    private static let connectPatience: Duration = .seconds(10)
    /// How long to wait for a disconnect before connecting to the same peripheral anyway.
    private static let disconnectGrace: Duration = .seconds(5)
    /// Identifiers under which the phone was met, newest first.
    private static let maxKnown = 4
    /// In the background: failed handshakes with one peripheral before the system is asked to begin the next connection later.
    private static let failuresAtOnce = 2

    private let central: any BLECentral
    private let clock: any LinkClock
    nonisolated var unownedExecutor: UnownedSerialExecutor { central.queue.asUnownedSerialExecutor() }
    /// Single consumer.
    nonisolated let availabilityUpdates: AsyncStream<BluetoothAvailability>
    private let availabilityContinuation: AsyncStream<BluetoothAvailability>.Continuation
    /// Single consumer.
    nonisolated let history: AsyncStream<LinkHistoryEvent>
    private let historyContinuation: AsyncStream<LinkHistoryEvent>.Continuation
    private var isStarted = false

    private var availability = BluetoothAvailability.unknown
    private var isWanted = false
    private var isForeground = true
    private var known: [UUID] = []
    private var waiter: (id: UInt64, continuation: CheckedContinuation<any LinkTransport, any Error>)?
    /// Connected and prepared before anybody asked again.
    private var ready: BLETransport?
    private var nextWaiterID: UInt64 = 0
    /// Scanned peripherals not tried yet because of the limit or a penalty.
    private var discovered: [UUID] = []
    /// Pending connects and when they started.
    private var connecting: [UUID: Duration] = [:]
    private var preparing: [UUID: (deadlineTask: Task<Void, Never>, inbox: ChunkInbox)] = [:]
    private var links: [UUID: ChunkInbox] = [:]
    /// Cancelled, `disconnected` not seen yet; the value is when to stop waiting for it.
    private var closing: [UUID: Duration] = [:]
    /// Cancelled while pending. It may have been connected by then: that is no connection of ours, and its end no failure.
    private var cancelled: Set<UUID> = []
    private var penalties = PenaltyBox<UUID>()
    private var rescan: (deadline: Duration, task: Task<Void, Never>)?

    init(central: any BLECentral, clock: any LinkClock) {
        self.central = central
        self.clock = clock
        (availabilityUpdates, availabilityContinuation) = AsyncStream.makeStream()
        (history, historyContinuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(64))
    }

    /// Starts Bluetooth and looks for the phone. Must run early at launch so state restoration works. Safe to call again.
    func start() {
        isWanted = true
        guard !isStarted else { return search() }
        isStarted = true
        central.handleEvents { [weak self] event in
            // On the queue, which is this actor's executor.
            self?.assumeIsolated { $0.handle(event) }
        }
        central.start()
    }

    /// Whether to look for the phone whenever there is no connection.
    func setWanted(_ wanted: Bool) {
        guard wanted != isWanted else { return }
        isWanted = wanted
        if wanted { return search() }
        guard waiter == nil else { return }
        stopSearching()
        dropReady()
    }

    /// Nobody took it.
    private func dropReady() {
        guard let ready else { return }
        self.ready = nil
        links[ready.peripheral] = nil
        ready.inbox.finish()
        drop(ready.peripheral)
    }

    /// In the background nothing is delayed: no timer of this process can be relied on.
    func setForeground(_ foreground: Bool) {
        guard foreground != isForeground else { return }
        isForeground = foreground
        guard !foreground else { return }
        rescan?.task.cancel()
        rescan = nil
        if isLooking { search() }
    }

    /// The peripheral that authenticated last time.
    func setHint(_ id: UUID?) {
        guard let id else { return known = [] }
        known.removeAll { $0 == id }
        known.insert(id, at: 0)
        if known.count > Self.maxKnown { known.removeLast() }
    }

    /// A different phone will be paired: earlier failures mean nothing.
    func clearPenalties() { penalties.removeAll() }

    func connect() async throws -> any LinkTransport {
        nextWaiterID += 1
        let id = nextWaiterID
        waiter?.continuation.resume(throwing: CancellationError())
        waiter = nil
        try Task.checkCancellation()
        if let ready {
            // Its handshake time has been running.
            if clock.now - ready.connectedAt < TransportLimits.handshakeTimeout / 2 {
                self.ready = nil
                return ready
            }
            dropReady()
        }
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            return try await withCheckedThrowingContinuation { continuation in
                waiter = (id, continuation)
                search()
            }
        } onCancel: {
            Task { await self.cancelWaiter(id) }
        }
    }

    /// Nothing to do: a connection that ends before ``BLETransport/authenticated()`` was a failed handshake, and that is known here first.
    func penalize(_ candidate: Candidate) {}

    func forgive(_ candidate: Candidate) {
        guard case .peripheral(let id) = candidate else { return }
        penalties.forgive(id)
        setHint(id)
        // The connection may be lost again already, and wait for the penalty that is gone now.
        if isLooking { consider(id) }
    }

    /// Ends the connection behind a ``BLETransport``.
    func disconnect(_ id: UUID, inbox: ChunkInbox) {
        guard links[id] === inbox else { return }
        unlink(id)
        drop(id)
        search()
    }

    /// For a ``BLETransport``. The next connection to the same peripheral may be up already when a session that is over has
    /// something left to send: that must not end up in it.
    fileprivate func write(_ value: Data, to id: UUID, inbox: ChunkInbox) async throws {
        guard links[id] === inbox else { throw LinkError.transport }
        try await central.write(value, to: id)
    }

    /// The connection is over. Before the next one is looked for.
    private func unlink(_ id: UUID) {
        guard let inbox = links.removeValue(forKey: id) else { return }
        inbox.finish()
        if ready?.peripheral == id { ready = nil }
        if !inbox.isAuthenticated { penalties.penalize(id, now: clock.now) }
    }

    // MARK: - Searching

    /// Somebody waits, or will.
    private var isLooking: Bool { (isWanted || waiter != nil) && links.isEmpty && availability == .ready }

    private func cancelWaiter(_ id: UInt64) {
        guard let waiter, waiter.id == id else { return }
        self.waiter = nil
        waiter.continuation.resume(throwing: CancellationError())
        if !isWanted { stopSearching() }
    }

    /// A new scan, and a pending connection to every peripheral that may be the phone. In the order that matters when the app
    /// is suspended right after.
    private func search() {
        guard isLooking else { return }
        central.scan()
        for id in known { consider(id) }
        Task { for id in await central.connectedPeripherals() { self.consider(id) } }
    }

    private func stopSearching() {
        central.stopScan()
        rescan?.task.cancel()
        rescan = nil
        discovered = []
        for id in connecting.keys {
            if cancelled.count >= 64 { cancelled = [] }
            cancelled.insert(id)
            central.cancel(id)
        }
        connecting = [:]
        for (id, entry) in preparing {
            entry.deadlineTask.cancel()
            drop(id)
        }
        preparing = [:]
    }

    private func consider(_ id: UUID) {
        guard isLooking, connecting[id] == nil, preparing[id] == nil, links[id] == nil else { return }
        let now = clock.now
        var delay: Duration?
        if let until = closing[id], until > now {
            // Its `disconnected` is on its way, and leads here again. Should it not come, the foreground has a timer, and in
            // the background a request is open already.
            remember(id)
            if isForeground {
                scheduleRescan(at: until)
            } else {
                connecting[id] = now
                central.connect(id, delay: nil)
            }
            return
        }
        if penalties.isPenalized(id, now: now) {
            if isForeground {
                remember(id)
                if let expiry = penalties.nextExpiry(now: now) { scheduleRescan(at: expiry) }
                return
            }
            // The system waits, not this process. The scan stays open meanwhile.
            if penalties.failures(id) > Self.failuresAtOnce { delay = penalties.remaining(id, now: now) }
        }
        guard known.contains(id) || makeRoom(now: now) else { return remember(id) }
        closing[id] = nil
        discovered.removeAll { $0 == id }
        connecting[id] = now
        central.connect(id, delay: delay)
    }

    /// True if one more connect may start. Known ones do not count: they may stay pending forever.
    private func makeRoom(now: Duration) -> Bool {
        let pending = connecting.filter { !known.contains($0.key) }
        guard pending.count + preparing.count >= (isForeground ? Self.maxConnecting : Self.maxPendingInBackground) else { return true }
        guard let oldest = pending.min(by: { $0.value < $1.value }) else { return false }
        let until = oldest.value + Self.connectPatience
        if isForeground, until > now {
            scheduleRescan(at: until)
            return false
        }
        connecting[oldest.key] = nil
        central.cancel(oldest.key)
        remember(oldest.key)
        return true
    }

    private func remember(_ id: UUID) {
        guard !discovered.contains(id) else { return }
        if discovered.count >= 32 { discovered.removeFirst() }
        discovered.append(id)
    }

    private func considerRemembered() {
        for id in discovered { consider(id) }
    }

    private func scheduleRescan(at deadline: Duration) {
        if let rescan, rescan.deadline <= deadline { return }
        rescan?.task.cancel()
        rescan = (deadline, Task { [clock] in
            do { try await clock.sleep(until: deadline) } catch { return }
            self.rescanNow(deadline)
        })
    }

    private func rescanNow(_ deadline: Duration) {
        guard rescan?.deadline == deadline else { return }
        rescan = nil
        considerRemembered()
        search()
    }

    /// Cancels a connection that was up.
    private func drop(_ id: UUID) {
        closing[id] = clock.now + Self.disconnectGrace
        central.cancel(id)
    }

    // MARK: - Events

    /// In the system's callback.
    private func handle(_ event: BLEEvent) {
        switch event {
        case .availability(let availability):
            self.availability = availability
            if availability == .ready {
                search()
            } else {
                // Every CoreBluetooth object is invalid now.
                rescan?.task.cancel()
                rescan = nil
                connecting = [:]
                discovered = []
                closing = [:]
                cancelled = []
                for entry in preparing.values { entry.deadlineTask.cancel() }
                preparing = [:]
                for inbox in links.values { inbox.finish() }
                links = [:]
                ready = nil
            }
            historyContinuation.yield(availability == .ready ? .bluetoothOn : .bluetoothOff)
            availabilityContinuation.yield(availability)
        case .restored(let connected, let pending):
            historyContinuation.yield(.restored)
            // Session keys did not survive, so a restored connection is useless: drop it and start again.
            for id in connected where links[id] == nil && connecting[id] == nil { drop(id) }
            for id in pending where connecting[id] == nil { connecting[id] = clock.now }
        case .discovered(let id):
            consider(id)
        case .connected(let id):
            historyContinuation.yield(.connected)
            // `disconnected` follows.
            if connecting[id] == nil, cancelled.contains(id) || closing[id].map({ $0 > clock.now }) == true { return }
            connecting[id] = nil
            closing[id] = nil
            // Also one that this process did not ask for, such as a restored pending connection.
            guard isLooking, preparing[id] == nil else {
                if links[id] == nil, preparing[id] == nil { drop(id) }
                return
            }
            prepare(id)
        case .connectFailed(let id):
            guard connecting.removeValue(forKey: id) != nil else { return }
            failed(id)
        case .disconnected(let id, let reason):
            historyContinuation.yield(.disconnected(reason))
            let wasClosing = closing.removeValue(forKey: id) != nil || cancelled.remove(id) != nil
            unlink(id)
            let wasPreparing = preparing.removeValue(forKey: id)
            wasPreparing?.deadlineTask.cancel()
            let wasConnecting = connecting.removeValue(forKey: id) != nil
            if !wasClosing, wasConnecting || wasPreparing != nil {
                failed(id)
            } else {
                considerRemembered()
                search()
            }
        case .notification(let id, let value):
            guard let inbox = links[id] ?? preparing[id]?.inbox else { return }
            let accepted = inbox.push(value)
            guard accepted, value != Reassembler.reset else {
                // The phone has no session any more, or floods. Replaced now, not when somebody has read it.
                inbox.finish()
                unlink(id)
                preparing.removeValue(forKey: id)?.deadlineTask.cancel()
                drop(id)
                search()
                return
            }
        }
    }

    private func failed(_ id: UUID) {
        penalties.penalize(id, now: clock.now)
        if isForeground { remember(id) }
        considerRemembered()
        // iOS reports it once in a scan, so it needs a new one.
        search()
        if !known.contains(id) { consider(id) }
    }

    private func prepare(_ id: UUID) {
        let connectedAt = clock.now
        let deadline = connectedAt + TransportLimits.handshakeTimeout
        let inbox = ChunkInbox()
        let task = Task { [central, clock] in
            do {
                let (info, limit) = try await withDeadline(deadline, clock: clock) {
                    try await central.discover(id)
                    let info = try BLEInfo(value: await central.readInfo(id))
                    try await central.enableNotifications(id)
                    return (info, try await central.writeLimit(id))
                }
                guard limit >= Fragmenter.minimumLimit else { throw LinkError.transport }
                let transport = BLETransport(
                    connector: self, central: central, clock: clock, peripheral: id, inbox: inbox,
                    framing: .gatt(limit: min(limit, Fragmenter.maximumLimit)),
                    audioPSM: info.audioPSM, connectedAt: connectedAt
                )
                self.prepared(id, transport, inbox)
            } catch {
                self.prepareFailed(id, inbox)
            }
        }
        preparing[id] = (task, inbox)
    }

    private func prepared(_ id: UUID, _ transport: BLETransport, _ inbox: ChunkInbox) {
        guard preparing[id]?.inbox === inbox else { return }
        preparing[id] = nil
        guard links.isEmpty, waiter != nil || isWanted else { return drop(id) }
        links[id] = inbox
        stopSearching()
        if let waiter {
            self.waiter = nil
            waiter.continuation.resume(returning: transport)
        } else {
            ready = transport
        }
    }

    private func prepareFailed(_ id: UUID, _ inbox: ChunkInbox) {
        guard preparing[id]?.inbox === inbox else { return }
        preparing[id] = nil
        drop(id)
        failed(id)
    }
}

/// A prepared GATT connection.
struct BLETransport: LinkTransport {
    let connector: BLEConnector
    let central: any BLECentral
    let clock: any LinkClock
    let peripheral: UUID
    let inbox: ChunkInbox
    let framing: LinkFraming
    let audioPSM: UInt16?
    let connectedAt: Duration

    var kind: TransportKind { .ble }
    var candidate: Candidate { .peripheral(peripheral) }

    func receive() async -> Data? { await inbox.next() }
    func write(_ chunk: Data) async throws { try await connector.write(chunk, to: peripheral, inbox: inbox) }

    func authenticated() { inbox.authenticate() }

    func close() {
        inbox.finish()
        Task { await connector.disconnect(peripheral, inbox: inbox) }
    }

    func signal() async -> Int? { await central.signal(peripheral) }

    func openAudio() async throws -> any LinkTransport {
        let deadline = clock.now + TransportLimits.handshakeTimeout
        let stream = try await withDeadline(deadline, clock: clock) { [central, peripheral, audioPSM] in
            var failure: any Error = LinkError.audioUnavailable
            if let audioPSM {
                do { return try await central.openL2CAP(peripheral, psm: audioPSM) } catch { failure = error }
                try Task.checkCancellation()
            }
            // The phone may have opened its channel only after this connection was made, or with another number since.
            let current = try BLEInfo(value: await central.readInfo(peripheral)).audioPSM
            guard let current, current != audioPSM else { throw failure }
            return try await central.openL2CAP(peripheral, psm: current)
        }
        return L2CAPTransport(stream: stream, candidate: candidate, connectedAt: clock.now)
    }
}

/// An L2CAP channel of a connected phone.
struct L2CAPTransport: LinkTransport {
    let stream: any ByteStream
    let candidate: Candidate
    let connectedAt: Duration

    var kind: TransportKind { .ble }
    var framing: LinkFraming { .l2cap }

    func receive() async throws -> Data? { try await stream.receive() }
    func write(_ chunk: Data) async throws { try await stream.write(chunk) }
    func close() { stream.close() }
    func openAudio() async throws -> any LinkTransport { throw LinkError.audioUnavailable }
}
