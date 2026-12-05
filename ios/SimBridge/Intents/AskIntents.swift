import AppIntents
import Foundation

/// A message for a shortcut. It exists only in the answer: nothing of it is given to Siri or Spotlight to keep.
struct FoundMessage: TransientAppEntity {
    static let typeDisplayRepresentation = TypeDisplayRepresentation(name: LocalizedStringResource("Message", table: "Intents"))

    @Property(title: LocalizedStringResource("Person", table: "Intents")) var person: String
    @Property(title: LocalizedStringResource("Text", table: "Intents")) var text: String
    @Property(title: LocalizedStringResource("Date", table: "Intents")) var date: Date
    @Property(title: LocalizedStringResource("Sent by You", table: "Intents")) var isOutgoing: Bool

    init() {
        person = ""
        text = ""
        date = .distantPast
        isOutgoing = false
    }

    init(person: String, text: String, date: Date, isOutgoing: Bool) {
        self.init()
        self.person = person
        self.text = text
        self.date = date
        self.isOutgoing = isOutgoing
    }

    var displayRepresentation: DisplayRepresentation {
        DisplayRepresentation(title: LocalizedStringResource(stringLiteral: text), subtitle: LocalizedStringResource(stringLiteral: person))
    }
}

/// The messages that are on this iPhone. Not from a locked one.
struct SearchMessagesIntent: AppIntent {
    static let title = LocalizedStringResource("Search Messages of Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Finds messages that contain a text.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Text", table: "Intents"), requestValueDialog: IntentDialog(LocalizedStringResource("What do you want to find?", table: "Intents")))
    var text: String

    @Parameter(title: LocalizedStringResource("Number of Messages", table: "Intents"), default: 10, inclusiveRange: (1, 50))
    var limit: Int

    static var parameterSummary: some ParameterSummary {
        Summary("Search messages for \(\.$text)", table: "Intents") {
            \.$limit
        }
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ReturnsValue<[FoundMessage]> & ProvidesDialog {
        let found = try await SecondLine.required().search(text, limit: limit)
        let dialog = found.first.map { first in
            IntentDialog(LocalizedStringResource("\(found.count) found. The newest, with \(first.person): \(first.text)", table: "Intents"))
        } ?? IntentDialog(LocalizedStringResource("Nothing was found.", table: "Intents"))
        return .result(value: found, dialog: dialog)
    }
}

/// What this iPhone has of one conversation, newest first. Not from a locked one, and nothing is marked as read.
struct LatestMessagesIntent: AppIntent {
    static let title = LocalizedStringResource("Latest Messages on Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Gets the latest messages with a person.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Person", table: "Intents"), requestValueDialog: IntentDialog(LocalizedStringResource("With whom?", table: "Intents")))
    var recipient: RecipientEntity

    @Parameter(title: LocalizedStringResource("Number of Messages", table: "Intents"), default: 3, inclusiveRange: (1, 20))
    var limit: Int

    static var parameterSummary: some ParameterSummary {
        Summary("Get the latest messages with \(\.$recipient)", table: "Intents") {
            \.$limit
        }
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ReturnsValue<[FoundMessage]> & ProvidesDialog {
        let found = try await SecondLine.required().latest(with: recipient, limit: limit)
        let dialog = found.first.map { newest in
            newest.isOutgoing
                ? IntentDialog(LocalizedStringResource("You wrote to \(recipient.spoken): \(newest.text)", table: "Intents"))
                : IntentDialog(LocalizedStringResource("\(newest.person) wrote: \(newest.text)", table: "Intents"))
        } ?? IntentDialog(LocalizedStringResource("There are no messages.", table: "Intents"))
        return .result(value: found, dialog: dialog)
    }
}

/// Says nothing about people, so also from a locked iPhone.
struct ConnectionIntent: AppIntent {
    static let title = LocalizedStringResource("Connection to Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Tells whether your Android phone is connected.", table: "Intents"))
    static let supportedModes: IntentModes = .background

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ReturnsValue<Bool> & ProvidesDialog {
        let connection = try await SecondLine.required().connection()
        let dialog: IntentDialog
        if !connection.isConnected {
            dialog = IntentDialog(LocalizedStringResource("Your Android phone isn’t connected.", table: "Intents"))
        } else if let battery = connection.battery {
            let percent = (Double(battery) / 100).formatted(.percent)
            dialog = connection.isWifi
                ? IntentDialog(LocalizedStringResource("Your Android phone is connected over Wi-Fi. Its battery has \(percent).", table: "Intents"))
                : IntentDialog(LocalizedStringResource("Your Android phone is connected over Bluetooth. Its battery has \(percent).", table: "Intents"))
        } else {
            dialog = IntentDialog(LocalizedStringResource("Your Android phone is connected.", table: "Intents"))
        }
        return .result(value: connection.isConnected, dialog: dialog)
    }
}

/// It rings at full volume: not from a locked iPhone.
struct RingPhoneIntent: AppIntent {
    static let title = LocalizedStringResource("Ring Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Rings your Android phone so that you find it.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        try await SecondLine.required().ring()
        return .result(dialog: IntentDialog(LocalizedStringResource("Your Android phone rings.", table: "Intents")))
    }
}

struct StopRingingIntent: AppIntent {
    static let title = LocalizedStringResource("Stop Ringing Android Phone", table: "Intents")
    static let supportedModes: IntentModes = .background

    init() {}

    @MainActor func perform() async throws -> some IntentResult {
        try await SecondLine.required().stopRinging()
        return .result()
    }
}

/// Asks first: it costs mobile data and battery there, and may end the Wi-Fi of the Android phone. Never says the password.
struct SharingIntent: AppIntent {
    static let title = LocalizedStringResource("Set Internet Sharing", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Switches the hotspot of your Android phone on or off.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Internet Sharing", table: "Intents"))
    var isOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn internet sharing \(\.$isOn)", table: "Intents")
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        let line = try SecondLine.required()
        try await requestConfirmation(
            actionName: isOn ? .turnOn : .turnOff,
            dialog: isOn
                ? IntentDialog(LocalizedStringResource("Switch internet sharing on? It uses the mobile data of your Android phone.", table: "Intents"))
                : IntentDialog(LocalizedStringResource("Switch internet sharing off?", table: "Intents"))
        )
        let state = try await line.setSharing(isOn)
        let dialog: LocalizedStringResource = switch state.phase {
        case .on: LocalizedStringResource("Internet sharing is on.", table: "Intents")
        case .starting: LocalizedStringResource("Internet sharing is being switched on.", table: "Intents")
        case .stopping: LocalizedStringResource("Internet sharing is being switched off.", table: "Intents")
        default: LocalizedStringResource("Internet sharing is off.", table: "Intents")
        }
        return .result(dialog: IntentDialog(dialog))
    }
}

/// Settings, Focus, a Focus, Focus Filters. iOS calls it when the Focus begins, and with the defaults when it ends, also while the app does not run.
/// Calls ring in every Focus that lets CallKit ring: a filter that swallows calls would be found out too late.
struct LineFocusFilter: SetFocusFilterIntent {
    static let title = LocalizedStringResource("Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Chooses which SIM may notify. Others are listed without a sound.", table: "Intents"))

    @Parameter(title: LocalizedStringResource("SIMs That Notify", table: "Intents"), description: LocalizedStringResource("Without a choice, both.", table: "Intents"))
    var sims: [SimChoice]?

    @Parameter(title: LocalizedStringResource("Notifications of the Android Phone", table: "Intents"), default: true)
    var mirrored: Bool

    init() {}

    var displayRepresentation: DisplayRepresentation {
        let chosen = Set(sims ?? [])
        let title: LocalizedStringResource = switch (chosen.contains(.one), chosen.contains(.two)) {
        case (true, false): LocalizedStringResource("Only SIM 1 notifies", table: "Intents")
        case (false, true): LocalizedStringResource("Only SIM 2 notifies", table: "Intents")
        default: LocalizedStringResource("Both SIMs notify", table: "Intents")
        }
        return mirrored
            ? DisplayRepresentation(title: title)
            : DisplayRepresentation(title: title, subtitle: LocalizedStringResource("Without notifications of the Android phone", table: "Intents"))
    }

    /// Both SIMs are the same as none.
    var rules: FocusRules {
        var rules = FocusRules()
        rules.sims = Set((sims ?? []).map(\.slot))
        if rules.sims.count == SimSlot.allCases.count { rules.sims = [] }
        rules.allowsMirrored = mirrored
        return rules
    }

    @MainActor func perform() async throws -> some IntentResult {
        rules.save(.standard)
        return .result()
    }

    /// iOS may have changed the Focus while the app was not asked (after an update, or a restart).
    static func refresh(_ defaults: UserDefaults) async {
        let now = (try? await LineFocusFilter.current)?.rules ?? FocusRules()
        now.save(defaults)
    }
}
