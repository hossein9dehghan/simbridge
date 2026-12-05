import SwiftUI

nonisolated enum WritingScript {
    case latin, persian

    /// Script of the first strong character (Arabic-script letters count as Persian).
    static func detect(in text: String) -> WritingScript? {
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x0600...0x06FF, 0x0750...0x077F, 0x08A0...0x08FF, 0xFB50...0xFDFF, 0xFE70...0xFEFF:
                return .persian
            case 0x41...0x5A, 0x61...0x7A, 0xC0...0x24F, 0x370...0x3FF, 0x400...0x4FF:
                return .latin
            default:
                continue
            }
        }
        return nil
    }

    static func forLocale(_ locale: Locale) -> WritingScript {
        switch locale.language.languageCode?.identifier {
        case "fa", "ar", "ur", "ps", "ckb": .persian
        default: .latin
        }
    }
}

/// Helpers for right-to-left text: phone numbers stay left-to-right inside Persian
/// sentences, digits follow the app language, and message bodies align by their own script.
nonisolated enum BidiText {
    static let leftToRightIsolate = "\u{2066}"
    static let popIsolate = "\u{2069}"

    /// Wraps `text` so a right-to-left paragraph cannot reorder it ("+98 912" must not become "912 98+").
    static func isolatedLTR(_ text: String) -> String {
        leftToRightIsolate + text + popIsolate
    }

    /// Wraps text of unknown direction, so that it cannot reorder what is around it.
    static func isolated(_ text: String) -> String { "\u{2068}" + text + popIsolate }

    /// Converts ASCII digits to the digits of the locale (Persian: ۰۱۲۳۴۵۶۷۸۹).
    static func localizedDigits(_ text: String, locale: Locale) -> String {
        guard WritingScript.forLocale(locale) == .persian else { return text }
        let persianZero: UInt32 = 0x06F0
        var result = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            if (0x30...0x39).contains(scalar.value), let mapped = Unicode.Scalar(persianZero + scalar.value - 0x30) {
                result.append(mapped)
            } else {
                result.append(scalar)
            }
        }
        return String(result)
    }

    /// Converts Persian and Arabic-Indic digits to ASCII.
    static func asciiDigits(_ text: String) -> String {
        var result = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x06F0...0x06F9: result.append(Unicode.Scalar(scalar.value - 0x06F0 + 0x30)!)
            case 0x0660...0x0669: result.append(Unicode.Scalar(scalar.value - 0x0660 + 0x30)!)
            default: result.append(scalar)
            }
        }
        return String(result)
    }

    /// Paragraph direction of user content, from its first strong character.
    static func direction(of text: String) -> LayoutDirection? {
        switch WritingScript.detect(in: text) {
        case .persian: .rightToLeft
        case .latin: .leftToRight
        case nil: nil
        }
    }
}

/// A phone number for display: grouped, isolated left-to-right, digits in the app language.
struct PhoneNumberText: View {
    let number: String
    @Environment(\.locale) private var locale
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        Text(verbatim: BidiText.isolatedLTR(BidiText.localizedDigits(number, locale: locale)))
            // One line where it fits. At accessibility sizes it breaks at a space
            // instead of shrinking or losing digits.
            .lineLimit(typeSize.isAccessibilitySize ? 2 : 1)
            .minimumScaleFactor(typeSize.isAccessibilitySize ? 1 : 0.8)
    }
}

extension View {
    /// Lays out a user-written paragraph in its own direction, whatever the interface language.
    func naturalDirection(for text: String) -> some View {
        modifier(NaturalDirectionModifier(text: text))
    }
}

private struct NaturalDirectionModifier: ViewModifier {
    let text: String
    @Environment(\.layoutDirection) private var interfaceDirection

    func body(content: Content) -> some View {
        content.environment(\.layoutDirection, BidiText.direction(of: text) ?? interfaceDirection)
    }
}
