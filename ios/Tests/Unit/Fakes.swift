import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// A phone under the test's control.
@MainActor
final class FakeLink: LinkService {
    nonisolated let messages: AsyncStream<LinkMessage>
    private nonisolated let incoming: AsyncStream<LinkMessage>.Continuation
    private nonisolated let statuses: AsyncStream<LinkStatus>
    private nonisolated let statusContinuation: AsyncStream<LinkStatus>.Continuation

    private(set) var status = LinkStatus()
    private(set) var calls: [String] = []
    private(set) var requests: [SBEnvelope] = []
    private(set) var acknowledged: [UInt64] = []
    var startError: (any Error)?
    var pairError: (any Error)?
    var unpairError: (any Error)?
    /// The answer to a request; the default acknowledges SendSms and has no history.
    var answer: @MainActor (SBEnvelope) async throws -> SBEnvelope = FakeLink.accept
    /// Runs inside `pair`, before it returns.
    var whilePairing: @MainActor () async -> Void = {}

    init() {
        (messages, incoming) = AsyncStream.makeStream()
        (history, happened) = AsyncStream.makeStream()
        (statuses, statusContinuation) = AsyncStream.makeStream()
        statusContinuation.yield(LinkStatus())
    }

    static func accept(_ envelope: SBEnvelope) -> SBEnvelope {
        var reply = SBEnvelope()
        switch envelope.payload {
        case .smsHistoryRequest: reply.smsHistoryPage = SBSmsHistoryPage()
        case .callLogSyncRequest: reply.callLogPage = SBCallLogPage()
        case .contactsSyncRequest: reply.contactsPage = SBContactsPage()
        case .filesRequest: reply.fileList = SBFileList()
        case .mirrorRequest: reply.mirrorState = SBMirrorState()
        case .blockRequest: reply.blockState = SBBlockState()
        case .scheduledRequest, .scheduleSms: reply.scheduledList = SBScheduledList()
        case .mmsSyncRequest: reply.mmsPage = SBMmsPage()
        default: reply.ack = SBAck()
        }
        return reply
    }

    @MainActor func statusUpdates() async -> AsyncStream<LinkStatus> { statuses }
    @MainActor func start() async throws {
        calls.append("start")
        if let startError { throw startError }
    }
    @MainActor func setForeground(_ foreground: Bool) async { calls.append("foreground \(foreground)") }
    @MainActor func retryNow() async { calls.append("retry") }
    @MainActor func pair(with url: String) async throws {
        calls.append("pair")
        if let pairError { throw pairError }
        await whilePairing()
    }
    @MainActor func cancelPairing() async { calls.append("cancel") }
    @MainActor func unpair() async throws {
        calls.append("unpair")
        if let unpairError { throw unpairError }
        set(.unpaired)
    }
    @MainActor func request(_ envelope: SBEnvelope, timeout: Duration) async throws -> SBEnvelope {
        requests.append(envelope)
        guard status.transport != nil else { throw LinkError.notConnected }
        return try await answer(envelope)
    }

    /// What was asked on which session.
    private(set) var onSessions: [(session: UInt64, envelope: SBEnvelope)] = []
    @MainActor func request(_ envelope: SBEnvelope, onOpen session: UInt64, timeout: Duration) async throws -> SBEnvelope {
        onSessions.append((session, envelope))
        guard session == status.activeSession || session == status.wifiSession else { throw LinkError.connectionLost }
        return try await request(envelope, timeout: timeout)
    }

    /// The sound of a call; the default refuses.
    var openSound: @MainActor (String) async throws -> FakeSound = { _ in throw LinkError.audioUnavailable }
    private(set) var soundRequests: [String] = []
    nonisolated let history: AsyncStream<LinkHistoryEvent>
    nonisolated let happened: AsyncStream<LinkHistoryEvent>.Continuation
    private(set) var verifications = 0
    @MainActor func verify() async { verifications += 1 }
    var refreshes: @MainActor () async -> Bool = { true }
    @MainActor func refresh(within time: Duration) async -> Bool { await refreshes() }
    private(set) var modes: [ConnectionMode] = []
    @MainActor func setMode(_ mode: ConnectionMode) async {
        modes.append(mode)
        status.mode = mode
        statusContinuation.yield(status)
    }
    private(set) var callActive = false
    private(set) var callActiveChanges = 0
    @MainActor func setCallActive(_ callActive: Bool) async {
        self.callActive = callActive
        callActiveChanges += 1
    }
    @MainActor func openAudio(callID: String) async throws -> any CallSound {
        soundRequests.append(callID)
        return try await openSound(callID)
    }

    var sent: [SBSendSms] {
        requests.compactMap { if case .sendSms(let sms) = $0.payload { sms } else { nil } }
    }
    var historyRequests: [SBSmsHistoryRequest] {
        requests.compactMap { if case .smsHistoryRequest(let request) = $0.payload { request } else { nil } }
    }

    /// Counts sessions: each `connect` is a new one.
    private var sessions: UInt64 = 0
    func set(_ phase: LinkStatus.Phase, isPairing: Bool = false) {
        if case .connected = phase {
            sessions += 1
            status.activeSession = sessions
        } else {
            status.activeSession = nil
        }
        status.phase = phase
        status.isPairing = isPairing
        statusContinuation.yield(status)
    }
    func change(_ change: (inout LinkStatus) -> Void) {
        change(&status)
        statusContinuation.yield(status)
    }
    func set(bluetooth: BluetoothAvailability) {
        status.bluetooth = bluetooth
        statusContinuation.yield(status)
    }

    /// Delivers an event that the phone repeats until it is acknowledged.
    func deliver(_ id: UInt64, _ fill: (inout SBEnvelope) -> Void) {
        var envelope = SBEnvelope()
        envelope.requestID = id
        fill(&envelope)
        incoming.yield(LinkMessage(envelope: envelope, acknowledge: { await self.acknowledge(id) }, refuse: { code in await self.refuse(id, code) }))
    }
    func deliverSMS(_ request: UInt64, id: Int64, from address: String, _ text: String, dateMs: UInt64 = 1_800_000_000_000, subscription: Int32 = 1) {
        deliver(request) { $0.smsReceived.message = Self.sms(id, address, text, dateMs, subscription: subscription) }
    }
    func deliverStatus(_ request: UInt64, _ client: String, _ state: SBSmsStatus.State, messageID: Int64 = 0) {
        deliver(request) {
            $0.smsStatus.clientMessageID = client
            $0.smsStatus.state = state
            $0.smsStatus.messageID = messageID
        }
    }
    func tell(session: UInt64 = 1, _ fill: (inout SBEnvelope) -> Void) {
        var envelope = SBEnvelope()
        fill(&envelope)
        incoming.yield(LinkMessage(envelope: envelope, session: session, acknowledge: nil))
    }
    enum Answer: Equatable { case reply(SBEnvelope), refused(SBError.Code), nothing }
    private final class Answered { var answer = Answer.nothing }
    /// The phone asks, and waits for the answer.
    func ask(transport: Transport = .wifi, session: UInt64 = 1, _ fill: (inout SBEnvelope) -> Void) async -> Answer {
        var envelope = SBEnvelope()
        envelope.requestID = 77
        fill(&envelope)
        let box = Answered()
        incoming.yield(LinkMessage(
            envelope: envelope, session: session, transport: transport, acknowledge: nil,
            refuse: { code in await MainActor.run { box.answer = .refused(code) } }, reply: { reply in await MainActor.run { box.answer = .reply(reply) } }
        ))
        let deadline = ContinuousClock.now + .seconds(10)
        while box.answer == .nothing, ContinuousClock.now < deadline { try? await Task.sleep(for: .milliseconds(5)) }
        return box.answer
    }
    private func acknowledge(_ id: UInt64) { acknowledged.append(id) }
    private(set) var refused: [UInt64: SBError.Code] = [:]
    private func refuse(_ id: UInt64, _ code: SBError.Code) { refused[id] = code }
    var callRequestsForLog: [SBCallLogSyncRequest] {
        requests.compactMap { if case .callLogSyncRequest(let request) = $0.payload { request } else { nil } }
    }
    var contactTokens: [String] {
        requests.compactMap { if case .contactsSyncRequest(let request) = $0.payload { request.sinceToken } else { nil } }
    }

    static func sms(_ id: Int64, _ address: String, _ text: String, _ dateMs: UInt64, box: SBSmsMessage.Box = .inbox, thread: Int64 = 7, subscription: Int32 = 1) -> SBSmsMessage {
        var sms = SBSmsMessage()
        sms.id = id
        sms.threadID = thread
        sms.address = address
        sms.body = text
        sms.dateMs = dateMs
        sms.box = box
        sms.subscriptionID = subscription
        return sms
    }
}

@MainActor
final class FakeNotifier: Notifier {
    private(set) var posted: [NotificationContent] = []
    private(set) var cleared: [UUID] = []
    private(set) var clearedThreads: [String] = []
    private(set) var clearedAll = 0
    private(set) var badge: Int?
    var onPost: @MainActor () async -> Void = {}

    @MainActor func access() async -> NotificationAccess { .allowed }
    @MainActor func requestAccess() async -> NotificationAccess { .allowed }
    @MainActor func post(_ content: NotificationContent) async {
        await onPost()
        posted.append(content)
    }
    /// What waits, by identifier, with its time.
    private(set) var scheduled: [String: (content: NotificationContent, delay: TimeInterval)] = [:]
    private(set) var schedulings = 0
    @MainActor func schedule(_ content: NotificationContent, after delay: TimeInterval) async {
        schedulings += 1
        scheduled[content.identifier] = (content, delay)
    }
    @MainActor func unschedule(_ identifier: String) async { scheduled[identifier] = nil }
    @MainActor func clear(thread: String) async { if let id = UUID(uuidString: thread) { cleared.append(id) } else { clearedThreads.append(thread) } }
    private(set) var clearedIdentifiers: [String] = []
    @MainActor func clear(identifier: String) async { clearedIdentifiers.append(identifier) }
    @MainActor func clearAll() async { clearedAll += 1 }
    @MainActor func setBadge(_ count: Int) async { badge = count }
    nonisolated func offer(rejectTexts: [String]) {}
}

@MainActor
final class World {
    let link = FakeLink()
    let notifier = FakeNotifier()
    /// Outlives the world: work that still runs may ask.
    private final class Surroundings {
        var settings = NotificationSettings()
        var now = Date(timeIntervalSince1970: 1_800_000_000)
    }
    private let surroundings = Surroundings()
    var settings: NotificationSettings {
        get { surroundings.settings }
        set { surroundings.settings = newValue }
    }
    var now: Date {
        get { surroundings.now }
        set { surroundings.now = newValue }
    }
    private(set) var controller: LinkController!
    let system = FakeCallSystem()
    let runTime = FakeRunTime()
    let device = FakeAudioDevice()
    let audio: CallAudio
    let calls: CallCenter
    let disk: FileDisk
    let inbox: ShareInbox

    init(disk: FileDisk = .temporary, inbox: ShareInbox = ShareInbox(directory: nil), timing: LinkController.Timing = World.fast, callTiming: CallCenter.Timing = World.fastCalls, makeStore: @escaping @Sendable () async throws -> MessageStore = { try await MessageStore.inMemory() }, callSystem: (FakeCallSystem) -> any CallSystem = { $0 }) {
        self.disk = disk
        self.inbox = inbox
        audio = CallAudio(link: link, device: device, timing: World.fastAudio)
        calls = CallCenter(link: link, system: callSystem(system), runTime: runTime, audio: audio, timing: callTiming)
        controller = LinkController(
            link: link, notifier: notifier, settings: { [surroundings] in surroundings.settings }, timing: timing,
            now: { [surroundings] in surroundings.now }, disk: disk, inbox: inbox, defaults: UserDefaults(suiteName: UUID().uuidString)!, fileTiming: .init(retry: .milliseconds(30)),
            pullTiming: .init(busy: .milliseconds(30), callGap: .milliseconds(5), answer: .seconds(2)), rowTiming: .init(doubt: .milliseconds(300), request: .seconds(5), settle: .milliseconds(200)), makeStore: makeStore
        )
        controller.calls = calls
    }

    nonisolated static let fast = LinkController.Timing(
        resendWindow: 600, confirmation: .milliseconds(150), replyWait: .milliseconds(300), gap: .zero, storeRetry: .milliseconds(20), rejectText: .milliseconds(200)
    )

    nonisolated static let fastAudio = CallAudio.Timing(giveUp: .milliseconds(200), retry: .milliseconds(20), slowRetry: .milliseconds(60), steady: .milliseconds(50))

    nonisolated static let fastCalls = CallCenter.Timing(
        ringingGrace: .milliseconds(150), activeGrace: .milliseconds(450), answer: .milliseconds(400), place: .milliseconds(600),
        connect: .milliseconds(200), firstState: .milliseconds(250), ringing: .seconds(30), request: .seconds(1), poll: .milliseconds(10),
        tryAgain: .milliseconds(30), resume: .milliseconds(50)
    )

    func connect(_ transport: Transport = .wifi) { link.set(.connected(transport)) }

    func model(grace: Duration = .seconds(15), gap: Duration = .zero, defaults: UserDefaults = UserDefaults(suiteName: UUID().uuidString)!) -> AppModel {
        return AppModel(controller: controller, calls: calls, notifier: notifier, defaults: defaults, graceBeforeDisconnected: grace, gapTime: gap)
    }

    func store() async -> MessageStore { await controller.openedStore() }
}

/// Waits until something becomes true; records a failure after a generous time (the Mac can be busy).
@MainActor
func eventually(_ what: Comment, within seconds: Double = 20, _ condition: () async -> Bool, sourceLocation: SourceLocation = #_sourceLocation) async {
    let deadline = ContinuousClock.now + .seconds(seconds)
    while ContinuousClock.now < deadline {
        if await condition() { return }
        try? await Task.sleep(for: .milliseconds(10))
    }
    Issue.record(what, sourceLocation: sourceLocation)
}

/// Long enough for wrong behaviour to show.
func aMoment() async { try? await Task.sleep(for: .milliseconds(150)) }

func phoneSMS(_ id: Int, _ text: String = "x", from address: String = "+15550100", at ms: Int = 1_800_000_000_000, thread: Int = 7, isOutgoing: Bool = false, status: MessageStatus = .delivered) -> PhoneSMS {
    PhoneSMS(id: id, threadID: thread, address: address, text: text, dateMs: ms, isOutgoing: isOutgoing, status: status, subscriptionID: 1)
}

extension MessageStore {
    func onlyThread() throws -> ThreadSnapshot? { try threads(limit: 10).first }
    func texts(_ thread: UUID) throws -> [String] { try latest(in: thread, limit: 1000).messages.map(\.text) }
    func all(_ thread: UUID) throws -> [MessageSnapshot] { try latest(in: thread, limit: 1000).messages }
}
