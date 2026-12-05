import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// A contact on its way to the Android phone (sync.md, Saving a contact on Android).
nonisolated struct ContactDraft: Codable, Sendable, Equatable, Identifiable {
    enum State: String, Codable, Sendable {
        /// Sent at the next connection, or again after a while.
        case waiting
        /// WRITE_CONTACTS is not allowed on the phone.
        case needsPermission
        /// The Android app does not know it yet.
        case needsUpdate
        /// The phone does not take it as it is.
        case refused
        /// The contact that gets the numbers is not there any more.
        case gone
        /// The pairing it was made for is over: only the user sends it now.
        case held
        /// Changed on the phone meanwhile: the user decides.
        case conflict
        /// The phone has it; its copy is on the way here.
        case saved

        var retriesByItself: Bool { self == .waiting || self == .needsPermission || self == .needsUpdate }
    }

    /// Kept over every repeat: the phone saves each once.
    let id: String
    /// Empty: a new contact.
    var lookupKey = ""
    /// Of the contact that gets the numbers.
    var name: String
    var numbers: [ContactNumber]
    var state = State.waiting
    /// How an existing contact should be, with all its numbers.
    var edit: Edit?
    /// One of the favourites there, or not any more; nothing else.
    var star: Bool?

    struct Edit: Codable, Sendable, Equatable {
        /// Of what the user changed.
        var version: String
        var emails: [ContactEmail]
    }
}

/// Sends contacts to the Android phone, one at a time, in the order of the user's wishes. Nothing is dropped without the phone's
/// answer or the user's touch; it is kept in the protected store. Nothing here logs.
final class ContactOutbox {
    struct Timing: Sendable {
        /// The phone takes at most 20 in a minute.
        var busy: Duration = .seconds(65)
        var failed: Duration = .seconds(30)
    }

    private static let key = "contactDrafts"
    static let maximumNumbers = 20
    static let maximumName = 200
    static let maximumNumber = 64

    private let link: any LinkService
    private let timing: Timing
    private let store: () async -> MessageStore?
    private(set) var drafts: [ContactDraft] = []
    private(set) var sending: ContactDraft.ID?
    var onChange: () -> Void = {}
    var isConnected: () -> Bool = { true }
    /// Something else was changed there: it should be asked for.
    var onConflict: () -> Void = {}
    private var isLoaded = false
    private var task: Task<Void, Never>?
    private var again: Task<Void, Never>?

    init(link: any LinkService, timing: Timing = Timing(), store: @escaping () async -> MessageStore?) {
        self.link = link
        self.timing = timing
        self.store = store
    }

    func load() async {
        guard !isLoaded, let store = await store(), let data = try? await store.value(Self.key) else {
            isLoaded = true
            return
        }
        let saved = (try? JSONDecoder().decode([ContactDraft].self, from: data)) ?? []
        // What was added meanwhile comes after it.
        drafts = saved.filter { draft in draft.state != .saved && !drafts.contains { $0.id == draft.id } } + drafts
        isLoaded = true
        onChange()
    }

    /// False when it could not be stored; nothing was sent then.
    func add(_ draft: ContactDraft) async -> Bool {
        await load()
        let before = drafts
        // A later wish for the same takes the place of one that was not sent yet.
        if draft.edit != nil || draft.star != nil {
            drafts.removeAll { $0.id != sending && $0.lookupKey == draft.lookupKey && ($0.edit != nil) == (draft.edit != nil) && ($0.star != nil) == (draft.star != nil) && $0.state != .saved }
        }
        drafts.append(draft)
        guard await save() else {
            drafts = before
            return false
        }
        onChange()
        send()
        return true
    }

    /// The user's touch.
    func retry(_ id: ContactDraft.ID) {
        guard let index = drafts.firstIndex(where: { $0.id == id }) else { return }
        drafts[index].state = .waiting
        onChange()
        Task {
            _ = await save()
            send()
        }
    }

    func discard(_ id: ContactDraft.ID) {
        drafts.removeAll { $0.id == id }
        onChange()
        Task { _ = await save() }
    }

    /// On every new session.
    func connected() {
        Task {
            await load()
            for index in drafts.indices where drafts[index].state.retriesByItself { drafts[index].state = .waiting }
            if !drafts.isEmpty { send() }
        }
    }

    /// The pairing is over; what is here was meant for that phone.
    func unpaired() {
        again?.cancel()
        Task {
            await load()
            guard drafts.contains(where: { $0.state.retriesByItself || $0.state == .saved }) else { return }
            drafts.removeAll { $0.state == .saved }
            for index in drafts.indices where drafts[index].state.retriesByItself { drafts[index].state = .held }
            onChange()
            _ = await save()
        }
    }

    /// Everything else was erased for another phone.
    func keep() async {
        await load()
        if !drafts.isEmpty { _ = await save() }
    }

    /// The phone's copy came here.
    func arrived(_ isHere: (ContactDraft) -> Bool) {
        let before = drafts.count
        drafts.removeAll { $0.state == .saved && isHere($0) }
        guard drafts.count != before else { return }
        onChange()
        Task { _ = await save() }
    }

    private func send() {
        guard task == nil else { return }
        again?.cancel()
        task = Task { [weak self] in
            await BackgroundTime.run("contact") { await self?.sendAll() }
            self?.task = nil
        }
    }

    private func sendAll() async {
        await load()
        while isConnected(), let draft = drafts.first(where: { $0.state == .waiting }) {
            let envelope = Self.envelope(draft)
            sending = draft.id
            onChange()
            let result: ContactDraft.State
            var pause: Duration?
            do {
                if case .contactSaved = try await link.request(envelope).payload { result = .saved } else { result = .needsUpdate }
            } catch LinkError.remote(let code) {
                switch code {
                case .permissionDenied: result = .needsPermission
                case .unsupported: result = .needsUpdate
                case .invalidArgument: result = .refused
                case .conflict: result = .conflict
                case .notFound: result = .gone
                case .busy: (result, pause) = (.waiting, timing.busy)
                default: (result, pause) = (.waiting, timing.failed)
                }
            } catch {
                // Not connected, or no answer: again with the same id at the next connection.
                result = .waiting
                if case LinkError.notConnected = error {} else { pause = timing.failed }
            }
            sending = nil
            // Discarded meanwhile: the phone may have it all the same.
            if let index = drafts.firstIndex(where: { $0.id == draft.id }) {
                drafts[index].state = result
                _ = await save()
            }
            if result == .conflict { onConflict() }
            onChange()
            guard result == .waiting else { continue }
            if let pause {
                again = Task { [weak self] in
                    try? await Task.sleep(for: pause)
                    if !Task.isCancelled { self?.send() }
                }
            }
            return
        }
    }

    private static func envelope(_ draft: ContactDraft) -> SBEnvelope {
        var envelope = SBEnvelope()
        let numbers = draft.numbers.map {
            var number = SBPhoneNumber()
            number.number = $0.number
            number.label = $0.label
            number.id = Int64($0.rowID ?? 0)
            return number
        }
        if let star = draft.star {
            envelope.starContact.lookupKey = draft.lookupKey
            envelope.starContact.starred = star
        } else if let edit = draft.edit {
            envelope.editContact.clientID = draft.id
            envelope.editContact.lookupKey = draft.lookupKey
            envelope.editContact.version = edit.version
            envelope.editContact.displayName = draft.name
            envelope.editContact.numbers = numbers
            envelope.editContact.emails = edit.emails.map {
                var email = SBEmailAddress()
                email.address = $0.address
                email.label = $0.label
                email.id = Int64($0.rowID ?? 0)
                return email
            }
        } else {
            envelope.saveContact.clientID = draft.id
            envelope.saveContact.lookupKey = draft.lookupKey
            envelope.saveContact.displayName = draft.lookupKey.isEmpty ? draft.name : ""
            envelope.saveContact.numbers = numbers
        }
        return envelope
    }

    private func save() async -> Bool {
        guard let store = await store(), let data = try? JSONEncoder().encode(drafts) else { return false }
        return (try? await store.setValue(data, Self.key)) != nil
    }
}
