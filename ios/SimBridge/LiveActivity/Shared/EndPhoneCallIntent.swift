import AppIntents

/// The End button of a call that only the Android phone handles. iOS runs it in the app's process, also when the button is in the
/// Dynamic Island.
struct EndPhoneCallIntent: LiveActivityIntent {
    static let title = LocalizedStringResource("End Call on the Android Phone", table: "Glance")
    static let isDiscoverable = false
    /// Like answering a notification: not for somebody who found the iPhone.
    static let authenticationPolicy = IntentAuthenticationPolicy.requiresAuthentication

    @Parameter(title: LocalizedStringResource("Call", table: "Glance"))
    var callID: String

    init() {}
    init(callID: String) { self.callID = callID }

    @MainActor func perform() async throws -> some IntentResult {
        await PhoneCallControl.end(callID)
        return .result()
    }
}

/// Filled in by the app. In the extension nothing runs it.
enum PhoneCallControl {
    static var end: (String) async -> Void = { _ in }
}
