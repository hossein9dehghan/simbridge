import Foundation
import SimBridgeProtocol

/// Drives one ``InitiatorSession`` over one ``LinkTransport``: reading, writing in order, timers, requests.
actor SessionRunner {
    enum Event: Sendable {
        case established
        case confirmed
        case received(SBEnvelope)
        case audioFrame(Data)
        /// Always the last event.
        case closed(SessionCloseReason)
    }

    /// Unsent bytes above which new messages are refused.
    private static let sendLimit = 2 * TransportLimits.maxMessage
    /// Unsent bytes above which the session closes (the peer stopped reading).
    private static let closeLimit = 4 * TransportLimits.maxMessage

    /// How long the phone has to close after it was told that it is forgotten.
    private static let leaveGrace: Duration = .seconds(2)

    /// Single consumer.
    nonisolated let events: AsyncStream<Event>
    nonisolated let transport: any LinkTransport

    private let continuation: AsyncStream<Event>.Continuation
    private let clock: any LinkClock
    private var session: InitiatorSession
    private let outbox: AsyncStream<Data>
    private let outboxContinuation: AsyncStream<Data>.Continuation
    private var closedFor: SessionCloseReason?
    private var unsentBytes = 0
    private var waiting: [UInt64: CheckedContinuation<SBEnvelope, any Error>] = [:]
    private static let probeQuiet: Duration = .milliseconds(500)
    private static let probePatience = 20
    private var probes: [UInt64: CheckedContinuation<Bool, Never>] = [:]
    private var lastChunk: Duration = .zero - .seconds(3600)
    private var tasks: [Task<Void, Never>] = []
    private var timer: (deadline: Duration, task: Task<Void, Never>)?

    init(
        channel: Channel,
        transport: any LinkTransport,
        credentials: InitiatorSession.Credentials,
        clock: any LinkClock
    ) throws {
        self.transport = transport
        self.clock = clock
        session = try InitiatorSession(
            channel: channel,
            framing: transport.framing,
            credentials: credentials,
            connectedAt: transport.connectedAt
        )
        (events, continuation) = AsyncStream.makeStream()
        (outbox, outboxContinuation) = AsyncStream.makeStream()
    }

    /// Starts the handshake. Call once.
    func start() {
        guard tasks.isEmpty, !session.isClosed else { return }
        apply(session.start(now: clock.now))
        guard !session.isClosed else { return }
        tasks = [
            Task { [transport] in
                while !Task.isCancelled {
                    guard let chunk = try? await transport.receive() else { break }
                    LinkBytes.shared.add(received: chunk.count, on: transport.kind)
                    self.received(chunk)
                }
                self.close(.transportClosed)
            },
            Task { [transport, outbox] in
                for await chunk in outbox {
                    do {
                        try await transport.write(chunk)
                    } catch {
                        self.close(.transportClosed)
                        return
                    }
                    LinkBytes.shared.add(sent: chunk.count, on: transport.kind)
                    self.unsentBytes -= chunk.count
                }
            },
        ]
    }

    /// Why it is closed: this, or what came before.
    @discardableResult
    func close(_ reason: SessionCloseReason = .closedLocally) -> SessionCloseReason {
        apply(session.close(reason))
        return closedFor ?? reason
    }

    /// Tells the phone that this device has forgotten it. The connection ends when the phone closes it, so that the
    /// message is not lost with it, or after a moment.
    func leave() {
        guard !session.isClosed else { return }
        var envelope = SBEnvelope()
        envelope.unpair = SBUnpair()
        for waiter in waiting.values { waiter.resume(throwing: LinkError.connectionLost) }
        waiting = [:]
        guard (try? queue(envelope, replyWithin: nil)) != nil else { _ = close(); return }
        tasks.append(Task { [clock, deadline = clock.now + Self.leaveGrace] in
            do { try await clock.sleep(until: deadline) } catch { return }
            self.close()
        })
    }

    /// Queues a message; returns its request id.
    func send(_ envelope: SBEnvelope) throws -> UInt64 {
        try queue(envelope, replyWithin: nil)
    }

    /// Sends a request and waits for the message that carries its id in `in_reply_to`.
    func request(_ envelope: SBEnvelope, timeout: Duration) async throws -> SBEnvelope {
        try Task.checkCancellation()
        // Registering the continuation happens before the actor can process the reply.
        let id = try queue(envelope, replyWithin: timeout)
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                if session.isClosed {
                    continuation.resume(throwing: LinkError.connectionLost)
                } else {
                    waiting[id] = continuation
                }
            }
        } onCancel: {
            Task { await self.cancelRequest(id) }
        }
    }

    /// Whether the phone answers a Ping within `time`. Something else that arrives shows that the connection works but may
    /// have been on its way for long; it only gives the answer more time, because a large message may be in front of it.
    func isAlive(within time: Duration) async -> Bool { await roundTrip(within: time) != nil }

    /// How long the answer to a Ping took; nil without one.
    /// - Parameter use: This session is the active one from now on.
    func roundTrip(within time: Duration, use: Bool = false) async -> Duration? {
        let begin = clock.now
        return await answers(within: time, use: use) ? clock.now - begin : nil
    }

    /// Whether the phone said that it can do this.
    func knows(_ feature: PhoneFeatures) -> Bool { session.features.contains(feature) }

    private func answers(within time: Duration, use: Bool) async -> Bool {
        guard !session.isClosed else { return false }
        let id: UInt64
        do {
            let ping = try session.ping(use: use, now: clock.now)
            id = ping.id
            apply(ping.events)
        } catch { return false }
        if session.isClosed { return false }
        let deadline = clock.now + time
        let timer = Task { [clock] in
            do {
                try await clock.sleep(until: deadline)
                var patience = Self.probePatience
                while patience > 0, clock.now - self.lastChunk < Self.probeQuiet {
                    patience -= 1
                    try await clock.sleep(until: clock.now + Self.probeQuiet)
                }
            } catch { return }
            self.probes.removeValue(forKey: id)?.resume(returning: false)
        }
        defer { timer.cancel() }
        return await withCheckedContinuation { probes[id] = $0 }
    }

    func sendAudio(_ frame: Data) throws {
        guard unsentBytes <= Self.sendLimit else { throw LinkError.busy }
        do {
            apply(try session.sendAudio(frame))
        } catch SimBridgeError.frameTooLarge {
            throw LinkError.messageTooLarge
        } catch {
            throw LinkError.notConnected
        }
    }

    /// Sends an audio frame and returns when the network took it: nothing waits in this process, and little on the way.
    /// Otherwise seconds of sound would pile up in the socket's buffer before anybody noticed.
    func sendAudioPaced(_ frame: Data, limit: Int) async throws {
        try sendAudio(frame)
        while true {
            if session.isClosed { throw LinkError.notConnected }
            if unsentBytes == 0, transport.unacknowledgedBytes <= limit { return }
            try await Task.sleep(for: .milliseconds(5))
        }
    }

    // MARK: - Internals

    private func queue(_ envelope: SBEnvelope, replyWithin timeout: Duration?) throws -> UInt64 {
        guard unsentBytes <= Self.sendLimit else { throw LinkError.busy }
        do {
            let (id, events) = try session.send(envelope, replyWithin: timeout, now: clock.now)
            apply(events)
            return id
        } catch SimBridgeError.frameTooLarge {
            throw LinkError.messageTooLarge
        } catch SimBridgeError.tooManyRequests {
            throw LinkError.busy
        } catch {
            throw LinkError.notConnected
        }
    }

    private func cancelRequest(_ id: UInt64) {
        session.cancelRequest(id)
        waiting.removeValue(forKey: id)?.resume(throwing: CancellationError())
    }

    private func received(_ chunk: Data) {
        lastChunk = clock.now
        apply(session.receive(chunk, now: clock.now))
    }

    private func apply(_ events: [InitiatorSession.Event]) {
        for event in events {
            switch event {
            case .write(let chunk):
                unsentBytes += chunk.count
                outboxContinuation.yield(chunk)
            case .established:
                continuation.yield(.established)
            case .confirmed:
                continuation.yield(.confirmed)
            case .received(let envelope):
                continuation.yield(.received(envelope))
            case .reply(let id, let envelope):
                waiting.removeValue(forKey: id)?.resume(returning: envelope)
            case .requestTimedOut(let id):
                waiting.removeValue(forKey: id)?.resume(throwing: LinkError.timedOut)
            case .pong(let id):
                probes.removeValue(forKey: id)?.resume(returning: true)
            case .audioFrame(let frame):
                continuation.yield(.audioFrame(frame))
            case .closed(let reason):
                finish(reason)
            }
        }
        if unsentBytes > Self.closeLimit, !session.isClosed { close(.transportClosed) }
        scheduleTimer()
    }

    private func finish(_ reason: SessionCloseReason) {
        closedFor = reason
        transport.close()
        outboxContinuation.finish()
        for task in tasks { task.cancel() }
        timer?.task.cancel()
        timer = nil
        for waiter in waiting.values { waiter.resume(throwing: LinkError.connectionLost) }
        waiting = [:]
        for probe in probes.values { probe.resume(returning: false) }
        probes = [:]
        continuation.yield(.closed(reason))
        continuation.finish()
    }

    /// Keeps an earlier timer: it fires, finds nothing due, and schedules the next one.
    private func scheduleTimer() {
        guard let deadline = session.nextDeadline else { return }
        if let timer, timer.deadline <= deadline { return }
        timer?.task.cancel()
        timer = (deadline, Task { [clock] in
            do { try await clock.sleep(until: deadline) } catch { return }
            self.fire(deadline)
        })
    }

    private func fire(_ deadline: Duration) {
        guard timer?.deadline == deadline else { return }
        timer = nil
        apply(session.tick(now: clock.now))
    }
}
