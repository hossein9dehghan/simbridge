import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Share, in any app: puts copies of the files where SimBridge finds them. It never connects, and it has no keys.
@objc(ShareViewController)
final class ShareViewController: UIViewController {
    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        let model = ShareModel(inbox: .standard, done: { [weak self] in
            self?.extensionContext?.completeRequest(returningItems: nil)
        }, cancelled: { [weak self] in
            self?.extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
        })
        let host = UIHostingController(rootView: ShareView(model: model))
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
        model.load(providers)
    }
}

@Observable
final class ShareModel {
    struct File: Identifiable {
        let id: URL
        var name: String
        var type: String
        var size: Int64
    }

    enum Phase: Equatable { case loading, ready, notPaired, nothing }

    private(set) var phase = Phase.loading
    private(set) var files: [File] = []
    /// What could not be taken.
    private(set) var failed = 0
    private(set) var tooLarge = 0

    @ObservationIgnored private let inbox: ShareInbox
    @ObservationIgnored private let done: () -> Void
    @ObservationIgnored private let cancelled: () -> Void

    init(inbox: ShareInbox, done: @escaping () -> Void, cancelled: @escaping () -> Void) {
        self.inbox = inbox
        self.done = done
        self.cancelled = cancelled
    }

    func load(_ providers: [NSItemProvider]) {
        guard inbox.isPaired else { return phase = .notPaired }
        Task {
            for provider in providers.prefix(FileRules.maximumWaiting) {
                guard let folder = try? inbox.begin() else {
                    failed += 1
                    continue
                }
                switch await SharedFile.copy(provider, into: folder) {
                case .copied(let name, let type, let size): files.append(File(id: folder, name: name, type: type, size: size))
                case .tooLarge:
                    tooLarge += 1
                    inbox.cancel(folder)
                case .failed:
                    failed += 1
                    inbox.cancel(folder)
                }
            }
            failed += max(0, providers.count - FileRules.maximumWaiting)
            phase = files.isEmpty ? .nothing : .ready
        }
    }

    func send() {
        for file in files { try? inbox.finish(file.id, name: file.name, type: file.type) }
        files = []
        done()
    }

    func cancel() {
        for file in files { inbox.cancel(file.id) }
        cancelled()
    }
}

/// Copies what an app offers, without reading it into memory: an extension has little.
nonisolated enum SharedFile {
    enum Result: Sendable { case copied(name: String, type: String, size: Int64), tooLarge, failed }

    static func copy(_ provider: NSItemProvider, into folder: URL) async -> Result {
        let types = provider.registeredContentTypes
        guard let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) }) else { return await copyLink(provider, into: folder) }
        let suggested = provider.suggestedName
        return await withCheckedContinuation { continuation in
            _ = provider.loadFileRepresentation(for: type, openInPlace: false) { url, _, _ in
                // The file is gone when this returns.
                continuation.resume(returning: url.map { take($0, named: name($0, suggested, type), into: folder) } ?? .failed)
            }
        }
    }

    private static func copyLink(_ provider: NSItemProvider, into folder: URL) async -> Result {
        guard provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) else { return .failed }
        return await withCheckedContinuation { continuation in
            _ = provider.loadObject(ofClass: URL.self) { url, _ in
                continuation.resume(returning: url.map { take($0, named: $0.lastPathComponent, into: folder) } ?? .failed)
            }
        }
    }

    private static func name(_ url: URL, _ suggested: String?, _ type: UTType) -> String {
        guard let suggested, !suggested.isEmpty else { return url.lastPathComponent }
        guard (suggested as NSString).pathExtension.isEmpty else { return suggested }
        let ending = url.pathExtension.isEmpty ? type.preferredFilenameExtension ?? "" : url.pathExtension
        return ending.isEmpty ? suggested : "\(suggested).\(ending)"
    }

    private static func take(_ url: URL, named name: String, into folder: URL) -> Result {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard let values = try? url.resourceValues(forKeys: [.fileSizeKey, .isDirectoryKey]), values.isDirectory != true else { return .failed }
        let size = Int64(values.fileSize ?? 0)
        guard size > 0 else { return .failed }
        guard size <= FileRules.largest else { return .tooLarge }
        let target = ShareInbox.content(of: folder)
        do {
            try FileManager.default.copyItem(at: url, to: target)
            try FileManager.default.setAttributes([.protectionKey: ShareInbox.protection], ofItemAtPath: target.path)
        } catch { return .failed }
        let safe = FileRules.safeName(name)
        return .copied(name: safe, type: FileRules.mimeType(of: safe), size: size)
    }
}

private struct ShareView: View {
    let model: ShareModel

    var body: some View {
        NavigationStack {
            content
                .navigationTitle(Text(verbatim: Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? "SimBridge"))
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) { Button(role: .cancel) { model.cancel() } }
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Send", systemImage: "arrow.up") { model.send() }
                            .disabled(model.phase != .ready)
                            .buttonStyle(.glassProminent)
                            .tint(Palette.brandFill)
                            .foregroundStyle(Palette.onBrand)
                    }
                }
        }
        .tint(Palette.accent)
        .scrollEdgeEffectStyle(.soft, for: .all)
    }

    @ViewBuilder private var content: some View {
        switch model.phase {
        case .notPaired:
            ContentUnavailableView {
                Label("No Android phone", systemImage: "iphone.slash")
            } description: {
                Text("Open the app and pair it with your Android phone first.")
            }
        case .nothing:
            ContentUnavailableView {
                Label("Nothing to send", systemImage: "doc")
            } description: {
                if model.tooLarge > 0 { Text("A file can have at most 1 GB.") } else { Text("Only files, photos and videos can be sent.") }
            }
        case .loading, .ready:
            List {
                Section {
                    ForEach(model.files) { file in
                        Label {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(verbatim: "\u{2068}\(file.name)\u{2069}").lineLimit(2).truncationMode(.middle)
                                Text(file.size, format: .byteCount(style: .file)).font(.subheadline).foregroundStyle(.secondary)
                            }
                        } icon: {
                            Image(systemName: FileRules.symbol(file.type, name: file.name)).foregroundStyle(Palette.textPrimary)
                        }
                    }
                    if model.phase == .loading { ProgressView().frame(maxWidth: .infinity) }
                } header: {
                    Text("To your Android phone")
                } footer: {
                    VStack(alignment: .leading, spacing: 8) {
                        if model.tooLarge > 0 { Text("\(model.tooLarge) are too large: a file can have at most 1 GB.") }
                        if model.failed > 0 { Text("\(model.failed) could not be read.") }
                        Text("They are sent when the app is connected. Open it for large files: they need Wi‑Fi and the app on the screen. The Android phone asks there before it takes them.")
                    }
                }
            }
        }
    }
}
