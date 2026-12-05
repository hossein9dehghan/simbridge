import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// What the app needs to know about the link, without the types of the link package.
nonisolated struct LinkStatus: Sendable, Equatable {
    enum Phase: Sendable, Equatable {
        case stopped
        /// Before the first unlock after a restart: nothing is readable yet.
        case locked
        case unpaired
        case searching
        case connecting
        case connected(Transport)
    }

    var phase = Phase.stopped
    var isPairing = false
    var bluetooth = BluetoothAvailability.unknown
    var wifi = WifiAvailability.unknown
    /// Which session is active; larger for a later one.
    var activeSession: UInt64?
    /// The one over Wi-Fi, also while messages are on Bluetooth.
    var wifiSession: UInt64?
    var mode = ConnectionMode.automatic
    /// Why Wi-Fi does not work, as far as it can be seen.
    var wifiProblem: WifiProblem?
    /// A VPN is on.
    var hasTunnel = false
    /// Where the sound of a call goes, and why.
    var sound: SoundWay?

    /// Where files go: Wi-Fi when a session is open there, whichever is active.
    var fileSession: (session: UInt64, transport: Transport)? {
        guard let activeSession else { return nil }
        return wifiSession.map { ($0, .wifi) } ?? (activeSession, transport ?? .bluetooth)
    }

    var transport: Transport? {
        if case .connected(let transport) = phase { transport } else { nil }
    }

    /// Nil while it is not known: not started, locked, or pairing right now.
    var isPaired: Bool? {
        guard !isPairing else { return nil }
        return switch phase {
        case .stopped, .locked: nil
        case .unpaired: false
        case .searching, .connecting, .connected: true
        }
    }
}

/// A message from the phone.
nonisolated struct LinkMessage: Sendable {
    let envelope: SBEnvelope
    /// The session it came on; larger for a later one.
    var session: UInt64 = 0
    /// The transport it came on.
    var transport = Transport.bluetooth
    /// Set when the phone repeats the message until it is acknowledged. Call it once the message is stored.
    var acknowledge: (@Sendable () async -> Void)?
    /// Answers with an error instead; the phone does not repeat it then.
    var refuse: (@Sendable (SBError.Code) async -> Void)?
    /// Set for a request of the phone (FilePull); the answer goes back where it came from.
    var reply: (@Sendable (SBEnvelope) async -> Void)?
}

/// The link to the Android phone. `LiveLink` is the real one; tests use a fake.
nonisolated protocol LinkService: Sendable {
    /// In order, buffered from the start. Single consumer.
    var messages: AsyncStream<LinkMessage> { get }
    func statusUpdates() async -> AsyncStream<LinkStatus>
    func start() async throws
    func setForeground(_ foreground: Bool) async
    /// Looks for the phone again now instead of after the next pause.
    func retryNow() async
    func pair(with url: String) async throws
    func cancelPairing() async
    func unpair() async throws
    /// Waits for the reply; an error reply throws `LinkError.remote`.
    func request(_ envelope: SBEnvelope, timeout: Duration) async throws -> SBEnvelope
    /// The same, only while that session is the active one; `LinkError.connectionLost` otherwise.
    func request(_ envelope: SBEnvelope, on session: UInt64, timeout: Duration) async throws -> SBEnvelope
    /// The same on any session that is open: for files, which stay on Wi-Fi (files.md).
    func request(_ envelope: SBEnvelope, onOpen session: UInt64, timeout: Duration) async throws -> SBEnvelope
    /// A call that is here keeps Wi-Fi, also in the background.
    func setCallActive(_ callActive: Bool) async
    /// What happened to the connection. Single consumer.
    var history: AsyncStream<LinkHistoryEvent> { get }
    /// Asks the phone whether it is there, and replaces a session that is dead. Whenever the app runs again.
    func verify() async
    /// The same, and waits for a connection. True when there is one.
    func refresh(within time: Duration) async -> Bool
    /// What the user allows; at once.
    func setMode(_ mode: ConnectionMode) async
    /// Opens the sound of a call, over Wi-Fi when that is the active connection, otherwise over Bluetooth.
    func openAudio(callID: String) async throws -> any CallSound
}

nonisolated extension LinkService {
    func request(_ envelope: SBEnvelope) async throws -> SBEnvelope { try await request(envelope, timeout: .seconds(15)) }
    func request(_ envelope: SBEnvelope, on session: UInt64, timeout: Duration) async throws -> SBEnvelope { try await request(envelope, timeout: timeout) }
    func request(_ envelope: SBEnvelope, onOpen session: UInt64, timeout: Duration) async throws -> SBEnvelope { try await request(envelope, on: session, timeout: timeout) }
}

/// `LinkClient`: Bluetooth, Wi-Fi, Keychain and Secure Enclave.
nonisolated final class LiveLink: LinkService {
    let messages: AsyncStream<LinkMessage>
    let history: AsyncStream<LinkHistoryEvent>
    private let client: LinkClient

    init(client: LinkClient) {
        self.client = client
        history = client.history
        let (stream, continuation) = AsyncStream<LinkMessage>.makeStream()
        messages = stream
        Task {
            for await incoming in client.envelopes {
                var message = LinkMessage(envelope: incoming.envelope, session: incoming.session, transport: incoming.transport == .tcp ? .wifi : .bluetooth)
                if incoming.needsAcknowledgement {
                    message.acknowledge = { await incoming.acknowledge() }
                    message.refuse = { await incoming.refuse($0) }
                }
                if incoming.needsReply {
                    message.reply = { await incoming.reply($0) }
                    message.refuse = { await incoming.refuse($0) }
                }
                continuation.yield(message)
            }
            continuation.finish()
        }
    }

    func statusUpdates() async -> AsyncStream<LinkStatus> {
        let states = await client.stateUpdates()
        let (stream, continuation) = AsyncStream<LinkStatus>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let task = Task {
            for await state in states { continuation.yield(LinkStatus(state)) }
            continuation.finish()
        }
        continuation.onTermination = { _ in task.cancel() }
        return stream
    }

    func start() async throws { try await client.start() }
    func setForeground(_ foreground: Bool) async { await client.setForeground(foreground) }

    func retryNow() async {
        // Returning to the foreground is what makes the client drop its waiting times.
        await client.setForeground(false)
        await client.setForeground(true)
    }

    func pair(with url: String) async throws { try await client.pair(with: url) }
    func cancelPairing() async { await client.cancelPairing() }
    func unpair() async throws { try await client.unpair() }
    func request(_ envelope: SBEnvelope, timeout: Duration) async throws -> SBEnvelope { try await client.request(envelope, timeout: timeout) }
    func request(_ envelope: SBEnvelope, on session: UInt64, timeout: Duration) async throws -> SBEnvelope { try await client.request(envelope, on: session, timeout: timeout) }
    func request(_ envelope: SBEnvelope, onOpen session: UInt64, timeout: Duration) async throws -> SBEnvelope { try await client.request(envelope, onOpen: session, timeout: timeout) }
    func setCallActive(_ callActive: Bool) async { await client.setCallActive(callActive) }
    func verify() async { await client.verify() }
    func refresh(within time: Duration) async -> Bool { await client.refreshConnection(within: time) }
    func setMode(_ mode: ConnectionMode) async { await client.setMode(mode) }
    func openAudio(callID: String) async throws -> any CallSound { try await client.openAudio(callID: callID) }
}

nonisolated extension LinkStatus {
    init(_ state: LinkState) {
        phase = switch state.phase {
        case .stopped: .stopped
        case .locked: .locked
        case .unpaired: .unpaired
        case .searching: .searching
        case .connecting: .connecting
        case .connected(let kind): .connected(kind == .tcp ? .wifi : .bluetooth)
        }
        isPairing = state.isPairing
        bluetooth = state.bluetooth
        wifi = state.wifi
        activeSession = state.activeSession
        wifiSession = state.wifiSession
        mode = state.mode
        wifiProblem = state.wifiProblem
        hasTunnel = state.hasTunnel
        sound = state.sound
    }
}
