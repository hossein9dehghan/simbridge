import Foundation

/// Whose name belongs to a number (sync.md): by the exact normalized number, otherwise by the last 9 digits when exactly one
/// contact has them. Fewer than 7 digits match exactly only. A sender that is a word is nobody's number.
nonisolated struct ContactMatcher: Sendable {
    private static let shortest = 7
    private static let compared = 9

    /// With several, the smallest lookup key.
    private var exact: [String: String] = [:]
    /// Nil value: several contacts.
    private var tails: [String: String?] = [:]

    init(_ contacts: [ContactSnapshot] = []) {
        for contact in contacts {
            for number in contact.numbers where !number.normalized.isEmpty {
                let normalized = Self.plain(number.normalized)
                exact[normalized] = min(exact[normalized] ?? contact.lookupKey, contact.lookupKey)
                let tail = Self.tail(normalized)
                if let known = tails[tail], known != contact.lookupKey { tails[tail] = .some(nil) } else { tails[tail] = contact.lookupKey }
            }
        }
    }

    /// The lookup key.
    func find(_ address: String) -> String? {
        guard !address.contains(where: \.isLetter) else { return nil }
        let wanted = Self.plain(address)
        let digits = wanted.drop { $0 == "+" }
        guard !digits.isEmpty else { return nil }
        if let found = exact[wanted] { return found }
        guard digits.count >= Self.shortest else { return nil }
        return tails[Self.tail(wanted)] ?? nil
    }

    static func tail(_ normalized: String) -> String { String(normalized.drop { $0 == "+" }.suffix(compared)) }

    /// ASCII digits, and a plus only in front. Empty for codes and addresses that are not numbers.
    static func plain(_ address: String) -> String {
        var result = ""
        for character in BidiText.asciiDigits(address) {
            if character.isASCII, character.isNumber { result.append(character) } else if character == "+" || character == "＋", result.isEmpty { result = "+" }
        }
        return result
    }
}

/// Which contacts of the two phones are one person.
nonisolated enum ContactMerger {
    /// The iPhone's contact and the Android's, one of each at most: a chain over a number that a family shares would make one
    /// person of all of them. The pair with the most numbers in common wins, then the one with the same name.
    static func pairs(_ iPhone: [BookContact], _ android: [ContactSnapshot]) -> [String: String] {
        var exact: [String: Set<Int>] = [:], tails: [String: Set<Int>] = [:]
        for (index, contact) in android.enumerated() {
            for number in contact.numbers where !number.normalized.isEmpty {
                let plain = ContactMatcher.plain(number.normalized)
                exact[plain, default: []].insert(index)
                tails[ContactMatcher.tail(plain), default: []].insert(index)
            }
        }
        struct Candidate { let book: Int, android: Int, score: Int }
        var candidates: [Candidate] = []
        for (index, contact) in iPhone.enumerated() {
            var shared: [Int: Int] = [:]
            for number in contact.numbers {
                let plain = number.normalized, digits = plain.drop { $0 == "+" }
                guard !digits.isEmpty else { continue }
                if let same = exact[plain] {
                    for other in same { shared[other, default: 0] += 1 }
                } else if digits.count >= 7, let same = tails[ContactMatcher.tail(plain)], same.count == 1, let other = same.first {
                    shared[other, default: 0] += 1
                }
            }
            for (other, count) in shared {
                let isSameName = sharesName(contact.name, android[other].name)
                // Two people behind one shared number (a home, a company): each has a number of his own.
                if !isSameName, count < contact.numbers.count, count < android[other].numbers.count { continue }
                candidates.append(Candidate(book: index, android: other, score: count * 2 + (isSameName ? 1 : 0)))
            }
        }
        candidates.sort {
            if $0.score != $1.score { return $0.score > $1.score }
            return (android[$0.android].lookupKey, iPhone[$0.book].id) < (android[$1.android].lookupKey, iPhone[$1.book].id)
        }
        var result: [String: String] = [:], taken: Set<Int> = []
        for candidate in candidates where result[iPhone[candidate.book].id] == nil && !taken.contains(candidate.android) {
            result[iPhone[candidate.book].id] = android[candidate.android].lookupKey
            taken.insert(candidate.android)
        }
        return result
    }

    private static func sharesName(_ a: String, _ b: String) -> Bool {
        func words(_ name: String) -> Set<String> { Set(SearchText.folded(name).split { !$0.isLetter && !$0.isNumber }.map(String.init)) }
        return !words(a).isDisjoint(with: words(b))
    }

    static func person(_ book: BookContact?, _ android: ContactSnapshot?, hasAndroidPhoto: Bool) -> Contact {
        var phones: [PhoneNumber] = []
        func add(_ numbers: [ContactNumber]) {
            for number in numbers {
                let plain = ContactMatcher.plain(number.normalized.isEmpty ? number.number : number.normalized)
                let isKnown = phones.contains {
                    $0.plain == plain || AddressMatcher.same($0.plain, plain)
                        || (plain.count >= 10 && $0.plain.count >= 10 && ContactMatcher.tail($0.plain) == ContactMatcher.tail(plain))
                }
                if !isKnown { phones.append(PhoneNumber(label: PhoneLabel(number.kind ?? number.label), number: number.number, plain: plain)) }
            }
        }
        add(book?.numbers ?? [])
        add(android?.numbers ?? [])
        var contact = Contact(
            id: android?.lookupKey ?? Contact.bookPrefix + (book?.id ?? ""), name: book?.name ?? android?.name ?? "", phones: phones
        )
        if let book, let android, SearchText.folded(book.name) != SearchText.folded(android.name) { contact.otherName = android.name }
        contact.bookID = book?.id
        contact.androidKey = android?.lookupKey
        contact.android = android
        if let book, book.hasPhoto { contact.photoKey = Contact.bookPrefix + book.id } else if hasAndroidPhoto { contact.photoKey = android?.lookupKey }
        return contact
    }
}

/// The people of both phones in memory, one row for each. Names are needed everywhere, pictures only where they are drawn (`PhotoCache`).
final class ContactDirectory {
    private(set) var contacts: [Contact] = []
    /// The Android phone tells favourites and lets contacts be edited.
    private(set) var hasExtras = false
    /// The Android phone's are read.
    private(set) var isLoaded = false
    private var byKey: [String: Contact] = [:]
    private var matcher = ContactMatcher()

    private var android: [ContactSnapshot] = []
    private var androidPhotos: Set<String> = []
    private var book: [BookContact] = []

    func load(_ snapshots: [ContactSnapshot], photos: Set<String>) {
        android = snapshots
        hasExtras = snapshots.contains { $0.isStarred || !$0.version.isEmpty }
        androidPhotos = photos
        isLoaded = true
        merge()
    }

    /// The iPhone's. True if something changed.
    @discardableResult
    func load(book new: [BookContact]) -> Bool {
        guard new != book else { return false }
        book = new
        merge()
        return true
    }

    private func merge() {
        let pairs = ContactMerger.pairs(book, android)
        let byLookup = Dictionary(android.map { ($0.lookupKey, $0) }, uniquingKeysWith: { first, _ in first })
        let paired = Set(pairs.values)
        var all = book.map { contact in
            let other = pairs[contact.id].flatMap { byLookup[$0] }
            return ContactMerger.person(contact, other, hasAndroidPhoto: other.map { androidPhotos.contains($0.lookupKey) } ?? false)
        }
        all += android.filter { !paired.contains($0.lookupKey) }.map { ContactMerger.person(nil, $0, hasAndroidPhoto: androidPhotos.contains($0.lookupKey)) }
        contacts = all.sorted(by: Contact.order)
        byKey = [:]
        for contact in contacts {
            byKey[contact.id] = contact
            // Whatever the person is known as, also after the other phone's contact came or went.
            if let bookID = contact.bookID { byKey[Contact.bookPrefix + bookID] = contact }
        }
        // With several exact matches the iPhone's contact wins: the smaller key.
        matcher = ContactMatcher(contacts.map { contact in
            ContactSnapshot(
                lookupKey: (contact.bookID == nil ? "1" : "0") + contact.id, name: contact.name,
                numbers: contact.phones.map { ContactNumber(number: $0.number, normalized: $0.plain, label: "") }
            )
        })
    }

    func contact(_ id: Contact.ID) -> Contact? { byKey[id] }
    func contact(androidKey key: String) -> Contact? { contacts.first { $0.androidKey == key } }
    func contact(forNumber number: String) -> Contact? { matcher.find(number).flatMap { byKey[String($0.dropFirst())] } }
}
