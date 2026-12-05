import Foundation
import UniformTypeIdentifiers

/// The limits and names of files.md.
nonisolated enum FileRules {
    static let largest: Int64 = 1 << 30
    static let largestOverBluetooth: Int64 = 1 << 20
    /// Room that is left free beside what comes.
    static let spare: Int64 = 200 << 20
    static let maximumWaiting = 20
    static let maximumName = 120
    static let idle: TimeInterval = 24 * 3600
    /// What is shared while nobody is connected waits so long.
    static let inboxKept: TimeInterval = 7 * 24 * 3600

    static let pieceInCall = 16 << 10

    static func isValid(id: String) -> Bool { id.wholeMatch(of: /[A-Za-z0-9_-]{1,64}/) != nil }

    /// Only the last part of a path, without what could mislead or is not allowed in a file's name on either phone.
    static func safeName(_ name: String) -> String {
        let last = name.precomposedStringWithCanonicalMapping.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        var clean = String(String.UnicodeScalarView(last.unicodeScalars.compactMap { scalar -> Unicode.Scalar? in
            switch scalar.properties.generalCategory {
            case .control, .surrogate, .unassigned, .lineSeparator, .paragraphSeparator: return "_"
            // Marks that turn the direction of text around hide what a file is. The joiners of Persian stay.
            case .format: return scalar.value == 0x200C || scalar.value == 0x200D ? scalar : nil
            default: return ":*?\"<>|".unicodeScalars.contains(scalar) ? "_" : scalar
            }
        }))
        clean = clean.trimmingCharacters(in: .whitespaces)
        while clean.hasPrefix(".") { clean.removeFirst() }
        guard !clean.isEmpty else { return "file" }
        guard clean.count > maximumName else { return clean }
        let path = clean as NSString
        let ending = path.pathExtension
        guard !ending.isEmpty, ending.count < 20 else { return String(clean.prefix(maximumName)) }
        return String(path.deletingPathExtension.prefix(maximumName - ending.count - 1)) + "." + ending
    }

    /// "Photo.jpg", "Photo 2.jpg", …
    static func numbered(_ name: String, _ number: Int) -> String {
        guard number > 1 else { return name }
        let path = name as NSString
        let ending = path.pathExtension
        return ending.isEmpty ? "\(name) \(number)" : "\(path.deletingPathExtension) \(number).\(ending)"
    }

    static func mimeType(of name: String) -> String {
        UTType(filenameExtension: (name as NSString).pathExtension)?.preferredMIMEType ?? ""
    }

    static func isPicture(_ type: String, name: String) -> Bool { kind(type, name: name).map { $0.conforms(to: .image) } ?? false }
    static func isMovie(_ type: String, name: String) -> Bool { kind(type, name: name).map { $0.conforms(to: .movie) } ?? false }

    /// The name's ending first: that is what iOS goes by.
    private static func kind(_ type: String, name: String) -> UTType? {
        UTType(filenameExtension: (name as NSString).pathExtension) ?? UTType(mimeType: type)
    }

    static func symbol(_ type: String, name: String) -> String {
        guard let kind = kind(type, name: name) else { return "doc.fill" }
        if kind.conforms(to: .image) { return "photo.fill" }
        if kind.conforms(to: .movie) { return "video.fill" }
        if kind.conforms(to: .audio) { return "waveform" }
        if kind.conforms(to: .archive) { return "doc.zipper" }
        if kind.conforms(to: .vCard) { return "person.crop.rectangle.fill" }
        if kind.conforms(to: .text) || kind.conforms(to: .pdf) { return "doc.text.fill" }
        return "doc.fill"
    }
}
