import Foundation

/// Compares SMS addresses: phone numbers in different notations, short codes and sender names.
nonisolated enum AddressMatcher {
    /// What is sent to the phone: ASCII digits, no invisible characters, only what Android accepts.
    static func cleaned(_ address: String) -> String {
        let ascii = BidiText.asciiDigits(address)
        guard !ascii.contains(where: \.isLetter) else { return ascii.trimmingCharacters(in: .whitespacesAndNewlines) }
        return ascii.filter { $0.isASCII && ($0.isNumber || "+*#(). -".contains($0)) }.trimmingCharacters(in: .whitespaces)
    }

    static func digits(_ text: String) -> String {
        BidiText.asciiDigits(text).filter { $0.isASCII && $0.isNumber }
    }

    /// Sender names such as "MyBank" cannot be answered, and neither can a text without digits.
    static func canReply(to address: String) -> Bool {
        !address.contains(where: \.isLetter) && !digits(address).isEmpty
    }

    /// Equal for addresses that may be the same; narrows the search before `same`.
    static func key(_ address: String) -> String {
        if address.contains(where: \.isLetter) || digits(address).isEmpty {
            return "n:" + address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        }
        return "d:" + String(digits(address).suffix(6))
    }

    /// "+98 912 555 0132", "0098 912…" and "0912 555 0132" are the same; two international numbers are
    /// only the same when every digit is.
    static func same(_ a: String, _ b: String) -> Bool {
        guard key(a) == key(b) else { return false }
        if key(a).hasPrefix("n:") { return true }
        let first = Number(a), second = Number(b)
        if first.digits == second.digits { return first.isInternational == second.isInternational || first.digits.count >= 7 }
        guard first.isInternational != second.isInternational else { return false }
        let (international, national) = first.isInternational ? (first.digits, second.digits) : (second.digits, first.digits)
        // At least a subscriber number, and a country code of one to three digits before it (the trunk zero is gone).
        return national.count >= 7 && international.hasSuffix(national) && (1...4).contains(international.count - national.count)
    }

    static func isInternational(_ address: String) -> Bool { key(address).hasPrefix("d:") && Number(address).isInternational }

    private struct Number {
        let digits: String
        let isInternational: Bool

        init(_ address: String) {
            let trimmed = AddressMatcher.cleaned(address)
            let all = AddressMatcher.digits(trimmed)
            if trimmed.hasPrefix("+") {
                (digits, isInternational) = (all, true)
            } else if all.hasPrefix("00") {
                (digits, isInternational) = (String(all.dropFirst(2)), true)
            } else {
                (digits, isInternational) = (all.hasPrefix("0") ? String(all.dropFirst()) : all, false)
            }
        }
    }
}
