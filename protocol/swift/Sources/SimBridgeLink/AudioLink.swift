import Foundation
import os
import SimBridgeProtocol

/// An audio connection: frames in both directions, each in its own encrypted record. ``AudioChannel`` speaks audio.md over it.
public final class AudioLink: Sendable {
    /// Frames from the phone. Ends when the connection ends. Old frames are dropped if nobody reads (1 s).
    public let frames: AsyncStream<Data>
    private let continuation: AsyncStream<Data>.Continuation
    private let runner: SessionRunner

    init(runner: SessionRunner) {
        self.runner = runner
        (frames, continuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(50))
    }

    var kind: TransportKind { runner.transport.kind }
    var unacknowledgedBytes: Int { runner.transport.unacknowledgedBytes }

    public func send(_ frame: Data) async throws { try await runner.sendAudio(frame) }
    func sendPaced(_ frame: Data, limit: Int) async throws { try await runner.sendAudioPaced(frame, limit: limit) }
    public func close() async { await runner.close() }

    func handle(_ event: SessionRunner.Event) {
        if case .audioFrame(let frame) = event { continuation.yield(frame) }
    }

    func finish() { continuation.finish() }
}

/// The sound of one call: 20 ms of 16 kHz PCM at a time in both directions, Opus on the way over BLE and as it is over TCP
/// (audio.md).
///
/// It has one connection, or two that carry the same frames for a while (audio.md, "Two ways"): then it goes on as long as one of
/// them is open.
///
/// ``send(_:isMuted:)`` and ``playout()`` never wait and are called from the thread that feeds the sound hardware,
/// every 20 ms. They work from the moment the phone agreed until the last connection ends; afterwards they do nothing and
/// return silence. No sound is logged or stored.
public final class AudioChannel: Sendable {
    public struct Statistics: Sendable, Equatable {
        public var sent = 0
        /// Frames given up because the network was too slow.
        public var dropped = 0
        public var received = 0
        public var playout = JitterBuffer.Statistics()
        /// In frames of 20 ms.
        public var playoutTarget = 0
        /// Frames that were no frames of the codec; concealed.
        public var undecodable = 0
        /// The longest time the transport took to accept one frame. Over BLE this is all that shows of a full buffer.
        public var slowestSend: Duration = .zero
    }

    /// One connection of it.
    struct Leg: Sendable {
        let link: AudioLink
        let codec: AudioCodec
        let wake: AsyncStream<Void>.Continuation
        var exchange: AudioExchange
        var queue = AudioSendQueue()
        /// Whether frames go out here, and whether the phone was asked to send here.
        var flows: Bool
        var flowsOffAt: Duration?
        /// The newest frame that was queued here.
        var lastQueued: UInt32?
        /// Since when a frame is being handed over.
        var sendingSince: Duration?
        var sent = 0
        var starting: CheckedContinuation<Void, any Error>?

        var kind: TransportKind { link.kind }
    }

    /// What happened on the connections, for whoever watches them.
    enum WayEvent: Sendable {
        case arrived(TransportKind, index: UInt32, inTime: Bool, at: Duration)
        case reported(TransportKind, AudioReport, index: UInt32?, at: Duration)
        case closed(TransportKind)
    }

    fileprivate struct State {
        var legs: [TransportKind: Leg] = [:]
        var primary: TransportKind
        var index = OutgoingIndex()
        var lastIndex: UInt32?
        var recent: [AudioSendQueue.Frame] = []
        var playout: AudioPlayout
        var sent = 0
        var dropped = 0
        var slowestSend: Duration = .zero
        var received = 0
        var lastReceived: Duration
        var isEnded = false
        var isStoppedByPhone = false
        var isStoppedHere = false
        var waiting: [CheckedContinuation<Bool, Never>] = []
        var events: [WayEvent] = []
    }

    /// Frames on their way that the phone has not acknowledged: more means that the network stalls, and then the
    /// queue, which drops the oldest, must fill and not the socket. L2CAP does not tell what is on its way; there a frame
    /// waits until the channel took the one before.
    private static let inFlight = 10 * (PCM.bytesPerFrame + 40)
    private static let startTimeout: Duration = .seconds(5)
    private static let stopTimeout: Duration = .milliseconds(300)
    /// What the other way may have lost a moment ago is sent again on one that begins to flow.
    private static let recentFrames = AudioSendQueue.recent
    /// The phone's frames that were on their way when it was told to stop here.
    private static let flowTail: Duration = .seconds(1)

    /// Where the sound goes now, and with which codec. With two connections, the one that is trusted.
    public var transport: TransportKind { state.withLock { $0.primary } }
    public var codec: AudioCodec { AudioCodec(for: transport) }
    public let callID: String

    private let clock: any LinkClock
    private let state: OSAllocatedUnfairLock<State>

    init(link: AudioLink, codec: AudioCodec, callID: String, clock: any LinkClock) throws {
        self.clock = clock
        self.callID = callID
        let kind = link.kind
        state = .init(initialState: State(primary: kind, playout: AudioPlayout(codec: codec, way: kind.way), lastReceived: clock.now))
        first = link
    }

    private let first: AudioLink

    /// Sends START and waits for the phone's.
    func start() async throws {
        do { try await open(first, joins: false) } catch {
            end()
            throw error
        }
    }

    /// Opens a second connection for the same sound; nothing flows there yet. The first one is not touched, whatever comes of it.
    func join(_ link: AudioLink) async throws { try await open(link, joins: true) }

    private func open(_ link: AudioLink, joins: Bool) async throws {
        let kind = link.kind
        let codec = AudioCodec(for: kind)
        let (wake, continuation) = AsyncStream<Void>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let exchange = AudioExchange(codec: codec, callID: callID, joins: joins)
        let opening: Data
        do { opening = try exchange.start() } catch {
            await link.close()
            throw LinkError.audioUnavailable
        }
        let added = state.withLock { state -> Bool in
            guard !state.isEnded, state.legs[kind] == nil else { return false }
            state.legs[kind] = Leg(link: link, codec: codec, wake: continuation, exchange: exchange, flows: !joins)
            if joins { state.playout.add(way: kind.way, codec: codec) }
            return true
        }
        guard added else {
            await link.close()
            throw LinkError.audioUnavailable
        }
        Task { [link] in
            for await plaintext in link.frames {
                guard self.receive(plaintext, on: kind) else { break }
            }
            self.ended(kind, link)
            await link.close()
        }
        let deadline = clock.now + Self.startTimeout
        let timer = Task { [clock, link] in
            do { try await clock.sleep(until: deadline) } catch { return }
            await link.close()
        }
        defer { timer.cancel() }
        try await withTaskCancellationHandler {
            do { try await link.send(opening) } catch { throw LinkError.audioUnavailable }
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                let result: Result<Void, any Error>? = state.withLock { state in
                    guard !state.isEnded, let leg = state.legs[kind], leg.link === link else { return .failure(LinkError.audioUnavailable) }
                    if leg.exchange.isStarted { return .success(()) }
                    state.legs[kind]!.starting = continuation
                    return nil
                }
                if let result { continuation.resume(with: result) }
            }
        } onCancel: { [link] in
            Task { await link.close() }
        }
        Task { [link, clock] in
            // Here, not on the sound thread: what the queue drops is never encoded.
            let packer = AudioPacker(codec: codec)
            for await _ in wake {
                while let frame = self.nextToSend(on: kind, link) {
                    guard let plaintext = packer.pack(frame) else { continue }
                    let begin = clock.now
                    self.state.withLock { if $0.legs[kind]?.link === link { $0.legs[kind]!.sendingSince = begin } }
                    do { try await link.sendPaced(plaintext, limit: Self.inFlight) } catch { return await link.close() }
                    let took = clock.now - begin
                    self.state.withLock {
                        $0.sent += 1
                        $0.slowestSend = max($0.slowestSend, took)
                        guard $0.legs[kind]?.link === link else { return }
                        $0.legs[kind]!.sent += 1
                        $0.legs[kind]!.sendingSince = nil
                    }
                }
            }
        }
    }

    // MARK: - Sound

    /// One frame of the microphone, exactly ``PCM/samplesPerFrame`` samples. While muted nothing is sent, but the time counts:
    /// call it all the same.
    public func send(_ samples: [Int16], isMuted: Bool) {
        guard samples.count == PCM.samplesPerFrame else { return }
        let now = clock.now
        let wakes = state.withLock { state -> [AsyncStream<Void>.Continuation] in
            guard !state.isEnded, state.legs.values.contains(where: \.exchange.isStarted), let index = state.index.advance(now: now) else { return [] }
            state.lastIndex = index
            if isMuted {
                // What was said before waits no longer either.
                for kind in state.legs.keys { state.legs[kind]!.queue.removeAll() }
                state.recent = []
                return []
            }
            let frame = AudioSendQueue.Frame(index: index, samples: samples)
            state.recent.append(frame)
            if state.recent.count > Self.recentFrames { state.recent.removeFirst() }
            return state.legs.compactMap { kind, leg in
                guard leg.flows, leg.exchange.isStarted else { return nil }
                return state.queue(frame, on: kind)
            }
        }
        for wake in wakes { wake.yield() }
    }

    /// The next 20 ms of the other side, always ``PCM/samplesPerFrame`` samples.
    public func playout() -> [Int16] {
        state.withLock { $0.isEnded ? PCMConcealer.silence : $0.playout.pull() }
    }

    public var isEnded: Bool { state.withLock { $0.isEnded } }

    /// How long nothing has come from the phone. Not a fault by itself: it may have nothing to say.
    var silence: Duration { clock.now - state.withLock { $0.lastReceived } }
    /// The phone or this side ended it with STOP; otherwise it broke.
    var wasStopped: Bool { state.withLock { $0.isStoppedByPhone || $0.isStoppedHere } }

    public var statistics: Statistics {
        state.withLock {
            Statistics(
                sent: $0.sent, dropped: $0.dropped + $0.legs.values.reduce(0) { $0 + $1.queue.dropped }, received: $0.received,
                playout: $0.playout.statistics, playoutTarget: $0.playout.target, undecodable: $0.playout.undecodable, slowestSend: $0.slowestSend
            )
        }
    }

    /// Returns when the last connection is over, whoever ended it. True when the phone said STOP: the call is over, or the
    /// sound belongs to a newer connection. Opening again would take it away from there.
    @discardableResult
    public func ended() async -> Bool {
        await withCheckedContinuation { continuation in
            let ended = state.withLock { state -> Bool? in
                guard state.isEnded else {
                    state.waiting.append(continuation)
                    return nil
                }
                return state.isStoppedByPhone
            }
            if let ended { continuation.resume(returning: ended) }
        }
    }

    /// Sends STOP and closes. Nothing is sent or played any more from the moment of the call.
    public func stop() async {
        let links = state.withLock { state -> [AudioLink] in
            if !state.isEnded { state.isStoppedHere = true }
            return state.legs.values.map(\.link)
        }
        guard end() else { return }
        await withTaskGroup(of: Void.self) { group in
            for link in links { group.addTask { await self.stop(link) } }
        }
    }

    private func stop(_ link: AudioLink) async {
        let deadline = clock.now + Self.stopTimeout
        if let stop = try? AudioMessage.stop.encoded() {
            _ = try? await withDeadline(deadline, clock: clock) { try await link.sendPaced(stop, limit: .max) }
        }
        await link.close()
    }

    // MARK: - Two ways

    /// What of it is open.
    var open: Set<TransportKind> { state.withLock { Set($0.legs.filter { $0.value.exchange.isStarted }.keys) } }
    var flowing: Set<TransportKind> { state.withLock { Set($0.legs.filter(\.value.flows).keys) } }

    func setPrimary(_ kind: TransportKind) { state.withLock { $0.primary = kind } }
    func setPatient(_ isPatient: Bool) { state.withLock { $0.playout.isPatient = isPatient } }

    /// Both sides send on this connection from now on, or not any more. Only towards a phone that knows two ways.
    func setFlow(_ on: Bool, on kind: TransportKind) async {
        let (link, wake) = state.withLock { state -> (AudioLink?, AsyncStream<Void>.Continuation?) in
            guard let leg = state.legs[kind], leg.exchange.isStarted else { return (nil, nil) }
            let wake = on ? state.beginFlow(on: kind) : nil
            if !on {
                state.legs[kind]!.flows = false
                state.legs[kind]!.flowsOffAt = clock.now
                state.legs[kind]!.queue.removeAll()
            }
            return (leg.link, wake)
        }
        wake?.yield()
        guard let link, let message = try? AudioMessage.flow(on).encoded() else { return }
        try? await link.send(message)
    }

    /// Ends one connection of two.
    func leave(_ kind: TransportKind) async {
        let link = state.withLock { state in state.legs.count > 1 ? state.legs[kind]?.link : nil }
        guard let link else { return }
        ended(kind, link)
        await stop(link)
    }

    /// How long the oldest frame waits to be sent, how much sound is on its way, what was dropped there, and how much went.
    func sending(on kind: TransportKind) -> (waiting: Duration, unacknowledged: Duration, dropped: Int, sent: Int) {
        let now = clock.now
        let (link, waiting, dropped, sent) = state.withLock { state -> (AudioLink?, Duration, Int, Int) in
            guard let leg = state.legs[kind] else { return (nil, .zero, 0, 0) }
            return (leg.link, leg.sendingSince.map { now - $0 } ?? .zero, leg.queue.dropped, leg.sent)
        }
        let frames = (link?.unacknowledgedBytes ?? 0) / Self.frameOnTheWay
        return (waiting, PCM.frameDuration * frames, dropped, sent)
    }

    /// A PCM frame with its record; L2CAP does not tell.
    private static let frameOnTheWay = PCM.bytesPerFrame + 34

    /// Since the last call, in order.
    func takeEvents() -> [WayEvent] {
        state.withLock { state in
            defer { state.events = [] }
            return state.events
        }
    }

    // MARK: - Internals

    private func nextToSend(on kind: TransportKind, _ link: AudioLink) -> AudioSendQueue.Frame? {
        state.withLock { state in
            guard !state.isEnded, state.legs[kind]?.link === link else { return nil }
            return state.legs[kind]!.queue.popFirst()
        }
    }

    /// False when the connection must be closed.
    private func receive(_ plaintext: Data, on kind: TransportKind) -> Bool {
        let now = clock.now
        let result = state.withLock { state -> (goesOn: Bool, started: CheckedContinuation<Void, any Error>?, wake: AsyncStream<Void>.Continuation?) in
            guard !state.isEnded, state.legs[kind] != nil, let event = try? state.legs[kind]!.exchange.receive(plaintext) else { return (false, nil, nil) }
            state.lastReceived = now
            switch event {
            case .started:
                defer { state.legs[kind]!.starting = nil }
                return (true, state.legs[kind]!.starting, nil)
            case .media(let index, let frame):
                state.received += 1
                let inTime = state.playout.insert(frame, index: index, way: kind.way, now: now)
                state.note(.arrived(kind, index: index, inTime: inTime, at: now))
                // Without having been asked to: the phone lost the other way. This side will notice later.
                let leg = state.legs[kind]!
                guard !leg.flows, leg.flowsOffAt.map({ now - $0 > Self.flowTail }) ?? true else { return (true, nil, nil) }
                return (true, nil, state.beginFlow(on: kind))
            case .report(let report):
                state.note(.reported(kind, report, index: state.lastIndex, at: now))
                return (true, nil, nil)
            case .stopped:
                state.isStoppedByPhone = true
                return (false, nil, nil)
            }
        }
        result.started?.resume()
        result.wake?.yield()
        return result.goesOn
    }

    /// One connection is over.
    private func ended(_ kind: TransportKind, _ link: AudioLink) {
        let (leg, isLast) = state.withLock { state -> (Leg?, Bool) in
            guard let leg = state.legs[kind], leg.link === link else { return (nil, false) }
            // The phone's STOP is about the sound, not about one way.
            if state.legs.count == 1 || state.isStoppedByPhone { return (leg, true) }
            state.legs[kind] = nil
            state.dropped += leg.queue.dropped
            state.note(.closed(kind))
            if state.primary == kind, let other = state.legs.first(where: { $0.value.exchange.isStarted })?.key { state.primary = other }
            return (leg, false)
        }
        guard let leg else { return }
        if isLast {
            end()
        } else {
            leg.wake.finish()
            leg.starting?.resume(throwing: LinkError.audioUnavailable)
        }
    }

    @discardableResult
    private func end() -> Bool {
        let ended = state.withLock { state -> ([Leg], [CheckedContinuation<Bool, Never>], Bool)? in
            guard !state.isEnded else { return nil }
            state.isEnded = true
            defer {
                for kind in state.legs.keys {
                    state.legs[kind]!.queue.removeAll()
                    state.legs[kind]!.starting = nil
                }
                state.recent = []
                state.waiting = []
            }
            return (Array(state.legs.values), state.waiting, state.isStoppedByPhone)
        }
        guard let ended else { return false }
        for leg in ended.0 {
            leg.wake.finish()
            leg.starting?.resume(throwing: LinkError.audioUnavailable)
            // With STOP when this side ends it: `stop` has them, too.
            if ended.2 { Task { await leg.link.close() } }
        }
        ended.1.forEach { $0.resume(returning: ended.2) }
        return true
    }
}

private extension AudioChannel.State {
    /// Puts a frame in the queue of one connection.
    mutating func queue(_ frame: AudioSendQueue.Frame, on kind: TransportKind, isRecent: Bool = false) -> AsyncStream<Void>.Continuation? {
        legs[kind]!.queue.append(frame, isRecent: isRecent)
        legs[kind]!.lastQueued = frame.index
        return legs[kind]!.wake
    }

    /// With what the other way may have lost a moment ago.
    mutating func beginFlow(on kind: TransportKind) -> AsyncStream<Void>.Continuation? {
        guard let leg = legs[kind], !leg.flows else { return nil }
        legs[kind]!.flows = true
        legs[kind]!.flowsOffAt = nil
        for frame in recent where leg.lastQueued.map({ frame.index > $0 }) ?? true { _ = queue(frame, on: kind, isRecent: true) }
        return leg.wake
    }

    mutating func note(_ event: AudioChannel.WayEvent) {
        events.append(event)
        if events.count > 1000 { events.removeFirst(500) }
    }
}

extension TransportKind {
    /// Its number in the jitter buffer.
    var way: Int { self == .tcp ? 0 : 1 }
}
