import Foundation
import SimBridgeProtocol

/// Whom the user does not want to hear on this iPhone (blocking.md).
nonisolated struct BlockRule: Codable, Hashable, Identifiable, Sendable {
    enum Kind: String, Codable, Sendable { case number, prefix, sender, withheld }

    var kind: Kind
    var value: String
    var calls: Bool
    var messages: Bool

    var id: String { "\(kind.rawValue):\(value)" }

    /// What both phones accept.
    var isValid: Bool {
        guard value.count <= 40 else { return false }
        let digits = AddressMatcher.digits(value)
        switch kind {
        case .number:
            return digits.count >= 3 && !EmergencyNumbers.contains(value)
        case .prefix:
            guard digits.count >= 3, value.first == "+" || value.first?.isNumber == true, BlockMatcher.plain(value) == value else { return false }
            return !["112", "911", "999", "000"].contains { $0.hasPrefix(value) } && !EmergencyNumbers.contains(value)
        case .sender:
            return (1...11).contains(value.count) && !value.allSatisfy(\.isNumber)
        case .withheld:
            return value.isEmpty
        }
    }

    /// For a number or a sender's name as it stands in a conversation or a call.
    static func of(_ address: String, calls: Bool, messages: Bool) -> BlockRule {
        if address.isEmpty { return BlockRule(kind: .withheld, value: "", calls: true, messages: false) }
        if address.contains(where: \.isLetter) { return BlockRule(kind: .sender, value: String(address.trimmingCharacters(in: .whitespaces).prefix(11)), calls: false, messages: messages) }
        return BlockRule(kind: .number, value: BlockMatcher.plain(AddressMatcher.cleaned(address)), calls: calls, messages: messages)
    }
}

nonisolated enum BlockMatcher {
    /// Only the digits and a leading plus count.
    static func plain(_ number: String) -> String {
        let ascii = BidiText.asciiDigits(number).trimmingCharacters(in: .whitespaces)
        return (ascii.hasPrefix("+") ? "+" : "") + ascii.filter { $0.isASCII && $0.isNumber }
    }

    private static func international(_ plain: String) -> String { plain.hasPrefix("00") ? "+" + plain.dropFirst(2) : plain }

    static func matches(_ rule: BlockRule, _ address: String) -> Bool {
        let isName = address.contains(where: \.isLetter)
        switch rule.kind {
        case .withheld:
            return address.isEmpty
        case .sender:
            return isName && address.trimmingCharacters(in: .whitespaces).lowercased() == rule.value.lowercased()
        case .number:
            guard !isName, !address.isEmpty else { return false }
            let a = plain(address), b = plain(rule.value)
            if a == b { return !a.isEmpty }
            let first = AddressMatcher.digits(a), second = AddressMatcher.digits(b)
            return first.count >= 9 && second.count >= 9 && first.suffix(9) == second.suffix(9)
        case .prefix:
            guard !isName, !address.isEmpty else { return false }
            let number = plain(address)
            return number.hasPrefix(rule.value) || international(number).hasPrefix(international(rule.value))
        }
    }

    static func call(from number: String, _ rules: [BlockRule]) -> BlockRule? {
        guard !EmergencyNumbers.contains(number) else { return nil }
        return rules.first { $0.calls && matches($0, number) }
    }

    static func message(from address: String, _ rules: [BlockRule]) -> BlockRule? {
        guard !address.isEmpty, !EmergencyNumbers.contains(address) else { return nil }
        // A rule for exactly this one counts more than one for many.
        return rules.filter { $0.messages && matches($0, address) }.min { ($0.kind == .prefix ? 1 : 0) < ($1.kind == .prefix ? 1 : 0) }
    }
}

nonisolated extension BlockRule {
    /// Nil for a kind that this version does not know.
    init?(_ rule: SBBlockRule) {
        let kind: Kind
        switch rule.kind {
        case .number: kind = .number
        case .prefix: kind = .prefix
        case .sender: kind = .sender
        case .withheld: kind = .withheld
        default: return nil
        }
        self.init(kind: kind, value: String(rule.value.prefix(40)), calls: rule.calls, messages: rule.messages)
    }

    var message: SBBlockRule {
        var rule = SBBlockRule()
        rule.kind = switch kind {
        case .number: .number
        case .prefix: .prefix
        case .sender: .sender
        case .withheld: .withheld
        }
        rule.value = value
        rule.calls = calls
        rule.messages = messages
        return rule
    }
}
