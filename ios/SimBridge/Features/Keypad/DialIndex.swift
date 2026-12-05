import Foundation

/// Finds contacts while a number is typed: by a part of their number, or by a name spelled with the letters on the keys.
nonisolated struct DialIndex: Sendable {
    struct Match: Identifiable, Hashable, Sendable {
        let contact: Contact
        let phone: PhoneNumber
        /// Every digit is there.
        let isComplete: Bool
        var id: String { contact.id + phone.number }
    }

    private struct Entry: Sendable {
        let contact: Contact
        let numbers: [(phone: PhoneNumber, digits: String)]
        let words: [String]
    }

    static let limit = 50
    private static let shortest = 2
    private let entries: [Entry]

    init(_ contacts: [Contact]) {
        entries = contacts.map { contact in
            Entry(
                contact: contact, numbers: contact.phones.map { ($0, AddressMatcher.digits($0.number)) },
                words: [contact.name, contact.otherName ?? ""].joined(separator: " ").split(whereSeparator: { !$0.isLetter && !$0.isNumber }).map { Self.keys(String($0)) }
            )
        }
    }

    /// Best first: the whole number, its beginning, a name, a part of the number.
    func matches(_ typed: String) -> [Match] {
        guard !typed.contains(where: { "*#,;".contains($0) }) else { return [] }
        let digits = AddressMatcher.digits(typed)
        guard digits.count >= Self.shortest else { return [] }
        // The trunk zero is not in an international number.
        let local = String(digits.drop { $0 == "0" })
        let isName = !typed.hasPrefix("+") && !digits.contains("0") && !digits.contains("1")
        var ranked: [(rank: Int, match: Match)] = []
        for entry in entries {
            var isListed = false
            for (phone, number) in entry.numbers {
                let isComplete = AddressMatcher.same(phone.number, typed)
                let rank: Int? = if isComplete { 0 }
                    else if number.hasPrefix(digits) || number.hasPrefix("0" + digits) { 1 }
                    else if local.count >= 3, number.contains(local) { 3 }
                    else { nil }
                guard let rank else { continue }
                isListed = true
                ranked.append((rank, Match(contact: entry.contact, phone: phone, isComplete: isComplete)))
            }
            if !isListed, isName, let first = entry.numbers.first, entry.words.contains(where: { $0.hasPrefix(digits) }) {
                ranked.append((2, Match(contact: entry.contact, phone: first.phone, isComplete: false)))
            }
        }
        return ranked.enumerated().sorted { ($0.element.rank, $0.offset) < ($1.element.rank, $1.offset) }.prefix(Self.limit).map(\.element.match)
    }

    private static let letters: [Character: Character] = {
        var map: [Character: Character] = [:]
        for (digit, group) in [("2", "abc"), ("3", "def"), ("4", "ghi"), ("5", "jkl"), ("6", "mno"), ("7", "pqrs"), ("8", "tuv"), ("9", "wxyz")] {
            for letter in group { map[letter] = Character(digit) }
        }
        return map
    }()

    /// "Zoë" is 963. Letters that are not on the keys end the word.
    static func keys(_ word: String) -> String {
        var result = ""
        for character in word.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: nil) {
            guard let key = letters[character] else { break }
            result.append(key)
        }
        return result
    }
}

/// Light grouping while typing; the Android phone formats the real number.
nonisolated enum TypedNumber {
    static func grouped(_ number: String) -> String {
        guard !number.contains("*"), !number.contains("#"), !number.contains(",") else { return number }
        if number.hasPrefix("+") { return number }
        let digits = Array(number)
        // Numbers with a trunk zero read as 0912 555 0132.
        let head = number.hasPrefix("0") ? 4 : 3
        switch digits.count {
        case ...head: return number
        case ...(head + 4): return String(digits[..<head]) + " " + String(digits[head...])
        default: return String(digits[..<head]) + " " + String(digits[head..<(head + 3)]) + " " + String(digits[(head + 3)...])
        }
    }

    /// What may be typed or pasted, in ASCII digits.
    static func accepted(_ text: String) -> String {
        BidiText.asciiDigits(text).filter { $0.isASCII && ($0.isNumber || "+*#".contains($0)) }
    }
}
