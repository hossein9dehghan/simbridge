import Contacts
import Foundation

/// What iOS lets this app see of the iPhone's contacts.
nonisolated enum BookAccess: Sendable, Equatable {
    case notAsked, denied
    /// Only those that the user chose.
    case limited
    case full

    var isReadable: Bool { self == .limited || self == .full }
}

/// A contact of this iPhone. Only what is shown; nothing of it leaves the iPhone.
nonisolated struct BookContact: Sendable, Equatable {
    var id: String
    var name: String
    var numbers: [ContactNumber]
    var hasPhoto = false
}

/// What a user types for a new contact.
nonisolated struct NewContact: Codable, Sendable, Equatable {
    var givenName = ""
    var familyName = ""
    var numbers: [ContactNumber] = []

    /// In the order of the language of the name.
    var displayName: String {
        var components = PersonNameComponents()
        components.givenName = givenName
        components.familyName = familyName
        return PersonNameComponentsFormatter.localizedString(from: components, style: .default).trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

/// The iPhone's contacts. `SystemContactBook` is the real one; tests use a fake.
nonisolated protocol ContactBook: Sendable {
    func access() -> BookAccess
    /// Shows iOS's question, the first time.
    func request() async -> BookAccess
    func all() async throws -> [BookContact]
    func photo(_ id: String) async -> Data?
    func add(_ contact: NewContact) async throws
    func add(_ numbers: [ContactNumber], to id: String) async throws
    /// Something changed, here or in another app.
    var changes: AsyncStream<Void> { get }
}

/// For tests, and for the sample mode.
nonisolated struct NoContactBook: ContactBook {
    var state = BookAccess.notAsked
    func access() -> BookAccess { state }
    func request() async -> BookAccess { .denied }
    func all() async throws -> [BookContact] { [] }
    func photo(_ id: String) async -> Data? { nil }
    func add(_ contact: NewContact) async throws {}
    func add(_ numbers: [ContactNumber], to id: String) async throws {}
    var changes: AsyncStream<Void> { AsyncStream { $0.finish() } }
}

nonisolated final class SystemContactBook: ContactBook {
    // Documented as safe to use from any thread.
    private nonisolated(unsafe) let store = CNContactStore()

    func access() -> BookAccess {
        switch CNContactStore.authorizationStatus(for: .contacts) {
        case .authorized: .full
        case .limited: .limited
        case .notDetermined: .notAsked
        default: .denied
        }
    }

    func request() async -> BookAccess {
        _ = try? await store.requestAccess(for: .contacts)
        return access()
    }

    var changes: AsyncStream<Void> {
        AsyncStream { continuation in
            let task = Task {
                for await _ in NotificationCenter.default.notifications(named: .CNContactStoreDidChange).map({ _ in () }) { continuation.yield() }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    @concurrent func all() async throws -> [BookContact] {
        let keys: [any CNKeyDescriptor] = [
            CNContactFormatter.descriptorForRequiredKeys(for: .fullName), CNContactOrganizationNameKey as any CNKeyDescriptor,
            CNContactPhoneNumbersKey as any CNKeyDescriptor, CNContactImageDataAvailableKey as any CNKeyDescriptor,
        ]
        let request = CNContactFetchRequest(keysToFetch: keys)
        request.unifyResults = true
        var found: [BookContact] = []
        try store.enumerateContacts(with: request) { contact, _ in
            let numbers = contact.phoneNumbers.compactMap { labeled -> ContactNumber? in
                let number = labeled.value.stringValue
                guard !AddressMatcher.digits(number).isEmpty else { return nil }
                return ContactNumber(number: number, normalized: ContactMatcher.plain(number), label: Self.label(labeled.label))
            }
            // Without a number there is nothing to call or to text.
            guard !numbers.isEmpty else { return }
            let name = CNContactFormatter.string(from: contact, style: .fullName) ?? contact.organizationName
            found.append(BookContact(id: contact.identifier, name: name.isEmpty ? numbers[0].number : name, numbers: numbers, hasPhoto: contact.imageDataAvailable))
        }
        return found
    }

    @concurrent func photo(_ id: String) async -> Data? {
        try? store.unifiedContact(withIdentifier: id, keysToFetch: [CNContactThumbnailImageDataKey as any CNKeyDescriptor]).thumbnailImageData
    }

    @concurrent func add(_ contact: NewContact) async throws {
        let new = CNMutableContact()
        new.givenName = contact.givenName
        new.familyName = contact.familyName
        new.phoneNumbers = contact.numbers.map { CNLabeledValue(label: Self.cnLabel($0.label), value: CNPhoneNumber(stringValue: $0.number)) }
        let request = CNSaveRequest()
        request.add(new, toContainerWithIdentifier: nil)
        try store.execute(request)
    }

    @concurrent func add(_ numbers: [ContactNumber], to id: String) async throws {
        let contact = try store.unifiedContact(withIdentifier: id, keysToFetch: [CNContactPhoneNumbersKey as any CNKeyDescriptor])
        guard let copy = contact.mutableCopy() as? CNMutableContact else { throw CNError(.dataAccessError) }
        copy.phoneNumbers += numbers
            .filter { number in !contact.phoneNumbers.contains { AddressMatcher.same($0.value.stringValue, number.number) } }
            .map { CNLabeledValue(label: Self.cnLabel($0.label), value: CNPhoneNumber(stringValue: $0.number)) }
        let request = CNSaveRequest()
        request.update(copy)
        try store.execute(request)
    }

    /// The protocol's words for the common ones, otherwise the iPhone's.
    private static func label(_ label: String?) -> String {
        switch label {
        case CNLabelPhoneNumberMobile, CNLabelPhoneNumberiPhone: "mobile"
        case CNLabelHome: "home"
        case CNLabelWork: "work"
        case CNLabelPhoneNumberMain: "main"
        case CNLabelOther: "other"
        case nil: ""
        case let label?: CNLabeledValue<CNPhoneNumber>.localizedString(forLabel: label)
        }
    }

    private static func cnLabel(_ label: String) -> String {
        switch label {
        case "mobile", "": CNLabelPhoneNumberMobile
        case "home": CNLabelHome
        case "work": CNLabelWork
        case "main": CNLabelPhoneNumberMain
        case "other": CNLabelOther
        default: label
        }
    }
}
