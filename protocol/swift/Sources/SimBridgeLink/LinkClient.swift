import Foundation
import os
import SimBridgeProtocol

/// The connection to the paired phone.
///
/// Create one at launch, read ``envelopes`` and ``stateUpdates()``, then call ``start()`` early
/// (in `didFinishLaunching`), so iOS can restore Bluetooth after relaunching the app.
/// It connects, authenticates and reconnects by itself. Wi-Fi and Bluetooth sessions can be open together;
/// Wi-Fi is the active one, Bluetooth the standby.
///
/// Outgoing messages are delivered at most once. When a session ends, its waiting requests throw
/// ``LinkError/connectionLost`` and nothing is sent again; repeat a request only if the phone can recognize that.
/// SmsReceived and SmsStatus from the phone must be acknowledged, see ``IncomingEnvelope/acknowledge()``.
public actor LinkClient {
    public struct Configuration: Sendable {
        /// Identifier for Bluetooth state restoration; nil turns it off.
        public var restoreIdentifier: String?
        /// What the user allows, see ``LinkClient/setMode(_:)``.
        public var mode: ConnectionMode

        public init(restoreIdentifier: String? = "dev.simbridge.link", mode: ConnectionMode = .automatic) {
            self.restoreIdentifier = restoreIdentifier
            self.mode = mode
        }
    }

    struct Dependencies: Sendable {
        var central: any BLECentral
        var browser: any WifiBrowser
        var paths: any PathObserver = SystemPathObserver()
        var storage: any PairingStorage
        var keys: any StaticKeyProvider
        var clock: any LinkClock
        /// Uniform in 0..<1, for backoff jitter.
        var random: @Sendable () -> Double = { .random(in: 0..<1) }
        var mode = ConnectionMode.automatic
        /// Low Power Mode.
        var isSaving: @Sendable () -> Bool = { ProcessInfo.processInfo.isLowPowerModeEnabled }
        /// When the app was suspended, as the clock noticed it.
        var wakes: AsyncStream<Duration>?
    }

    private struct Attempt {
        let id: UInt64
        let task: Task<Void, Never>
        var runner: SessionRunner?
    }

    struct ControlSession {
        let runner: SessionRunner
        let number: UInt64
        /// The phone sent a record, so it verified ClientFinished. Until then it may still refuse us and audio.
        var confirmed = false
    }

    private struct AckTarget: Sendable {
        let runner: SessionRunner
        let requestID: UInt64
    }

    private struct Pairing {
        /// Nil once the phone may have burned it: from then on the new key must work in resume mode.
        var secret: Data?
        var continuation: CheckedContinuation<Void, any Error>?
        var timeout: Task<Void, Never>?
    }

    /// Control messages from the phone, in order, buffered from the start. Single consumer.
    public nonisolated let envelopes: AsyncStream<IncomingEnvelope>
    /// What happened to the connection, for a history that the user can look at. Buffered from the start. Single consumer.
    public nonisolated let history: AsyncStream<LinkHistoryEvent>
    nonisolated let historyContinuation: AsyncStream<LinkHistoryEvent>.Continuation
    /// The current state; see ``stateUpdates()``.
    public private(set) var state = LinkState()

    let dependencies: Dependencies
    private let ble: BLEConnector
    private let wifi: WifiConnector
    private let envelopeContinuation: AsyncStream<IncomingEnvelope>.Continuation
    private var observers: [UInt64: AsyncStream<LinkState>.Continuation] = [:]
    private let log = Logger(subsystem: "dev.simbridge.link", category: "state")

    /// Work for the connectors, executed in order.
    private let commands: AsyncStream<@Sendable () async -> Void>.Continuation

    private var started = false
    private var consumers: [Task<Void, Never>] = []
    private var record: PairingRecord?
    private var key: (any StaticKeyAgreement)?
    private var pairing: Pairing?
    private(set) var foreground = true
    private var callActive = false
    /// What ``BLEConnector`` was told last.
    private var isBluetoothWanted = false
    var selector = TransportSelector()
    private var attempts: [TransportKind: Attempt] = [:]
    private(set) var sessions: [TransportKind: ControlSession] = [:]
    private var repeats = RepeatFilter<AckTarget>()
    private var audio: [ObjectIdentifier: SessionRunner] = [:]
    /// The sound that was opened last. When it broke, its transport has to show first that it works.
    private var lastChannel: AudioChannel?
    private var diagnosis = WifiDiagnosis()
    /// How good each way is, as far as it can be seen.
    var meters: [TransportKind: WayMeter] = [.tcp: WayMeter(kind: .tcp), .ble: WayMeter(kind: .ble)]
    /// The sound that is open, and where it goes.
    var carrier: Carrier?
    var pinging: Set<TransportKind> = []
    /// Looks at Wi-Fi in a row that were bad, or good.
    var control = (bad: 0, good: 0)
    /// Where the phone was told last to send messages.
    private var told: TransportKind?

    /// When two transports are open, sound tells quickly that one of them is dead: nothing heard for `audioSilence`, and no
    /// answer to a Ping in `aliveTimeout`, ends the sessions there, and the sound opens on the other one. With a single transport
    /// there is nothing to win, and the limits of transport.md decide.
    static let audioSilence: Duration = .milliseconds(500)
    static let aliveTimeout: Duration = .seconds(1)
    /// transport.md: coming to the foreground, or waking up, on Bluetooth.
    static let wakeTimeout: Duration = .seconds(5)
    /// After the app or the network came back, with no hurry: Wi-Fi may be waking up.
    static let patientTimeout: Duration = .seconds(3)
    /// How long opening sound may take before its transport has to show that it works, while the other one waits.
    static let openTimeout: Duration = .milliseconds(1500)
    /// Between two questions while the phone has nothing to say (held, or its capture restarts).
    static let questionInterval: Duration = .seconds(2)
    static let pingTimeout: Duration = .milliseconds(1500)
    static let joinTimeout: Duration = .seconds(5)
    /// Between two looks at Wi-Fi outside calls, with the app open.
    static let controlInterval: Duration = .seconds(5)
    private var wake: (deadline: Duration, task: Task<Void, Never>)?
    private var retryLoad: Task<Void, Never>?
    private var nextID: UInt64 = 0

    /// The real client: CoreBluetooth, Bonjour, Keychain and Secure Enclave.
    public init(configuration: Configuration = .init()) {
        let clock = AwakeClock()
        self.init(dependencies: .init(
            central: CoreBluetoothCentral(restoreIdentifier: configuration.restoreIdentifier),
            browser: BonjourBrowser(),
            storage: KeychainPairingStorage(),
            keys: SecureEnclaveKeyProvider(),
            clock: clock,
            mode: configuration.mode,
            wakes: clock.wakes
        ))
    }

    init(dependencies: Dependencies) {
        self.dependencies = dependencies
        ble = BLEConnector(central: dependencies.central, clock: dependencies.clock)
        wifi = WifiConnector(browser: dependencies.browser, clock: dependencies.clock)
        selector.mode = dependencies.mode
        state.mode = dependencies.mode
        lastPublished.mode = dependencies.mode
        (envelopes, envelopeContinuation) = AsyncStream.makeStream()
        (history, historyContinuation) = AsyncStream.makeStream(bufferingPolicy: .bufferingNewest(300))
        let queue: AsyncStream<@Sendable () async -> Void>
        (queue, commands) = AsyncStream.makeStream()
        Task { for await command in queue { await command() } }
    }

    deinit {
        envelopeContinuation.finish()
        historyContinuation.finish()
        commands.finish()
        for observer in observers.values { observer.finish() }
    }

    // MARK: - State

    /// The current state and every change. Any number of consumers; a slow one sees only the newest.
    public func stateUpdates() -> AsyncStream<LinkState> {
        let (stream, continuation) = AsyncStream<LinkState>.makeStream(bufferingPolicy: .bufferingNewest(1))
        nextID += 1
        let id = nextID
        observers[id] = continuation
        continuation.onTermination = { [weak self] _ in
            Task { await self?.removeObserver(id) }
        }
        continuation.yield(state)
        return stream
    }

    // MARK: - Lifecycle

    /// Loads the paired phone and keeps connecting to it until ``stop()``.
    ///
    /// Before the first unlock after a restart the state becomes ``LinkState/Phase/locked`` and loading is
    /// retried. Throws ``LinkError/storage(_:)`` or ``LinkError/secureEnclave`` if the pairing cannot be used.
    public func start() throws {
        guard !started else { return }
        do {
            record = try dependencies.storage.load()
            // A pairing that was interrupted: the phone never proved that it knows us.
            if let record, !record.confirmed {
                try dependencies.storage.delete()
                self.record = nil
            }
            if let record {
                do { key = try dependencies.keys.restore(handle: record.staticKeyHandle) } catch {
                    throw LinkError.secureEnclave
                }
            }
        } catch LinkError.deviceLocked {
            record = nil
            scheduleLoadRetry()
            publish(.locked)
            return
        } catch {
            record = nil
            throw error
        }
        started = true
        if record != nil { beginConnecting() }
        refresh()
    }

    /// Closes everything. ``start()`` continues later.
    public func stop() {
        retryLoad?.cancel()
        retryLoad = nil
        cancelPairing()
        started = false
        endConnecting()
        record = nil
        key = nil
        publish(.stopped)
    }

    /// Tell the client whether the app is in the foreground. iOS suspends the app's sockets in the background,
    /// so Wi-Fi is closed there as soon as Bluetooth is connected.
    public func setForeground(_ foreground: Bool) {
        guard foreground != self.foreground else { return }
        self.foreground = foreground
        if foreground { selector.retryNow() }
        commands.yield { [ble] in await ble.setForeground(foreground) }
        updateWifi { $0.foreground = foreground }
        if foreground { Task { await verify() } }
    }

    /// Asks the phone on every open session whether it is there, and replaces those without an answer within 5 s (Bluetooth)
    /// or 3 s (Wi-Fi). Returns when that is known. A suspended app cannot notice that a session died without a word, so call it
    /// whenever the app runs again for any reason.
    public func verify() async {
        async let bluetooth = check(.ble, within: Self.wakeTimeout)
        async let wifi = check(.tcp, within: Self.patientTimeout)
        _ = await (bluetooth, wifi)
    }

    /// ``verify()``, and then waits until some session is open, at most for `time`. For a run in the background that iOS grants.
    public func refreshConnection(within time: Duration) async -> Bool {
        let deadline = dependencies.clock.now + time
        await verify()
        while selector.active == nil, dependencies.clock.now < deadline, started, record != nil {
            do { try await dependencies.clock.sleep(until: dependencies.clock.now + .milliseconds(200)) } catch { break }
        }
        return selector.active != nil
    }

    /// What the user allows. What is not allowed is closed at once, also during a call, and not connected any more; with
    /// ``ConnectionMode/wifiOnly`` Bluetooth is not even started, so iOS asks for no permission and cannot wake the app.
    public func setMode(_ mode: ConnectionMode) {
        guard mode != selector.mode else { return }
        let wanted = selector.wantsBluetooth
        selector.retryNow()
        updateWifi { $0.mode = mode }
        if started, record != nil, !wanted, selector.wantsBluetooth { startBluetooth() }
    }

    public var mode: ConnectionMode { selector.mode }

    /// A call keeps the app running in the background, and it stays on its transport. An open
    /// ``AudioLink`` counts as a call by itself.
    public func setCallActive(_ callActive: Bool) {
        self.callActive = callActive
        updateWifi { $0.callActive = callActive || !audio.isEmpty }
    }

    private func updateWifi(_ change: (inout TransportSelector) -> Void) {
        let wanted = selector.wantsWifi
        change(&selector)
        if started, record != nil, wanted != selector.wantsWifi {
            if selector.wantsWifi { startWifi() } else { stopWifi() }
        }
        refresh()
    }

    // MARK: - Pairing

    public var isPaired: Bool { record?.confirmed ?? false }

    /// Pairs with the phone that shows `url` as a QR code. Returns when the phone proved that it knows us.
    ///
    /// Throws ``LinkError/pairingFailed`` after `timeout` or on ``cancelPairing()``. A phone that refuses the code
    /// (expired, used, or failed too often) only closes the connection, so that too ends in the timeout.
    public func pair(with url: String, timeout: Duration = .seconds(60)) async throws {
        guard started else { throw LinkError.notConnected }
        guard pairing == nil else { throw LinkError.pairingInProgress }
        guard record == nil else { throw LinkError.alreadyPaired }
        let offer: PairingOffer
        do {
            offer = try PairingOffer(url: url)
        } catch .unsupportedVersion {
            throw LinkError.unsupportedPairingCode
        } catch {
            throw LinkError.invalidPairingCode
        }
        let created: (key: any StaticKeyAgreement, handle: Data)
        do { created = try dependencies.keys.create() } catch { throw LinkError.secureEnclave }
        let record = PairingRecord(
            responderStaticKey: offer.responderStaticKey,
            deviceID: offer.deviceID,
            staticKeyHandle: created.handle,
            confirmed: false
        )
        try dependencies.storage.save(record)
        self.record = record
        key = created.key

        let deadline = dependencies.clock.now + timeout
        pairing = Pairing(secret: offer.pairingSecret)
        pairing?.timeout = Task { [clock = dependencies.clock] in
            do { try await clock.sleep(until: deadline) } catch { return }
            self.cancelPairing()
        }
        commands.yield { [ble] in await ble.clearPenalties() }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                pairing?.continuation = continuation
                beginConnecting()
                refresh()
            }
        } onCancel: {
            Task { await self.cancelPairing() }
        }
    }

    /// Stops a running ``pair(with:timeout:)`` and forgets its key.
    public func cancelPairing() {
        guard let pairing else { return }
        self.pairing = nil
        pairing.timeout?.cancel()
        endConnecting()
        try? dependencies.storage.delete()
        record = nil
        key = nil
        refresh()
        pairing.continuation?.resume(throwing: LinkError.pairingFailed)
    }

    /// Forgets the phone and its keys on this device, and tells the phone if it is connected.
    /// The other way round, when the phone forgets this device, the state becomes ``LinkState/Phase/unpaired``.
    public func unpair() throws {
        cancelPairing()
        try dependencies.storage.delete()
        endConnecting(telling: active)
        forget()
    }

    private func unpairedByPhone() {
        // If this fails, the phone still refuses the key that stays behind.
        try? dependencies.storage.delete()
        endConnecting()
        forget()
    }

    private func forget() {
        record = nil
        key = nil
        repeats = .init()
        commands.yield { [ble] in await ble.setHint(nil) }
        refresh()
    }

    private func confirmPairing() {
        guard let pairing, var record else { return }
        record.confirmed = true
        do {
            try dependencies.storage.save(record)
        } catch {
            return cancelPairing()
        }
        self.record = record
        self.pairing = nil
        pairing.timeout?.cancel()
        refresh()
        pairing.continuation?.resume()
    }

    // MARK: - Messages

    /// The session for everything that is not a reply.
    private var active: SessionRunner? {
        selector.active.flatMap { sessions[$0]?.runner }
    }

    /// Sends a message on the active session without waiting for an answer; returns its request id.
    /// The first reply, if there is one, arrives in ``envelopes``.
    @discardableResult
    public func send(_ envelope: SBEnvelope) async throws -> UInt64 {
        guard let active else { throw LinkError.notConnected }
        return try await active.send(envelope)
    }

    /// Sends a message on the active session and waits for the reply to it. An Error reply throws ``LinkError/remote(_:)``.
    public func request(_ envelope: SBEnvelope, timeout: Duration = .seconds(15)) async throws -> SBEnvelope {
        guard let active else { throw LinkError.notConnected }
        let reply = try await active.request(envelope, timeout: timeout)
        if case .error(let error) = reply.payload { throw LinkError.remote(error.code) }
        return reply
    }

    /// The same, but only while that session is the active one: for what has meaning on one session, or limits of its transport.
    /// Throws ``LinkError/connectionLost`` when another one is.
    public func request(_ envelope: SBEnvelope, on session: UInt64, timeout: Duration = .seconds(15)) async throws -> SBEnvelope {
        guard let kind = selector.active, sessions[kind]?.number == session else { throw LinkError.connectionLost }
        return try await request(envelope, timeout: timeout)
    }

    /// On a session that is open, active or not. For files, which stay on Wi-Fi (``LinkState/wifiSession``). Throws ``LinkError/connectionLost`` when it is gone.
    public func request(_ envelope: SBEnvelope, onOpen session: UInt64, timeout: Duration = .seconds(15)) async throws -> SBEnvelope {
        guard let runner = sessions.values.first(where: { $0.number == session && $0.confirmed })?.runner else { throw LinkError.connectionLost }
        let reply = try await runner.request(envelope, timeout: timeout)
        if case .error(let error) = reply.payload { throw LinkError.remote(error.code) }
        return reply
    }

    /// Opens an audio connection on the active transport. It ends with the last control session.
    /// There is only one: an earlier ``AudioLink`` is closed.
    public func openAudio() async throws -> AudioLink {
        guard active != nil else { throw LinkError.notConnected }
        for runner in audio.values { await runner.close() }
        guard let active else { throw LinkError.notConnected }
        return try await connectAudio(via: active)
    }

    /// One more audio connection, on the transport of this session.
    func connectAudio(via session: SessionRunner) async throws -> AudioLink {
        guard let credentials, credentials.pairingSecret == nil else { throw LinkError.notConnected }
        let transport: any LinkTransport
        do {
            transport = try await session.transport.openAudio()
        } catch let error as LinkError {
            throw error
        } catch {
            throw LinkError.transport
        }
        guard self.active != nil else {
            transport.close()
            throw LinkError.connectionLost
        }
        let runner: SessionRunner
        do {
            runner = try SessionRunner(
                channel: .audio, transport: transport, credentials: credentials, clock: dependencies.clock
            )
        } catch {
            transport.close()
            throw LinkError.transport
        }
        let id = ObjectIdentifier(runner)
        audio[id] = runner
        audioChanged()
        await runner.start()
        return try await withTaskCancellationHandler {
            var events = runner.events.makeAsyncIterator()
            guard case .established = await events.next() else {
                audio[id] = nil
                audioChanged()
                await runner.close()
                throw LinkError.audioUnavailable
            }
            let link = AudioLink(runner: runner)
            Task {
                for await event in runner.events { link.handle(event) }
                link.finish()
                self.audio[id] = nil
                self.audioChanged()
            }
            return link
        } onCancel: {
            Task { await runner.close() }
        }
    }

    /// Opens the sound of a call (audio.md): PCM over TCP when that is the active transport, otherwise Opus over L2CAP. Returns
    /// when the phone agreed to it. ``AudioChannel/transport`` tells where it is.
    ///
    /// With a phone that knows two ways it moves by itself to the better one (``LinkState/sound``), and ends when both broke. Otherwise
    /// it stays on its transport. When it ended, open it again: a dead transport is noticed in about 1.5 s of silence when
    /// another one is open, and opening again leads there.
    /// Throws ``LinkError/audioUnavailable`` when the phone refuses, or has no sound on this transport.
    public func openAudio(callID: String) async throws -> AudioChannel {
        if let lastChannel, lastChannel.isEnded, !lastChannel.wasStopped, let kind = selector.active, kind == lastChannel.transport, hasOther(than: kind) {
            _ = await check(kind)
        }
        lastChannel = nil
        guard let kind = selector.active else { throw LinkError.notConnected }
        guard hasOther(than: kind) else { return try await openChannel(callID) }
        do {
            return try await withDeadline(dependencies.clock.now + Self.openTimeout, clock: dependencies.clock) {
                try await self.openChannel(callID)
            }
        } catch {
            // The phone's word counts; silence may be the transport's.
            if error is CancellationError || Task.isCancelled { throw error }
            if await check(kind), error as? LinkError != .timedOut { throw error }
            // On the other transport, or with more patience.
            return try await openChannel(callID)
        }
    }

    private func openChannel(_ callID: String) async throws -> AudioChannel {
        let link = try await openAudio()
        let channel = try AudioChannel(link: link, codec: AudioCodec(for: link.kind), callID: callID, clock: dependencies.clock)
        try await channel.start()
        historyContinuation.yield(.soundOpened(channel.transport))
        Task { [historyContinuation] in
            await channel.ended()
            historyContinuation.yield(.soundClosed(channel.transport))
        }
        lastChannel = channel
        carry(channel)
        return channel
    }

    func hasOther(than kind: TransportKind) -> Bool { !selector.confirmed.subtracting([kind]).isEmpty }

    /// Whether the phone answers on this transport now. If it does not, the session there and its sound are over.
    func check(_ kind: TransportKind, within time: Duration = LinkClient.aliveTimeout) async -> Bool {
        guard let session = sessions[kind], session.confirmed else { return false }
        let runner = session.runner
        let isAlive = await runner.isAlive(within: time)
        historyContinuation.yield(.checked(kind, answered: isAlive))
        if !isAlive, sessions[kind]?.runner === runner {
            let reason = await runner.close(.unresponsive)
            guard sessions[kind]?.runner === runner else { return false }
            historyContinuation.yield(.sessionClosed(kind, reason))
            meters[kind]!.broke(now: dependencies.clock.now)
            // Its last event is on its way; what is asked next must not be answered by the session that is gone.
            ended(kind, runner)
            closeAudio(on: kind)
        }
        return isAlive
    }

    private func closeAudio(on kind: TransportKind) {
        for runner in audio.values where runner.transport.kind == kind { Task { await runner.close(.transportClosed) } }
    }

    var audioConnections: Int { audio.count }

    private func audioChanged() {
        updateWifi { $0.callActive = callActive || !audio.isEmpty }
    }

    private func deliver(_ envelope: SBEnvelope, from runner: SessionRunner, session: UInt64) {
        if case .unpair = envelope.payload { return unpairedByPhone() }
        let target = AckTarget(runner: runner, requestID: envelope.requestID)
        switch envelope.payload {
        case _ where envelope.inReplyTo != 0: break
        case .callLogPage, .contactsPage, .mmsPage:
            // Storing one again changes nothing, so repeats need no memory here.
            var incoming = IncomingEnvelope(envelope: envelope, session: session, transport: runner.transport.kind) { await Self.acknowledge(target) }
            incoming.refusal = { code in await Self.refuse(target, code) }
            envelopeContinuation.yield(incoming)
            return
        case .filePull:
            var incoming = IncomingEnvelope(envelope: envelope, session: session, transport: runner.transport.kind, acknowledgement: nil)
            incoming.refusal = { code in await Self.refuse(target, code) }
            incoming.answer = { reply in
                var reply = reply
                reply.inReplyTo = target.requestID
                _ = try? await target.runner.send(reply)
            }
            envelopeContinuation.yield(incoming)
            return
        case .smsReceived, .smsStatus, .callState, .callSnapshot, .simList, .deviceStatus, .audioChannelInfo, .error, .ack: break
        // States of what this iPhone asked for; they need no answer (sharing.md, device.md, controls.md, files.md, scheduled.md, blocking.md, notifications.md, rows.md).
        case .sharingState, .ringState, .ussdState, .checkupReport, .controlState: break
        case .fileOffer, .fileState, .scheduledList, .blockState, .mirrorChange, .phoneAccess, .rowsState: break
        // What the other devices did (several.md).
        case .elsewhere: break
        default:
            // Something that only the other side answers, or that a later version sends. Never left without an answer.
            Task { await Self.refuse(target, .unsupported) }
            return
        }
        switch repeats.receive(envelope, from: target) {
        case .ordinary:
            envelopeContinuation.yield(IncomingEnvelope(envelope: envelope, session: session, transport: runner.transport.kind, acknowledgement: nil))
        case .new(let key):
            envelopeContinuation.yield(IncomingEnvelope(envelope: envelope, session: session, transport: runner.transport.kind) { [weak self] in
                await self?.acknowledge(key)
            })
        case .waiting:
            break
        case .stored:
            // The Ack got lost with its session.
            Task { await Self.acknowledge(target) }
        }
    }

    private func acknowledge(_ key: RepeatFilter<AckTarget>.Key) async {
        for target in repeats.acknowledge(key) { await Self.acknowledge(target) }
    }

    /// A reply goes on the session its request came from. If that is gone, the phone sends the message again.
    private static func acknowledge(_ target: AckTarget) async {
        var ack = SBEnvelope()
        ack.inReplyTo = target.requestID
        ack.ack = SBAck()
        _ = try? await target.runner.send(ack)
    }

    private static func refuse(_ target: AckTarget, _ code: SBError.Code) async {
        var error = SBEnvelope()
        error.inReplyTo = target.requestID
        error.error.code = code
        _ = try? await target.runner.send(error)
    }

    // MARK: - Connecting

    private var credentials: InitiatorSession.Credentials? {
        guard let record, let key else { return nil }
        return .init(
            staticKey: key,
            responderStaticKey: record.responderStaticKey,
            pairingSecret: pairing?.secret
        )
    }

    private func beginConnecting() {
        consumeUpdates()
        selector.foreground = foreground
        selector.setEnabled(true)
        dependencies.paths.start()
        if selector.wantsBluetooth { startBluetooth() }
        if selector.wantsWifi { startWifi() }
    }

    private func startBluetooth() {
        isBluetoothWanted = true
        let foreground = foreground
        commands.yield { [ble, hint = record?.peripheralID] in
            await ble.setHint(hint)
            await ble.setForeground(foreground)
            await ble.start()
        }
    }

    private var isPairingOverWifi: Bool { pairing != nil && (attempts[.tcp]?.runner != nil || sessions[.tcp] != nil) }

    /// Without a session Bluetooth is looked for all the time, in the background too, except while a failed handshake has to
    /// wait in the foreground, or while a pairing runs over Wi-Fi.
    private func tellBluetooth(_ plan: TransportSelector.Plan) {
        let wanted = selector.enabled && selector.wantsBluetooth
            && (sessions[.ble] != nil || attempts[.ble]?.runner != nil || plan.attempts.contains(.ble) || (!selector.bleAvailable && !isPairingOverWifi))
        guard wanted != isBluetoothWanted else { return }
        isBluetoothWanted = wanted
        commands.yield { [ble] in await ble.setWanted(wanted) }
    }

    private func startWifi() {
        guard let deviceID = record?.deviceID else { return }
        commands.yield { [wifi] in await wifi.start(deviceID: deviceID) }
    }

    private func stopWifi() {
        diagnosis.searching(false, now: dependencies.clock.now)
        commands.yield { [wifi] in await wifi.stop() }
    }

    private func endConnecting(telling informed: SessionRunner? = nil) {
        selector.setEnabled(false)
        for kind in attempts.keys { cancelAttempt(kind) }
        for runner in sessions.values.map(\.runner) {
            Task { if runner === informed { await runner.leave() } else { await runner.close() } }
        }
        sessions = [:]
        lastChannel = nil
        closeAudio()
        stopWifi()
        isBluetoothWanted = false
        commands.yield { [ble] in await ble.setWanted(false) }
    }

    private func consumeUpdates() {
        guard consumers.isEmpty else { return }
        consumers = [
            Task { [weak self, updates = ble.availabilityUpdates] in
                for await availability in updates { await self?.bluetoothChanged(availability) }
            },
            Task { [weak self, updates = wifi.updates] in
                for await update in updates { await self?.wifiChanged(update) }
            },
            Task { [weak self, paths = dependencies.paths.paths] in
                for await path in paths { await self?.pathChanged(path) }
            },
            Task { [historyContinuation, history = ble.history] in
                for await event in history { historyContinuation.yield(event) }
            },
            Task { [weak self, wakes = dependencies.wakes] in
                guard let wakes else { return }
                for await slept in wakes { await self?.woke(after: slept) }
            },
            Task { [weak self, clock = dependencies.clock] in
                while true {
                    do { try await clock.sleep(until: clock.now + Self.controlInterval) } catch { return }
                    guard let self else { return }
                    await self.watchControl()
                }
            },
        ]
    }

    private func woke(after slept: Duration) async {
        historyContinuation.yield(.woken(after: slept))
        await verify()
    }

    private func bluetoothChanged(_ availability: BluetoothAvailability) {
        state.bluetooth = availability
        selector.bleAvailable = availability == .ready
        refresh()
    }

    private func wifiChanged(_ update: WifiUpdate) {
        switch update {
        case .availability(let availability):
            state.wifi = availability
            if selector.wantsWifi { diagnosis.searching(availability == .ready, now: dependencies.clock.now) }
        case .matches(let available, let isNew):
            selector.setTCPAvailable(available, isNew: isNew)
            diagnosis.found(available, isNew: isNew, now: dependencies.clock.now)
        case .connect(nil):
            diagnosis.connected()
        case .connect(let failure?):
            diagnosis.failed(failure)
        }
        refresh()
    }

    private func pathChanged(_ path: NetworkPath) {
        diagnosis.changed(path, now: dependencies.clock.now)
        meters[.tcp]!.forget()
        selector.retryNow(.tcp)
        refresh()
        // Another Wi-Fi, or none: the old connection may be dead without a word.
        Task { _ = await check(.tcp, within: Self.patientTimeout) }
    }

    /// Starts and cancels attempts as the selector wants, and publishes the state.
    func refresh() {
        let now = dependencies.clock.now
        var plan = selector.plan(now: now)
        if pairing != nil, let busy = TransportKind.allCases.first(where: {
            attempts[$0]?.runner != nil || sessions[$0] != nil
        }) {
            // The secret works once, and a second handshake with it would count as a failed pairing.
            plan.attempts.formIntersection([busy])
        }
        for kind in plan.close {
            guard let session = sessions.removeValue(forKey: kind) else { continue }
            historyContinuation.yield(.sessionClosed(kind, .closedLocally))
            selector.closedLocally(kind)
            closeAudio(on: kind)
            Task { await session.runner.close() }
        }
        if sessions.isEmpty { closeAudio() }
        for kind in TransportKind.allCases where attempts[kind] != nil && !plan.attempts.contains(kind) {
            cancelAttempt(kind)
        }
        for kind in TransportKind.allCases where attempts[kind] == nil && plan.attempts.contains(kind) {
            launch(kind)
        }
        tellBluetooth(plan)
        tellActive()
        let noticeAt = sessions[.tcp] == nil ? diagnosis.wakeAt(now: now) : nil
        scheduleWake([plan.wakeAt, noticeAt].compactMap { $0 }.min())
        publish(phase)
    }

    /// The phone follows the rule of transport.md, or the last Ping with `use`. Where that differs from here, it is told.
    private func tellActive() {
        if let told, sessions[told]?.confirmed != true { self.told = nil }
        guard let active = selector.active, let runner = sessions[active]?.runner else { return }
        let confirmed = selector.confirmed
        guard active != (told ?? (confirmed.contains(.tcp) ? .tcp : .ble)) else { return }
        told = active
        Task {
            guard await runner.knows(.use) else { return }
            _ = await runner.roundTrip(within: Self.pingTimeout, use: true)
        }
    }

    private var phase: LinkState.Phase {
        guard started else { return state.phase == .locked ? .locked : .stopped }
        guard record != nil else { return .unpaired }
        if let active = selector.active { return .connected(active) }
        for kind in TransportKind.allCases where attempts[kind]?.runner != nil || sessions[kind] != nil {
            return .connecting(kind)
        }
        return .searching
    }

    private func launch(_ kind: TransportKind) {
        guard let credentials else { return }
        nextID += 1
        let id = nextID
        let connector: any LinkConnector = kind == .tcp ? wifi : ble
        let task = Task { [weak self, clock = dependencies.clock] in
            let transport: any LinkTransport
            do {
                transport = try await connector.connect()
            } catch {
                await self?.attemptFailed(kind, id)
                return
            }
            guard let runner = await self?.connected(kind, id, transport, credentials, clock) else {
                transport.close()
                return
            }
            await runner.start()
            for await event in runner.events {
                if case .closed(let reason) = event, reason != .closedLocally, await self?.isAttempt(kind, id) == true {
                    // Before the next attempt starts, so it tries another candidate.
                    await connector.penalize(transport.candidate)
                }
                await self?.handle(event, kind, id, runner)
            }
        }
        attempts[kind] = Attempt(id: id, task: task)
    }

    private func cancelAttempt(_ kind: TransportKind) {
        guard let attempt = attempts.removeValue(forKey: kind) else { return }
        if let runner = attempt.runner {
            // Its task ends with the runner's last event.
            Task { await runner.close() }
        } else {
            attempt.task.cancel()
        }
    }

    private func connected(
        _ kind: TransportKind, _ id: UInt64, _ transport: any LinkTransport,
        _ credentials: InitiatorSession.Credentials, _ clock: any LinkClock
    ) -> SessionRunner? {
        guard attempts[kind]?.id == id else { return nil }
        // The credentials may have changed while the connection was made (pairing secret used up).
        guard let runner = try? SessionRunner(
            channel: .control, transport: transport, credentials: self.credentials ?? credentials, clock: clock
        ) else {
            attemptFailed(kind, id)
            return nil
        }
        attempts[kind]?.runner = runner
        refresh()
        return isAttempt(kind, id) ? runner : nil
    }

    private func isAttempt(_ kind: TransportKind, _ id: UInt64) -> Bool {
        attempts[kind]?.id == id
    }

    private func attemptFailed(_ kind: TransportKind, _ id: UInt64, candidateFailed: Bool = false) {
        guard isAttempt(kind, id) else { return }
        attempts[kind] = nil
        // Over BLE any SimBridge phone nearby is a candidate. A stranger says nothing about ours,
        // so the next one is tried at once; the connector makes each failed candidate wait.
        if kind == .tcp || !candidateFailed {
            selector.failed(kind, now: dependencies.clock.now, random: dependencies.random())
        }
        refresh()
    }

    private func handle(_ event: SessionRunner.Event, _ kind: TransportKind, _ id: UInt64, _ runner: SessionRunner) {
        let isOpen = sessions[kind]?.runner === runner
        switch event {
        case .established:
            guard attempts[kind]?.id == id else { return }
            attempts[kind] = nil
            nextID += 1
            sessions[kind] = ControlSession(runner: runner, number: nextID)
            selector.established(kind, now: dependencies.clock.now)
            // The phone burns the secret once it verified ClientFinished, which is on its way now.
            pairing?.secret = nil
            refresh()
        case .confirmed:
            guard isOpen else { return }
            historyContinuation.yield(.sessionOpened(kind))
            sessions[kind]?.confirmed = true
            selector.confirmed(kind)
            // A loss right after this must not count as a failed handshake.
            runner.transport.authenticated()
            let candidate = runner.transport.candidate
            let connector: any LinkConnector = kind == .tcp ? wifi : ble
            commands.yield { await connector.forgive(candidate) }
            if case .peripheral(let peripheral) = candidate { remember(peripheral) }
            confirmPairing()
            refresh()
        case .received(let envelope):
            guard isOpen, let session = sessions[kind] else { return }
            deliver(envelope, from: runner, session: session.number)
        case .audioFrame:
            break
        case .closed(let reason):
            if isOpen {
                if sessions[kind]?.confirmed == true {
                    historyContinuation.yield(.sessionClosed(kind, reason))
                    meters[kind]!.broke(now: dependencies.clock.now)
                }
                ended(kind, runner)
            } else if isAttempt(kind, id) {
                attemptFailed(kind, id, candidateFailed: true)
            }
        }
    }

    /// A session is over, not by this side's choice.
    private func ended(_ kind: TransportKind, _ runner: SessionRunner) {
        guard sessions[kind]?.runner === runner else { return }
        sessions[kind] = nil
        if sessions.isEmpty { closeAudio() }
        selector.closed(kind, now: dependencies.clock.now, random: dependencies.random())
        log.info("session ended")
        refresh()
    }

    /// Only a hint for the next connection, so a failing Keychain does not matter here.
    private func remember(_ peripheral: UUID) {
        guard var record, record.peripheralID != peripheral else { return }
        record.peripheralID = peripheral
        self.record = record
        if record.confirmed { try? dependencies.storage.save(record) }
        commands.yield { [ble] in await ble.setHint(peripheral) }
    }

    private func closeAudio() {
        guard !audio.isEmpty else { return }
        for runner in audio.values { Task { await runner.close() } }
        audio = [:]
        selector.callActive = callActive
    }

    private func scheduleWake(_ deadline: Duration?) {
        if let wake, wake.deadline == deadline { return }
        wake?.task.cancel()
        wake = deadline.map { deadline in
            (deadline, Task { [weak self, clock = dependencies.clock] in
                do { try await clock.sleep(until: deadline) } catch { return }
                await self?.woke(deadline)
            })
        }
    }

    private func woke(_ deadline: Duration) {
        guard wake?.deadline == deadline else { return }
        wake = nil
        refresh()
    }

    private func scheduleLoadRetry() {
        let deadline = dependencies.clock.now + .seconds(5)
        retryLoad?.cancel()
        retryLoad = Task { [weak self, clock = dependencies.clock] in
            do { try await clock.sleep(until: deadline) } catch { return }
            try? await self?.start()
        }
    }

    func publish(sound: SoundWay?) {
        guard sound != state.sound else { return }
        publish(phase, sound: sound)
    }

    private func publish(_ phase: LinkState.Phase) { publish(phase, sound: state.sound) }

    private func publish(_ phase: LinkState.Phase, sound: SoundWay?) {
        var new = state
        new.sound = sound
        new.phase = phase
        new.open = Set(sessions.filter(\.value.confirmed).keys)
        new.activeSession = selector.active.flatMap { sessions[$0]?.number }
        new.wifiSession = sessions[.tcp].flatMap { $0.confirmed ? $0.number : nil }
        new.isPairing = pairing != nil
        new.mode = selector.mode
        new.wifiProblem = diagnosis.problem(isOpen: sessions[.tcp]?.confirmed == true, now: dependencies.clock.now)
        new.hasTunnel = diagnosis.hasTunnel
        if new == lastPublished { return }
        state = new
        lastPublished = new
        for observer in observers.values { observer.yield(new) }
    }

    private var lastPublished = LinkState()

    private func removeObserver(_ id: UInt64) {
        observers[id] = nil
    }
}
