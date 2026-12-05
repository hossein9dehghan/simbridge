import Foundation

/// Which SIM the user wants for a person (N-13). Kept by the numbers, so that it survives a merge or another name, and by the phone's id of the SIM,
/// so that a SIM that is not in the phone any more counts for nothing. Goes with the pairing.
final class SimChoices {
    private static let key = "simChoices"
    private var choices: [String: Int] = [:]
    private var isLoaded = false
    private let store: () async -> MessageStore?

    init(store: @escaping () async -> MessageStore?) { self.store = store }

    func load() async {
        guard let store = await store() else { return }
        let saved = (try? await store.value(Self.key)).flatMap { $0 }.flatMap { try? JSONDecoder().decode([String: Int].self, from: $0) } ?? [:]
        // What was chosen meanwhile is newer.
        choices = isLoaded ? saved : saved.merging(choices) { $1 }
        isLoaded = true
    }

    /// Nil: no wish.
    func subscription(for address: String) -> Int? { Self.key(address).flatMap { choices[$0] } }

    func set(_ subscription: Int?, for addresses: [String]) {
        for key in addresses.compactMap(Self.key) { choices[key] = subscription }
        Task {
            guard let store = await store(), let data = try? JSONEncoder().encode(choices) else { return }
            try? await store.setValue(data, Self.key)
        }
    }

    /// The last 9 digits; short numbers as they are. Nil for words and codes.
    private static func key(_ address: String) -> String? {
        guard !address.contains(where: { $0.isLetter || $0 == "*" || $0 == "#" }) else { return nil }
        let plain = ContactMatcher.plain(address)
        guard plain.contains(where: \.isNumber) else { return nil }
        return plain.filter(\.isNumber).count < 7 ? plain : ContactMatcher.tail(plain)
    }
}
