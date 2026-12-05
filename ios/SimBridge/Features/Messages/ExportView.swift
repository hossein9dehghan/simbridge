import SwiftUI

/// One conversation as a file. It is not encrypted, and says so.
struct ExportView: View {
    let thread: MessageThread

    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    link(.text, "Plain Text", "doc.plaintext")
                    link(.pdf, "PDF", "doc.richtext")
                } footer: {
                    Text("All messages of this conversation that are on this iPhone, without pictures. The file is not encrypted: whoever has it can read it.")
                }
            }
            .navigationTitle("Export Conversation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
            .softEdges()
        }
        .presentationDetents([.medium])
    }

    private func link(_ kind: ConversationFile.Kind, _ title: LocalizedStringKey, _ symbol: String) -> some View {
        let file = ConversationFile(kind: kind, name: ConversationExport(title: thread.displayName, lines: []).fileName) { [model, thread] in
            let export = try await model.export(thread)
            return switch kind {
            case .text: Data(export.text().utf8)
            case .pdf: await export.pdf()
            }
        }
        return ShareLink(item: file, preview: SharePreview(thread.displayName)) { Label(title, systemImage: symbol).foregroundStyle(Palette.textPrimary) }
            .accessibilityIdentifier(kind == .pdf ? "exportPDF" : "exportText")
    }
}
