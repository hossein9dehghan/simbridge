import AppIntents

/// Runs in the app's process, which iOS starts in the background for it. Asks before it sends: the text goes out from the owner's
/// number and may cost money. Never from a locked iPhone, like answering a notification.
struct SendMessageIntent: AppIntent {
    static let title = LocalizedStringResource("Send Message on Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Sends a text with the SIM of your Android phone.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("To", table: "Intents"), requestValueDialog: IntentDialog(LocalizedStringResource("Who is it for?", table: "Intents")))
    var recipient: RecipientEntity

    @Parameter(
        title: LocalizedStringResource("Message", table: "Intents"), inputOptions: String.IntentInputOptions(multiline: true),
        requestValueDialog: IntentDialog(LocalizedStringResource("What should it say?", table: "Intents"))
    )
    var text: String

    @Parameter(title: LocalizedStringResource("SIM", table: "Intents"), description: LocalizedStringResource("Without a choice, the SIM of the conversation.", table: "Intents"))
    var sim: SimChoice?

    static var parameterSummary: some ParameterSummary {
        Summary("Send \(\.$text) to \(\.$recipient)", table: "Intents") {
            \.$sim
        }
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        let line = try SecondLine.required()
        try line.check(recipient, sim: sim)
        let name = recipient.spoken
        try await requestConfirmation(
            actionName: .send, dialog: IntentDialog(LocalizedStringResource("Send “\(text)” to \(name) on the second line?", table: "Intents"))
        )
        try await line.send(text, to: recipient, sim: sim)
        // Accepted is not sent: a failure that comes later is a notification.
        return .result(dialog: IntentDialog(LocalizedStringResource("Your Android phone is sending it.", table: "Intents")))
    }
}

/// Opens the app: CallKit gives an app its sound for a call that it starts only while it is open.
struct CallIntent: AppIntent {
    static let title = LocalizedStringResource("Call on Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Calls with the SIM of your Android phone.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .foreground(.immediate)

    @Parameter(title: LocalizedStringResource("Person", table: "Intents"), requestValueDialog: IntentDialog(LocalizedStringResource("Who do you want to call?", table: "Intents")))
    var recipient: RecipientEntity

    @Parameter(title: LocalizedStringResource("SIM", table: "Intents"), description: LocalizedStringResource("Without a choice, the SIM set in the app.", table: "Intents"))
    var sim: SimChoice?

    static var parameterSummary: some ParameterSummary {
        Summary("Call \(\.$recipient)", table: "Intents") {
            \.$sim
        }
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult {
        try SecondLine.required().call(recipient, sim: sim)
        return .result()
    }
}

/// For the share sheet, through a shortcut that takes text. Opens the app with a question: which number, and with which SIM.
struct CallNumberIntent: AppIntent {
    static let title = LocalizedStringResource("Call with Second Line", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Finds the phone numbers in a text and asks before it calls one with the SIM of your Android phone.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .foreground(.immediate)

    @Parameter(
        title: LocalizedStringResource("Text", table: "Intents"), inputOptions: String.IntentInputOptions(multiline: true),
        requestValueDialog: IntentDialog(LocalizedStringResource("Which number, or which text with a number?", table: "Intents"))
    )
    var text: String

    static var parameterSummary: some ParameterSummary { Summary("Call a number in \(\.$text)", table: "Intents") }

    init() {}

    @MainActor func perform() async throws -> some IntentResult {
        try SecondLine.required().askToCall(numbersIn: text)
        return .result()
    }
}

/// Phrases for Siri and Spotlight. Every one needs the app's name, or one of `INAlternativeAppNames` ("Second Line"); a message's
/// text cannot be part of a phrase, so Siri asks for it. Siri does not speak Persian: the Persian phrases are for Shortcuts and Spotlight.
nonisolated struct SecondLineShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SendMessageIntent(),
            phrases: [
                "Send a message on \(.applicationName)",
                "Send a message with \(.applicationName)",
                "Text on \(.applicationName)",
                "Send \(\.$recipient) a message on \(.applicationName)",
                "Message \(\.$recipient) on \(.applicationName)",
                "Text \(\.$recipient) with \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Send Message", table: "Intents"), systemImageName: "bubble.left.and.bubble.right"
        )
        AppShortcut(
            intent: CallIntent(),
            phrases: [
                "Call on \(.applicationName)",
                "Make a call on \(.applicationName)",
                "Call with \(.applicationName)",
                "Call \(\.$recipient) on \(.applicationName)",
                "Call \(\.$recipient) with \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Call", table: "Intents"), systemImageName: "phone"
        )
        AppShortcut(
            intent: CallNumberIntent(),
            phrases: [
                "Call a number with \(.applicationName)",
                "Call this with \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Call Number in Text", table: "Intents"), systemImageName: "phone.badge.plus"
        )
        AppShortcut(
            intent: LatestMessagesIntent(),
            phrases: [
                "Latest messages on \(.applicationName)",
                "Read my messages on \(.applicationName)",
                "Messages from \(\.$recipient) on \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Latest Messages", table: "Intents"), systemImageName: "text.bubble"
        )
        AppShortcut(
            intent: RingPhoneIntent(),
            phrases: [
                "Ring my Android phone with \(.applicationName)",
                "Find my Android phone with \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Ring Android Phone", table: "Intents"), systemImageName: "bell.and.waves.left.and.right"
        )
        AppShortcut(
            intent: ConnectionIntent(),
            phrases: [
                "Is \(.applicationName) connected",
                "Connection of \(.applicationName)",
            ],
            shortTitle: LocalizedStringResource("Connection", table: "Intents"), systemImageName: "antenna.radiowaves.left.and.right"
        )
    }
}
