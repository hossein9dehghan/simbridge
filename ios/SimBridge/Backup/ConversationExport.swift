import CoreTransferable
import UIKit
import UniformTypeIdentifiers

/// One conversation to read elsewhere: not encrypted, so only where the user sends it, and only when he does.
nonisolated struct ConversationExport: Sendable {
    struct Line: Sendable, Equatable {
        var who: String
        var date: Date
        var text: String
    }

    var title: String
    var lines: [Line]

    private static func days(_ lines: [Line], _ calendar: Calendar) -> [(day: Date, lines: [Line])] {
        var days: [(Date, [Line])] = []
        for line in lines {
            let day = calendar.startOfDay(for: line.date)
            if days.last?.0 == day { days[days.count - 1].1.append(line) } else { days.append((day, [line])) }
        }
        return days
    }

    func text(calendar: Calendar = .current) -> String {
        var text = title + "\n"
        for (day, lines) in Self.days(lines, calendar) {
            text += "\n" + day.formatted(date: .complete, time: .omitted) + "\n"
            for line in lines { text += "\(line.date.formatted(date: .omitted, time: .shortened))  \(line.who): \(line.text)\n" }
        }
        return text
    }

    /// A4 pages. Each paragraph has the direction of its own text.
    @MainActor func pdf() -> Data {
        let page = CGRect(x: 0, y: 0, width: 595, height: 842)
        let renderer = UIPrintPageRenderer()
        renderer.headerHeight = 0
        renderer.addPrintFormatter(UISimpleTextPrintFormatter(attributedText: attributed()), startingAtPageAt: 0)
        renderer.setValue(page, forKey: "paperRect")
        renderer.setValue(page.insetBy(dx: 48, dy: 54), forKey: "printableRect")
        let data = NSMutableData()
        UIGraphicsBeginPDFContextToData(data, page, [kCGPDFContextTitle as String: title])
        renderer.prepare(forDrawingPages: NSRange(location: 0, length: renderer.numberOfPages))
        for index in 0..<max(renderer.numberOfPages, 1) {
            UIGraphicsBeginPDFPage()
            renderer.drawPage(at: index, in: UIGraphicsGetPDFContextBounds())
        }
        UIGraphicsEndPDFContext()
        return data as Data
    }

    @MainActor private func attributed() -> NSAttributedString {
        let result = NSMutableAttributedString()
        func add(_ text: String, _ font: UIFont, _ color: UIColor = .black, space: CGFloat = 4) {
            let style = NSMutableParagraphStyle()
            style.baseWritingDirection = .natural
            style.paragraphSpacing = space
            style.alignment = .natural
            result.append(NSAttributedString(string: text + "\n", attributes: [.font: font, .foregroundColor: color, .paragraphStyle: style]))
        }
        add(title, .boldSystemFont(ofSize: 18), space: 12)
        for (day, lines) in Self.days(lines, .current) {
            add(day.formatted(date: .complete, time: .omitted), .boldSystemFont(ofSize: 11), .darkGray, space: 6)
            for line in lines {
                add("\(line.who) · \(line.date.formatted(date: .omitted, time: .shortened))", .systemFont(ofSize: 9), .darkGray, space: 1)
                add(line.text, .systemFont(ofSize: 12), space: 8)
            }
        }
        return result
    }

    /// A name for a file: nothing that means something in a path.
    var fileName: String { FileRules.safeName(title.components(separatedBy: CharacterSet(charactersIn: "/\\:\u{2066}\u{2067}\u{2068}\u{2069}\u{200E}\u{200F}")).joined()) }
}

/// Made when the share sheet asks for it.
nonisolated struct ConversationFile: Transferable {
    enum Kind: Sendable { case text, pdf }

    let kind: Kind
    let name: String
    let make: @Sendable () async throws -> Data

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(exportedContentType: .plainText) { try await $0.file("txt") }.exportingCondition { $0.kind == .text }
        FileRepresentation(exportedContentType: .pdf) { try await $0.file("pdf") }.exportingCondition { $0.kind == .pdf }
    }

    private func file(_ ending: String) async throws -> SentTransferredFile {
        let folder = URL.temporaryDirectory.appending(path: "Export", directoryHint: .isDirectory)
        try? FileManager.default.removeItem(at: folder)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appending(path: "\(name).\(ending)")
        try await make().write(to: url, options: .completeFileProtection)
        return SentTransferredFile(url)
    }
}

extension AppModel {
    /// Everything that this iPhone has of a conversation, oldest first.
    func export(_ thread: MessageThread) async throws -> ConversationExport {
        let store = await controller.openedStore()
        var pages: [[MessageSnapshot]] = []
        var cursor: MessageCursor?
        while true {
            let page = try await store.older(in: thread.id, than: cursor, limit: 500)
            pages.append(page.messages)
            guard page.hasOlder, let first = page.messages.first else { break }
            cursor = first.cursor
        }
        let me = String(localized: "Me")
        let lines = pages.reversed().joined().map { message in
            let pictures = message.mms.map { MMSKind($0.parts, isNotDownloaded: $0.isNotDownloaded).words }.map { "[\($0)]" }
            return ConversationExport.Line(
                who: message.isOutgoing ? me : message.mms.flatMap { $0.sender.isEmpty ? nil : personName($0.sender) } ?? thread.displayName,
                date: message.date, text: [pictures, message.text.isEmpty ? nil : message.text].compactMap { $0 }.joined(separator: " ")
            )
        }
        return ConversationExport(title: thread.displayName, lines: lines)
    }
}
