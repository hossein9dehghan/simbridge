import CoreTransferable
import Photos
import PhotosUI
import SwiftUI

/// Where a file for the Android phone is picked from.
enum FileSource: Identifiable { case photos, files; var id: Self { self } }

/// What the pickers hand over: a copy of our own, because theirs is gone when they return.
nonisolated struct PickedFile: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try PickedFile(copying: $0.file) }
        FileRepresentation(importedContentType: .image) { try PickedFile(copying: $0.file) }
    }

    private init(copying file: URL) throws {
        let folder = URL.temporaryDirectory.appending(path: "picked-" + UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        url = folder.appending(path: file.lastPathComponent)
        try FileManager.default.copyItem(at: file, to: url)
    }
}

extension View {
    /// Shows the system's picker of photos or files and hands what was picked to the Android phone.
    func sendsFiles(from source: Binding<FileSource?>) -> some View { modifier(FileSendingModifier(source: source)) }
}

private struct FileSendingModifier: ViewModifier {
    @Binding var source: FileSource?
    @Environment(AppModel.self) private var model
    @State private var photos: [PhotosPickerItem] = []
    @State private var problem: FileTransfers.AddProblem?

    private func isShown(_ wanted: FileSource) -> Binding<Bool> {
        Binding { source == wanted } set: { if !$0, source == wanted { source = nil } }
    }

    func body(content: Content) -> some View {
        content
            // As they are: not made smaller, not converted.
            .photosPicker(
                isPresented: isShown(.photos), selection: $photos, maxSelectionCount: FileRules.maximumWaiting,
                matching: .any(of: [.images, .videos]), preferredItemEncoding: .current
            )
            .fileImporter(isPresented: isShown(.files), allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
                guard case .success(let urls) = result else { return }
                Task { for url in urls { note(await model.files.add(url, name: url.lastPathComponent)) } }
            }
            .onChange(of: photos) {
                let picked = photos
                guard !picked.isEmpty else { return }
                photos = []
                Task {
                    for item in picked {
                        guard let file = try? await item.loadTransferable(type: PickedFile.self) else {
                            note(.unreadable)
                            continue
                        }
                        note(await model.files.add(file.url, name: file.url.lastPathComponent, moving: true))
                        try? FileManager.default.removeItem(at: file.url.deletingLastPathComponent())
                    }
                }
            }
            .alert("Not added", isPresented: Binding { problem != nil } set: { if !$0 { problem = nil } }, presenting: problem) { _ in
                Button("OK", role: .cancel) {}
            } message: { Text($0.message) }
    }

    private func note(_ result: FileTransfers.AddProblem?) {
        if let result { problem = result } else { Haptics.play(.send) }
    }
}

extension FileTransfers.AddProblem {
    var message: LocalizedStringKey {
        switch self {
        case .tooLarge: "A file can have at most 1 GB."
        case .empty: "The file is empty."
        case .unreadable: "The file could not be read. It may be in iCloud and not on this iPhone yet."
        case .noSpace: "There is not enough space on this iPhone for a copy of the file."
        case .tooMany: "20 files are under way already. Wait until some have arrived."
        case .notKept: "The file could not be kept on this iPhone. Try again."
        }
    }
}

/// Adds a picture or a video to the photo library, only by the user's touch. This app may add, and sees nothing there.
nonisolated enum PhotoSaver {
    enum Outcome: Sendable { case saved, denied, failed }

    @concurrent
    static func save(_ url: URL, isMovie: Bool) async -> Outcome {
        guard await PHPhotoLibrary.requestAuthorization(for: .addOnly) == .authorized else { return .denied }
        do {
            try await PHPhotoLibrary.shared().performChanges {
                if isMovie {
                    PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: url)
                } else {
                    PHAssetChangeRequest.creationRequestForAssetFromImage(atFileURL: url)
                }
            }
            return .saved
        } catch {
            return .failed
        }
    }
}
