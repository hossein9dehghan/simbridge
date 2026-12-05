import AppIntents
import Foundation

/// Asks before it switches on: no calls and messages reach the second line then.
struct AirplaneModeIntent: AppIntent {
    static let title = LocalizedStringResource("Set Airplane Mode of Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Switches the mobile network of your Android phone off or on. This iPhone stays connected to it.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Airplane Mode", table: "Intents"))
    var isOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn airplane mode of the Android phone \(\.$isOn)", table: "Intents")
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        let line = try SecondLine.required()
        if isOn {
            try await requestConfirmation(
                actionName: .turnOn, dialog: IntentDialog(LocalizedStringResource("Switch airplane mode on? No calls and messages come until it is off.", table: "Intents"))
            )
        }
        try await line.change(.airplaneMode, isOn ? 1 : 0)
        return .result(dialog: isOn
            ? IntentDialog(LocalizedStringResource("Airplane mode is on.", table: "Intents"))
            : IntentDialog(LocalizedStringResource("Airplane mode is off.", table: "Intents")))
    }
}

struct MobileDataIntent: AppIntent {
    static let title = LocalizedStringResource("Set Mobile Data of Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Switches the mobile data of your Android phone on or off.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Mobile Data", table: "Intents"))
    var isOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn mobile data of the Android phone \(\.$isOn)", table: "Intents")
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        try await SecondLine.required().change(.mobileData, isOn ? 1 : 0)
        return .result(dialog: isOn
            ? IntentDialog(LocalizedStringResource("Mobile data is on.", table: "Intents"))
            : IntentDialog(LocalizedStringResource("Mobile data is off.", table: "Intents")))
    }
}

struct DoNotDisturbIntent: AppIntent {
    static let title = LocalizedStringResource("Set Do Not Disturb of Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Switches Do Not Disturb of your Android phone on or off.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Do Not Disturb", table: "Intents"))
    var isOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn Do Not Disturb of the Android phone \(\.$isOn)", table: "Intents")
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        try await SecondLine.required().change(.doNotDisturb, isOn ? 1 : 0)
        return .result(dialog: isOn
            ? IntentDialog(LocalizedStringResource("Do Not Disturb is on.", table: "Intents"))
            : IntentDialog(LocalizedStringResource("Do Not Disturb is off.", table: "Intents")))
    }
}

struct FlashlightIntent: AppIntent {
    static let title = LocalizedStringResource("Set Flashlight of Android Phone", table: "Intents")
    static let description = IntentDescription(LocalizedStringResource("Switches the flashlight of your Android phone on or off.", table: "Intents"))
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication
    static let supportedModes: IntentModes = .background

    @Parameter(title: LocalizedStringResource("Flashlight", table: "Intents"))
    var isOn: Bool

    static var parameterSummary: some ParameterSummary {
        Summary("Turn the flashlight of the Android phone \(\.$isOn)", table: "Intents")
    }

    init() {}

    @MainActor func perform() async throws -> some IntentResult & ProvidesDialog {
        try await SecondLine.required().change(.flashlight, isOn ? 1 : 0)
        return .result(dialog: isOn
            ? IntentDialog(LocalizedStringResource("The flashlight is on.", table: "Intents"))
            : IntentDialog(LocalizedStringResource("The flashlight is off.", table: "Intents")))
    }
}
