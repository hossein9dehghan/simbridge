import Foundation

/// Text as it is compared in a search (N-14). Arabic keyboards write ي and ك, Persian ones ی and ک; marks, tatweel and half spaces are
/// often left out; digits come in three kinds.
nonisolated enum SearchText {
    static func folded(_ text: String) -> String {
        var result = String.UnicodeScalarView()
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0x064A, 0x0649, 0x0626: result.append("\u{06CC}")
            case 0x0643: result.append("\u{06A9}")
            case 0x0622, 0x0623, 0x0625, 0x0671: result.append("\u{0627}")
            case 0x0629, 0x06C0, 0x06C2: result.append("\u{0647}")
            case 0x0624: result.append("\u{0648}")
            // Marks, tatweel, and what controls direction.
            case 0x064B...0x065F, 0x0670, 0x0640, 0x200D, 0x200E, 0x200F, 0x2066...0x2069, 0x202A...0x202E: continue
            // Half space and hard space.
            case 0x200C, 0x00A0: result.append(" ")
            case 0x06F0...0x06F9: result.append(Unicode.Scalar(scalar.value - 0x06F0 + 0x30)!)
            case 0x0660...0x0669: result.append(Unicode.Scalar(scalar.value - 0x0660 + 0x30)!)
            default: result.append(scalar)
            }
        }
        // Not for a language: the same on every iPhone, also where it is stored.
        return String(result).folding(options: [.caseInsensitive, .diacriticInsensitive, .widthInsensitive], locale: nil)
    }

    static func contains(_ text: String, _ query: String) -> Bool { Query(query).isIn(text) }

    /// "میرود" finds "می‌رود" and "می رود".
    struct Query: Sendable {
        private let folded: String
        /// Without spaces; nil where a space matters.
        private let joined: String?

        init(_ query: String) {
            folded = SearchText.folded(query)
            let joined = folded.filter { !$0.isWhitespace }
            self.joined = joined.count > 2 && WritingScript.detect(in: joined) == .persian ? joined : nil
        }

        func isIn(_ text: String) -> Bool {
            guard !folded.isEmpty else { return true }
            let text = SearchText.folded(text)
            return text.contains(folded) || joined.map { text.filter { !$0.isWhitespace }.contains($0) } == true
        }
    }
}
