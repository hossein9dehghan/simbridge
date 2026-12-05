import AppIntents
import Foundation

/// What Siri, Shortcuts and the Phone app's Recents may do with the second line. One set of rules for all of them; nothing here logs.
final class SecondLine {
    /// Set once, when the app is put together.
    static var current: SecondLine?

    struct Timing: Sendable {
        /// iOS may have started the app for this a moment ago. Siri waits about 30 s in all.
        var connect: Duration = .seconds(15)
        var load: Duration = .seconds(3)
        /// Airplane mode takes some seconds.
        var change: Duration = .seconds(14)
        var poll: Duration = .milliseconds(100)
    }

    private let model: AppModel
    private let timing: Timing
    static let maximumSuggestions = 8
    private static let maximumMatches = 20

    init(model: AppModel, timing: Timing = Timing()) {
        self.model = model
        self.timing = timing
    }

    static func required() throws(SecondLineError) -> SecondLine {
        guard let current else { throw .notReady }
        return current
    }

    // MARK: - People

    /// The last people with a name that messages were exchanged with. Siri learns these names; numbers it does not.
    func suggested() -> [RecipientEntity] {
        var seen: Set<String> = []
        return Array(model.threads.lazy
            .filter { $0.canReply && $0.contact != nil }
            .sorted { $0.lastDate > $1.lastDate }
            .map { self.recipient($0.address) }
            .filter { seen.insert(AddressMatcher.key($0.id)).inserted }
            .prefix(Self.maximumSuggestions))
    }

    /// Nil for an address that cannot be answered.
    func recipient(_ address: String) -> RecipientEntity {
        let cleaned = AddressMatcher.cleaned(address)
        return RecipientEntity(id: cleaned, name: model.contact(forNumber: cleaned)?.name)
    }

    /// People whose name contains the text, and the text itself if it is a number.
    func recipients(matching text: String) -> [RecipientEntity] {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return [] }
        if AddressMatcher.canReply(to: text) { return [recipient(text)] }
        var found: [RecipientEntity] = []
        for contact in model.contacts where contact.matches(text) {
            found += contact.phones.filter { AddressMatcher.canReply(to: $0.number) }.map { RecipientEntity(id: AddressMatcher.cleaned($0.number), name: contact.name) }
        }
        for thread in model.threads where thread.canReply && SearchText.contains(thread.displayName, text) {
            found.append(recipient(thread.address))
        }
        var seen: Set<String> = []
        return Array(found.filter { seen.insert(AddressMatcher.key($0.id)).inserted }.prefix(Self.maximumMatches))
    }

    /// The list of conversations is read a moment after the app starts.
    func waitUntilLoaded() async {
        let deadline = ContinuousClock.now + timing.load
        while model.isLoading, ContinuousClock.now < deadline { try? await Task.sleep(for: timing.poll) }
    }

    // MARK: - Doing

    /// What can be said without a connection.
    func check(_ recipient: RecipientEntity, sim: SimChoice?) throws(SecondLineError) {
        try checkPaired()
        guard AddressMatcher.canReply(to: recipient.id) else { throw .cannotReply }
        _ = try subscription(sim)
    }

    /// Nothing is stored and nothing waits for later without a connection: Siri says that it was not sent.
    func send(_ text: String, to recipient: RecipientEntity, sim: SimChoice?) async throws(SecondLineError) {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw .emptyMessage }
        try check(recipient, sim: sim)
        try await waitForConnection()
        // Again: the phone may have told about its SIM cards meanwhile.
        let chosen = try subscription(sim)
        let store = await model.controller.openedStore()
        guard let thread = try? await store.openThread(recipient.id) else { throw .notSent }
        let last = (try? await store.thread(id: thread))?.lastSubscriptionID ?? 0
        switch await model.controller.send(text, in: thread, subscriptionID: chosen ?? model.controller.wantedSubscription(for: recipient.id) ?? last) {
        case .accepted: return
        case .unknown: throw .notConfirmed
        case .notSent, .none: throw .notSent
        }
    }

    /// The app is open: CallKit and the in-call screen take over, also with what goes wrong later.
    func call(_ recipient: RecipientEntity, sim: SimChoice?) throws(SecondLineError) {
        try checkPaired()
        switch EmergencyNumbers.problem(with: recipient.id) {
        case .emergency: throw .emergency
        case .some: throw .cannotCall
        case nil: break
        }
        _ = try subscription(sim)
        guard model.activeCall == nil else { throw .busy }
        Task { await model.controller.verify() }
        model.placeCall(to: recipient.id, sim: sim?.slot)
    }

    /// Opens a question in the app: nothing is dialled because of a text.
    func askToCall(numbersIn text: String) throws(SecondLineError) {
        try checkPaired()
        let found = NumberFinder.numbers(in: text)
        if found.isEmpty {
            // A number alone, as short as it may be.
            let alone = AddressMatcher.cleaned(text)
            guard !text.contains(where: \.isLetter), !AddressMatcher.digits(alone).isEmpty else { throw .noNumber }
            switch EmergencyNumbers.problem(with: text) {
            case .emergency: throw .emergency
            case .some: throw .cannotCall
            case nil: break
            }
            guard model.activeCall == nil else { throw .busy }
            return model.ask(.text, [alone])
        }
        guard model.activeCall == nil else { throw .busy }
        model.ask(.text, found.map(\.number))
    }

    // MARK: - Asking

    /// Messages of conversations that are not put aside, newest first.
    func search(_ text: String, limit: Int = 10) async throws(SecondLineError) -> [FoundMessage] {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { throw .emptySearch }
        try checkPaired()
        await waitUntilLoaded()
        let store = await model.controller.openedStore()
        guard let found = try? await store.messages(containing: text, limit: limit, notIn: Set(model.asideThreads.map(\.id))) else { throw .notReady }
        return found.map { self.found($0.message, $0.address) }
    }

    /// What this iPhone has; nothing is asked of the phone.
    func latest(with recipient: RecipientEntity, limit: Int) async throws(SecondLineError) -> [FoundMessage] {
        try checkPaired()
        let store = await model.controller.openedStore()
        do {
            guard let thread = try await store.findThread(recipient.id) else { return [] }
            return try await store.latest(in: thread, limit: min(max(limit, 1), 20)).messages.reversed().map { self.found($0, recipient.id) }
        } catch {
            throw .notReady
        }
    }

    private func found(_ message: MessageSnapshot, _ address: String) -> FoundMessage {
        let sender = message.mms.flatMap { $0.sender.isEmpty ? nil : $0.sender } ?? address
        let words = message.text.isEmpty ? message.mms.map { MMSKind($0.parts, isNotDownloaded: $0.isNotDownloaded).words } ?? "" : message.text
        return FoundMessage(person: model.personName(sender), text: words, date: message.date, isOutgoing: message.isOutgoing)
    }

    struct Connection: Equatable {
        var isConnected: Bool
        var isWifi = false
        var battery: Int?
    }

    /// iOS may have started the app for the question.
    func connection() async throws(SecondLineError) -> Connection {
        do {
            try await waitForConnection()
        } catch .notConnected {
            return Connection(isConnected: false)
        }
        return Connection(isConnected: true, isWifi: model.controller.status.transport == .wifi, battery: model.controller.phone.battery)
    }

    /// Until it stops by itself, or is stopped on the phone.
    func ring() async throws(SecondLineError) {
        try checkPaired()
        try await waitForConnection()
        await model.ringer.start()
        switch model.ringer.problem {
        case nil where model.ringer.isRinging: return
        case .needsUpdate: throw .needsUpdate
        case .notConnected: throw .notConnected
        default: throw .notRinging
        }
    }

    func stopRinging() async throws(SecondLineError) {
        try checkPaired()
        try await waitForConnection()
        await model.ringer.stop()
    }

    /// After the user's yes.
    func setSharing(_ isOn: Bool) async throws(SecondLineError) -> InternetSharing.State {
        try checkPaired()
        try await waitForConnection()
        await model.sharing.set(isOn)
        switch model.sharing.problem {
        case .needsUpdate: throw .needsUpdate
        case .notConnected: throw .notConnected
        case .tooOften: throw .tooOften
        case .noAnswer, .stillOn: throw .notConfirmedSharing
        case nil: break
        }
        guard let state = model.sharing.state else { throw .notConfirmedSharing }
        switch state.phase {
        case .failed, .unsupported, .needsServer: throw .noSharing
        default: return state
        }
    }

    /// A setting of the Android phone. Returns when the phone has read it back.
    func change(_ control: PhoneControls.Control, _ value: Int) async throws(SecondLineError) {
        try checkPaired()
        try await waitForConnection()
        let controls = model.controls
        await controls.set(control, value)
        let deadline = ContinuousClock.now + timing.change
        while controls.isBusy(control), ContinuousClock.now < deadline { try? await Task.sleep(for: timing.poll) }
        if controls.needsUpdate { throw .needsUpdate }
        if controls.access == .switchedOff { throw .controlsOff }
        switch controls.problems[control] {
        case .reason(.needsHelper): throw .noHelper
        case .reason(.inACall): throw .notInCall
        case .request(.notConnected): throw .notConnected
        case .request(.busy): throw .tooOften
        case .some: throw .notChanged
        case nil where controls.isBusy(control) || controls.items[control]?.value != value: throw .notChanged
        case nil: return
        }
    }

    private func checkPaired() throws(SecondLineError) {
        // Nil is not known yet: the connection will tell.
        if model.controller.status.isPaired == false { throw .notPaired }
    }

    /// Nil: the phone, or the conversation, decides.
    private func subscription(_ sim: SimChoice?) throws(SecondLineError) -> Int? {
        guard let sim, !model.controller.phone.sims.isEmpty else { return nil }
        guard let found = model.controller.phone.subscriptionID(for: sim.slot) else { throw .noSuchSim }
        return found
    }

    private func waitForConnection() async throws(SecondLineError) {
        Task { await model.controller.verify() }
        let deadline = ContinuousClock.now + timing.connect
        while model.controller.status.transport == nil {
            try checkPaired()
            guard ContinuousClock.now < deadline, !Task.isCancelled else { throw .notConnected }
            try? await Task.sleep(for: timing.poll)
        }
    }
}

/// Said by Siri and shown by Shortcuts.
nonisolated enum SecondLineError: Error, Equatable, CustomLocalizedStringResourceConvertible {
    case notReady, notPaired, notConnected, notSent, notConfirmed, emptyMessage, cannotReply, cannotCall, emergency, noSuchSim, busy
    case noNumber, emptySearch, needsUpdate, notRinging, tooOften, notConfirmedSharing, noSharing, controlsOff, noHelper, notInCall, notChanged

    var localizedStringResource: LocalizedStringResource {
        switch self {
        case .notReady: LocalizedStringResource("Open the app and try again.", table: "Intents")
        case .notPaired: LocalizedStringResource("No Android phone is paired yet. Open the app to pair one.", table: "Intents")
        case .notConnected: LocalizedStringResource("Your Android phone isn’t connected, so nothing was sent.", table: "Intents")
        case .noNumber: LocalizedStringResource("There is no phone number in this text.", table: "Intents")
        case .emptySearch: LocalizedStringResource("There is nothing to search for.", table: "Intents")
        case .needsUpdate: LocalizedStringResource("The app on your Android phone can’t do this yet. Update it there.", table: "Intents")
        case .notRinging: LocalizedStringResource("Your Android phone doesn’t ring now. Try again later.", table: "Intents")
        case .tooOften: LocalizedStringResource("That was too often. Try again in a while.", table: "Intents")
        case .notConfirmedSharing: LocalizedStringResource("Your Android phone didn’t confirm it. Look in the app.", table: "Intents")
        case .noSharing: LocalizedStringResource("Internet sharing can’t be switched on your Android phone now. Look in the app.", table: "Intents")
        case .controlsOff: LocalizedStringResource("Changing settings is switched off on your Android phone. Switch it on in the app there.", table: "Intents")
        case .noHelper: LocalizedStringResource("The helper on your Android phone isn’t running. Open the app there and start it.", table: "Intents")
        case .notInCall: LocalizedStringResource("Not during a call.", table: "Intents")
        case .notChanged: LocalizedStringResource("Your Android phone says it is as before. Look in the app.", table: "Intents")
        case .notSent: LocalizedStringResource("The message wasn’t sent. Open the conversation to try again.", table: "Intents")
        case .notConfirmed: LocalizedStringResource("Your Android phone didn’t confirm the message. Check the conversation before sending it again.", table: "Intents")
        case .emptyMessage: LocalizedStringResource("The message is empty.", table: "Intents")
        case .cannotReply: LocalizedStringResource("This sender can’t be answered.", table: "Intents")
        case .cannotCall: LocalizedStringResource("This number can’t be called on the second line.", table: "Intents")
        case .emergency: LocalizedStringResource("Emergency calls can’t go through this app. Dial the number in the Phone app of either phone.", table: "Intents")
        case .noSuchSim: LocalizedStringResource("This SIM is not in the Android phone.", table: "Intents")
        case .busy: LocalizedStringResource("Another call is in the way.", table: "Intents")
        }
    }
}
