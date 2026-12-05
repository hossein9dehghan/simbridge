import Foundation

/// A one-time code in an incoming text (P5-05, N-09), in ASCII digits. Better none than a wrong one: an amount, a card, a phone number and a
/// date are not codes, and without a word that says so nothing is.
nonisolated enum VerificationCode {
    private static let words = [
        "code", "codes", "otp", "passcode", "password", "pin", "verification", "verify", "2fa", "token", "security",
        "کد", "رمز", "گذرواژه", "پویا", "تایید", "توکن",
        // The neighbours' languages, where the same texts come from.
        "رقم التحقق", "الرمز", "kod", "código", "codigo", "codice", "подтверждения", "код",
    ]
    /// After "code", these are something else.
    private static let others = ["postal code", "zip code", "area code", "promo code", "discount code", "country code", "کد ملی", "کد پستی", "کد تخفیف", "کد اشتراک", "کد رهگیری", "کد پیگیری", "کد قرارداد", "کد مشتری"]
    private static let money = ["ریال", "تومان", "تومن", "irr", "rial", "usd", "eur", "dollars", "euros", "$", "€", "£"]

    static func find(in text: String) -> String? {
        var folded = SearchText.folded(text)
        for other in others { folded = folded.replacingOccurrences(of: SearchText.folded(other), with: String(repeating: " ", count: 1)) }
        let wordPositions = words.flatMap { positions(of: SearchText.folded($0), in: folded) }
        guard !wordPositions.isEmpty else { return nil }
        var best: (distance: Int, code: String)?
        for candidate in candidates(folded) {
            let start = folded.distance(from: folded.startIndex, to: candidate.range.lowerBound)
            guard let nearest = wordPositions.map({ word in
                // "Your code: 1234" reads better than "1234 is your code", and both are common.
                word.upperBound <= start ? start - word.upperBound : word.lowerBound - start + 8
            }).min() else { continue }
            if best.map({ nearest < $0.distance }) ?? true { best = (nearest, candidate.code) }
        }
        // Far from the word it is something else.
        return best.flatMap { $0.distance <= 90 ? $0.code : nil }
    }

    /// Runs of 4 to 8 digits, or two groups of three or four ("123-456"), not part of something longer.
    private static let expression = try! NSRegularExpression(
        pattern: #"(?<![\d+*])(?<!\d[.,٬/:\- ])(?:\d{3,4}[\- ]\d{3,4}|\d{4,8})(?![\d/:*])(?![.,٬\-]\d)(?! \d)"#
    )

    private static func candidates(_ text: String) -> [(range: Range<String.Index>, code: String)] {
        Self.expression.matches(in: text, range: NSRange(text.startIndex..., in: text)).compactMap { match in
            guard let range = Range(match.range, in: text) else { return nil }
            let code = text[range].filter(\.isNumber)
            let after = text[range.upperBound...].prefix(12).drop { $0.isWhitespace }
            let before = text[..<range.lowerBound].suffix(2).filter { !$0.isWhitespace }
            guard !money.contains(where: { after.hasPrefix($0) || before.hasSuffix($0) }) else { return nil }
            // "x1234" or "**1234" are the end of a card.
            guard !before.hasSuffix("x"), !before.hasSuffix("*"), !before.hasSuffix("•") else { return nil }
            return (range, code)
        }
    }

    /// Whole words only: "code" is not in "barcode".
    private static func positions(of word: String, in text: String) -> [Range<Int>] {
        var found: [Range<Int>] = []
        var search = text.startIndex
        while let range = text.range(of: word, range: search..<text.endIndex) {
            search = range.upperBound
            if range.lowerBound > text.startIndex, text[text.index(before: range.lowerBound)].isLetter { continue }
            // Persian endings are written on: "کدتان", "رمزِ". Latin words end.
            if range.upperBound < text.endIndex, text[range.upperBound].isLetter, word.allSatisfy(\.isASCII) { continue }
            let start = text.distance(from: text.startIndex, to: range.lowerBound)
            found.append(start..<(start + word.count))
        }
        return found
    }
}
