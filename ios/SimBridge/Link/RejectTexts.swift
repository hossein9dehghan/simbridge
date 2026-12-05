import Foundation

/// What the user may send to a caller instead of answering. The user's own words, or these.
nonisolated enum RejectTexts {
    static let key = "rejectTexts"
    static let maximum = 6
    /// One SMS in any script.
    static let longest = 300

    static var defaults: [String] {
        [String(localized: "Can’t talk now. I’ll call you back."), String(localized: "I’m on my way."), String(localized: "Can I call you later?")]
    }

    static func load(_ defaults: UserDefaults) -> [String] {
        guard let saved = defaults.stringArray(forKey: key) else { return Self.defaults }
        return saved.filter { !$0.isEmpty }
    }

    static func save(_ texts: [String], _ defaults: UserDefaults) {
        let clean = texts.map { String($0.trimmingCharacters(in: .whitespacesAndNewlines).prefix(longest)) }.filter { !$0.isEmpty }
        defaults.set(Array(clean.prefix(maximum)), forKey: key)
    }

    /// calls.md: a number of at least seven digits, not withheld, not a name, not an emergency number.
    static func canSend(to number: String) -> Bool {
        AddressMatcher.canReply(to: number) && AddressMatcher.digits(number).count >= 7 && !EmergencyNumbers.contains(number)
    }
}
