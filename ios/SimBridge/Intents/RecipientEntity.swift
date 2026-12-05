import AppIntents
import Foundation

/// Somebody to text or call. The id is the number as the phone understands it; it stays in the user's own shortcuts.
nonisolated struct RecipientEntity: AppEntity, Equatable {
    static let typeDisplayRepresentation = TypeDisplayRepresentation(name: LocalizedStringResource("Person", table: "Intents"))
    static let defaultQuery = RecipientQuery()

    var id: String
    /// Nil for a number that nobody is known by.
    var name: String?

    /// For sentences: a number keeps its direction inside Persian text.
    var spoken: String { name ?? BidiText.isolatedLTR(id) }

    var displayRepresentation: DisplayRepresentation {
        guard let name else { return DisplayRepresentation(title: Self.verbatim(BidiText.isolatedLTR(id))) }
        return DisplayRepresentation(title: Self.verbatim(name), subtitle: Self.verbatim(BidiText.isolatedLTR(id)))
    }

    /// A name is not a key to translate.
    private static func verbatim(_ text: String) -> LocalizedStringResource { LocalizedStringResource(stringLiteral: text) }
}

nonisolated struct RecipientQuery: EntityStringQuery {
    @MainActor func entities(for identifiers: [String]) async throws -> [RecipientEntity] {
        let line = try SecondLine.required()
        await line.waitUntilLoaded()
        return identifiers.filter { AddressMatcher.canReply(to: $0) }.map { line.recipient($0) }
    }

    @MainActor func entities(matching string: String) async throws -> [RecipientEntity] {
        let line = try SecondLine.required()
        await line.waitUntilLoaded()
        return line.recipients(matching: string)
    }

    @MainActor func suggestedEntities() async throws -> [RecipientEntity] {
        let line = try SecondLine.required()
        await line.waitUntilLoaded()
        return line.suggested()
    }
}

nonisolated enum SimChoice: String, AppEnum {
    case one, two

    static let typeDisplayRepresentation = TypeDisplayRepresentation(name: LocalizedStringResource("SIM", table: "Intents"))
    static let caseDisplayRepresentations: [SimChoice: DisplayRepresentation] = [
        .one: DisplayRepresentation(title: LocalizedStringResource("SIM 1", table: "Intents")),
        .two: DisplayRepresentation(title: LocalizedStringResource("SIM 2", table: "Intents")),
    ]

    var slot: SimSlot { self == .one ? .one : .two }
}
