import Foundation

/// A link that asks for a call: `simbridge://dial?number=…`, `simbridge:call?number=…`, and `tel:` in a build that may be the default
/// calling app. Anybody can write one, so it never dials: it only leads to a question. Other links of the scheme (pairing) are none.
nonisolated enum DialLink: Equatable {
    case number(String)
    /// One of ours, for a number that no link may call.
    case refused(CallCenter.Problem)

    /// Built as the default calling app. Needs an entitlement that a personal team does not get.
    static let isCallingApp: Bool = {
        #if CALLING_APP
        true
        #else
        false
        #endif
    }()

    private static let longest = 64

    init?(_ url: URL, acceptsTel: Bool = isCallingApp) {
        guard let parts = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
        let asked: String?
        switch parts.scheme?.lowercased() {
        case "simbridge":
            // Both notations: with the two slashes the word is the host.
            let host = parts.host ?? ""
            let word = host.isEmpty ? parts.path : host
            guard ["dial", "call"].contains(word.lowercased()), host.isEmpty || parts.path.isEmpty || parts.path == "/" else { return nil }
            let numbers = (parts.queryItems ?? []).filter { $0.name == "number" }
            asked = numbers.count == 1 ? numbers[0].value : nil
        case "tel" where acceptsTel:
            // What follows a semicolon describes the number.
            asked = parts.path.split(separator: ";").first.map(String.init)
        default:
            return nil
        }
        guard let asked, asked.count <= Self.longest, !asked.unicodeScalars.contains(where: { $0.properties.generalCategory == .control }) else {
            self = .refused(.invalidNumber)
            return
        }
        if let problem = EmergencyNumbers.problem(with: BidiText.asciiDigits(asked)) {
            self = .refused(problem)
        } else {
            self = .number(AddressMatcher.cleaned(asked))
        }
    }
}

/// Phone numbers in a text that somebody wrote.
nonisolated enum NumberFinder {
    struct Found: Equatable, Hashable, Sendable, Identifiable {
        /// As it is written.
        let text: String
        /// As it is dialled.
        let number: String
        var id: String { number }
    }

    static let most = 20
    /// Longer texts are nobody's message.
    private static let longest = 20_000
    private static let digits = 7...15

    /// International, or with the zero of a national number: what the system's own search misses in some regions.
    private static let expression = try! NSRegularExpression(pattern: #"(?<![\p{L}\d+*#./:@_=&-])(?:\+|00|0)[1-9](?:[ \-.()]{0,2}\d){6,14}(?![\d*#@])"#)
    private static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.phoneNumber.rawValue)

    /// In the order of the text. A one-time code, a card and an account are no numbers to call.
    static func ranges(in text: String) -> [(range: Range<String.Index>, found: Found)] {
        guard text.utf16.count <= longest else { return [] }
        // The same length: each digit is one unit in all of these scripts.
        let ascii = BidiText.asciiDigits(text)
        let whole = NSRange(ascii.startIndex..., in: ascii)
        guard ascii.utf16.count == text.utf16.count else { return [] }
        let code = VerificationCode.find(in: text)
        var taken: [NSRange] = []
        let matches = (expression.matches(in: ascii, range: whole) + (detector?.matches(in: ascii, range: whole) ?? [])).map(\.range)
        for match in matches where !taken.contains(where: { NSIntersectionRange($0, match).length > 0 }) && isNumber(ascii, match, code) { taken.append(match) }
        return taken.sorted { $0.location < $1.location }.prefix(most).compactMap { match in
            guard let range = Range(match, in: text), let plain = Range(match, in: ascii) else { return nil }
            return (range, Found(text: String(text[range]), number: AddressMatcher.cleaned(String(ascii[plain]))))
        }
    }

    /// Each number once.
    static func numbers(in text: String) -> [Found] {
        var seen: Set<String> = []
        return ranges(in: text).map(\.found).filter { seen.insert(AddressMatcher.digits($0.number)).inserted }
    }

    private static func isNumber(_ text: String, _ match: NSRange, _ code: String?) -> Bool {
        guard let range = Range(match, in: text) else { return false }
        let found = text[range], plain = AddressMatcher.digits(String(found))
        guard digits.contains(plain.count), plain != code, EmergencyNumbers.problem(with: String(found)) == nil else { return false }
        // A part of something longer: a service code, a link, an account.
        let before = text[..<range.lowerBound].last, after = text[range.upperBound...].first
        if let before, before.isNumber || "*#+/=_@".contains(before) { return false }
        if let after, after.isNumber || "*#@_/".contains(after) { return false }
        return true
    }
}
