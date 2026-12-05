import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// A text that the Android phone sends at a time (scheduled.md). Kept in the protected store.
nonisolated struct ScheduledText: Codable, Identifiable, Equatable, Sendable {
    enum State: String, Codable, Sendable {
        /// Handed to the phone, which has not answered yet. The same id again is safe.
        case unconfirmed
        case waiting
        /// The phone was off too long.
        case missed
        /// The phone could not send it: no permission, or no such SIM.
        case failed
        /// The phone does not know it any more, or did not take it.
        case lost
    }

    /// `client_message_id`, also of the text that it becomes.
    let id: String
    var threadID: UUID
    var address: String
    var text: String
    var subscriptionID: Int
    var sendAt: Date
    var state: State

    var isOver: Bool { state == .missed || state == .failed || state == .lost }
}

/// Texts that the Android phone sends later, also when this iPhone is away. The phone's list is the truth. Nothing here logs.
@Observable
final class ScheduledTexts {
    enum Problem: Error, Equatable, Sendable {
        case notConnected, tooMany, invalid, notAllowed, needsUpdate, notKept, gone
        /// It is on its way to being sent.
        case tooLate
    }

    private static let key = "scheduledTexts"
    static let longest: TimeInterval = 366 * 24 * 3600
    /// The phone forgets what is over after this.
    private static let remembered: TimeInterval = 7 * 24 * 3600

    /// The next first.
    private(set) var texts: [ScheduledText] = []
    /// Android gives no exact times.
    private(set) var isInexact = false
    private(set) var needsUpdate = false
    private(set) var cancelling: Set<String> = []

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let store: () async -> MessageStore?
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored var patience: () async -> Void = {}
    /// A conversation has a new message.
    @ObservationIgnored var onSent: (UUID) -> Void = { _ in }
    @ObservationIgnored private var isLoaded = false
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var sending: Set<String> = []

    init(link: any LinkService, now: @escaping () -> Date, store: @escaping () async -> MessageStore?) {
        self.link = link
        self.now = now
        self.store = store
    }

    func inThread(_ id: UUID) -> [ScheduledText] { texts.filter { $0.threadID == id } }

    func load() async {
        guard !isLoaded, let store = await store(), !isLoaded else { return }
        let saved = (try? await store.value(Self.key)).flatMap { $0 }.flatMap { try? JSONDecoder().decode([ScheduledText].self, from: $0) } ?? []
        guard !isLoaded else { return }
        isLoaded = true
        texts = sorted(saved.filter { text in !texts.contains { $0.id == text.id } } + texts)
    }

    private func sorted(_ texts: [ScheduledText]) -> [ScheduledText] { texts.sorted { $0.sendAt < $1.sendAt } }

    @discardableResult
    private func save() async -> Bool {
        guard let store = await store(), let data = try? JSONEncoder().encode(texts) else { return false }
        return (try? await store.setValue(data, Self.key)) != nil
    }

    // MARK: - The user

    /// Nil: the phone has it, or will be asked again whether it has.
    func add(_ text: String, to address: String, in thread: UUID, subscriptionID: Int, at date: Date) async -> Problem? {
        await load()
        await patience()
        let new = ScheduledText(
            id: UUID().uuidString, threadID: thread, address: AddressMatcher.cleaned(address), text: text, subscriptionID: subscriptionID, sendAt: date, state: .unconfirmed
        )
        texts = sorted(texts + [new])
        guard await save() else {
            texts.removeAll { $0.id == new.id }
            return .notKept
        }
        let problem = await send(new)
        guard let problem else { return nil }
        // Refused, so nothing of it stays.
        texts.removeAll { $0.id == new.id }
        await save()
        return problem
    }

    /// Nil: cancelled, or nothing was left to cancel.
    func cancel(_ id: String) async -> Problem? {
        guard let text = texts.first(where: { $0.id == id }) else { return nil }
        if text.isOver {
            drop(id)
            return nil
        }
        guard cancelling.insert(id).inserted else { return .tooLate }
        defer { cancelling.remove(id) }
        await patience()
        var envelope = SBEnvelope()
        envelope.scheduledRequest.action = .cancel
        envelope.scheduledRequest.clientMessageID = id
        do {
            guard case .scheduledList(let list) = try await link.request(envelope).payload else { return .needsUpdate }
            await apply(list, isWhole: false)
            return list.messages.first { $0.clientMessageID == id }?.state == .handedOver ? .tooLate : nil
        } catch LinkError.remote(.notFound) {
            drop(id)
            return nil
        } catch {
            return Self.problem(error)
        }
    }

    private func drop(_ id: String) {
        texts.removeAll { $0.id == id }
        Task { await save() }
    }

    // MARK: - The phone

    func connected() {
        Task {
            await load()
            for text in texts where text.state == .unconfirmed {
                if let problem = await send(text), problem != .notConnected, let index = texts.firstIndex(where: { $0.id == text.id }) {
                    texts[index].state = .lost
                    await save()
                }
            }
            await ask()
        }
    }

    private func ask() async {
        var envelope = SBEnvelope()
        envelope.scheduledRequest.action = .get
        do {
            guard case .scheduledList(let list) = try await link.request(envelope).payload else { return }
            needsUpdate = false
            await apply(list, isWhole: true)
        } catch LinkError.remote(.unsupported) {
            needsUpdate = true
        } catch {}
    }

    /// Nil: accepted, or not known yet.
    private func send(_ text: ScheduledText) async -> Problem? {
        guard sending.insert(text.id).inserted else { return nil }
        defer { sending.remove(text.id) }
        var envelope = SBEnvelope()
        envelope.scheduleSms.sms.address = text.address
        envelope.scheduleSms.sms.body = text.text
        envelope.scheduleSms.sms.subscriptionID = Int32(clamping: text.subscriptionID)
        envelope.scheduleSms.sms.clientMessageID = text.id
        envelope.scheduleSms.sendAtMs = UInt64(max(0, text.sendAt.timeIntervalSince1970 * 1000))
        do {
            guard case .scheduledList(let list) = try await link.request(envelope).payload else { return .needsUpdate }
            await apply(list, isWhole: false)
            return nil
        } catch LinkError.connectionLost, LinkError.timedOut {
            return nil
        } catch {
            return Self.problem(error)
        }
    }

    private static func problem(_ error: any Error) -> Problem {
        switch error {
        case LinkError.remote(.busy): .tooMany
        case LinkError.remote(.permissionDenied): .notAllowed
        case LinkError.remote(.unsupported): .needsUpdate
        case LinkError.remote(.notFound): .gone
        case LinkError.remote: .invalid
        default: .notConnected
        }
    }

    /// A push: whole.
    func receive(_ list: SBScheduledList, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        Task {
            await load()
            await apply(list, isWhole: true)
        }
    }

    private func apply(_ list: SBScheduledList, isWhole: Bool) async {
        isInexact = list.inexact
        var dropped: Set<String> = []
        for message in list.messages.prefix(500) {
            let id = message.clientMessageID
            let known = texts.firstIndex { $0.id == id }
            switch message.state {
            case .waiting:
                let date = Date(timeIntervalSince1970: Double(message.sendAtMs) / 1000)
                if let known {
                    texts[known].state = .waiting
                    texts[known].sendAt = date
                } else if !id.isEmpty, let store = await store(), let thread = try? await store.openThread(message.address), !texts.contains(where: { $0.id == id }) {
                    texts.append(ScheduledText(
                        id: id, threadID: thread, address: message.address, text: message.body, subscriptionID: Int(message.subscriptionID), sendAt: date, state: .waiting
                    ))
                }
            case .handedOver:
                if known != nil { await becomeMessage(id) }
            case .cancelled: dropped.insert(id)
            case .missed: if let known { texts[known].state = .missed }
            case .failed: if let known { texts[known].state = .failed }
            default: break
            }
        }
        texts.removeAll { dropped.contains($0.id) }
        if isWhole {
            let there = Set(list.messages.map(\.clientMessageID))
            for index in texts.indices where texts[index].state == .waiting && !there.contains(texts[index].id) { texts[index].state = .lost }
            texts.removeAll { $0.isOver && now().timeIntervalSince($0.sendAt) > Self.remembered }
        }
        texts = sorted(texts)
        await save()
    }

    /// It is a message of the conversation from here on; SmsStatus tells the rest. Also when that comes first.
    func becomeMessage(_ id: String) async {
        await load()
        guard let text = texts.first(where: { $0.id == id }), let store = await store(),
              (try? await store.addScheduled(text, now: now())) != nil else { return }
        texts.removeAll { $0.id == id }
        await save()
        onSent(text.threadID)
    }

    /// The pairing is over: the phone cancels what waits.
    func reset() {
        texts = []
        isLoaded = false
        needsUpdate = false
        Task {
            guard let store = await store() else { return }
            if texts.isEmpty { try? await store.setValue(Data("[]".utf8), Self.key) }
        }
    }

    #if DEBUG
    func useSample(_ sample: [ScheduledText]) {
        isLoaded = true
        texts = sample
    }
    #endif
}
