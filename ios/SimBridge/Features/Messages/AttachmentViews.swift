import QuickLook
import SwiftUI

/// The pictures and files of an MMS, above its text.
struct AttachmentsView: View {
    let message: Message
    let mms: MMSContent
    @State private var preview: URL?
    @State private var saved: PhotoSaver.Outcome?

    private var isOutgoing: Bool { message.direction == .outgoing }

    var body: some View {
        VStack(alignment: isOutgoing ? .trailing : .leading, spacing: Spacing.xs) {
            ForEach(mms.attachments) { part in
                if part.isPicture || (part.isMovie && part.hasThumbnail) {
                    PictureView(part: part, key: mms.key(part), open: $preview, saved: $saved)
                } else {
                    FileChip(part: part, key: mms.key(part), open: $preview)
                }
            }
        }
        .quickLookPreview($preview)
        .alert(saved == .denied ? "\(AppBrand.displayName) may not add to your photos. You can allow it in Settings." : "Photos could not save it.", isPresented: Binding { saved != nil && saved != .saved } set: { if !$0 { saved = nil } }) {
            if saved == .denied { Button("Open Settings", action: openAppSettings) }
            Button("OK", role: .cancel) {}
        }
        .sensoryFeedback(.success, trigger: saved) { $1 == .saved }
    }
}

/// A thumbnail; a tap fetches the whole picture and shows it.
private struct PictureView: View {
    let part: MMSPart
    let key: String
    @Binding var open: URL?
    @Binding var saved: PhotoSaver.Outcome?
    @Environment(AppModel.self) private var model
    @State private var image: UIImage?

    private var shown: UIImage? { image ?? model.media.cached(key) }
    private var shape: RoundedRectangle { RoundedRectangle(cornerRadius: Radius.bubble, style: .continuous) }
    private var fetch: MMSMedia.Fetch? { model.media.fetches[key] }

    var body: some View {
        Button { Task { open = await model.media.original(part, key) } } label: {
            VStack(alignment: .leading, spacing: Spacing.xs) {
                Group {
                    if let shown {
                        Image(uiImage: shown)
                            .resizable()
                            .scaledToFill()
                            .frame(width: size(shown).width, height: size(shown).height)
                    } else {
                        Image(systemName: part.isMovie ? "video" : "photo")
                            .font(.largeTitle)
                            .foregroundStyle(Palette.textTertiary)
                            .frame(width: 200, height: 150)
                            .background(Palette.bubbleIncoming)
                    }
                }
                .clipShape(shape)
                .overlay { FetchOverlay(fetch: fetch, isMovie: part.isMovie) }
                if let words = fetch?.words { FetchWords(words: words) }
            }
            .contentShape(shape)
        }
        .buttonStyle(PressScaleStyle(scale: 0.98))
        .contentShape(.contextMenuPreview, shape)
        .contextMenu {
            Button("Show", systemImage: "eye") { Task { open = await model.media.original(part, key) } }
            Button("Save to Photos", systemImage: "square.and.arrow.down") {
                Task { if let url = await model.media.original(part, key) { saved = await PhotoSaver.save(url, isMovie: part.isMovie) } }
            }
        }
        .task(id: "\(key) \(model.media.session)") {
            if image == nil { image = await model.media.thumbnail(part, key) }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(part.isMovie ? Text("Video") : Text("Photo"))
        .accessibilityValue(fetch?.words.map { Text($0) } ?? Text(verbatim: ""))
        .accessibilityAddTraits(.isImage)
        .accessibilityHint(Text("Shows the whole picture"))
    }

    /// As wide as a bubble may be, and not endlessly tall.
    private func size(_ image: UIImage) -> CGSize {
        let width = max(image.size.width, 1), height = max(image.size.height, 1)
        let scale = min(240 / width, 300 / height)
        return CGSize(width: max(90, width * scale), height: max(60, height * scale))
    }
}

/// Anything that is no picture: opened only by a tap.
private struct FileChip: View {
    let part: MMSPart
    let key: String
    @Binding var open: URL?
    @Environment(AppModel.self) private var model

    private var fetch: MMSMedia.Fetch? { model.media.fetches[key] }
    private var name: String { part.name.isEmpty ? MMSMedia.fileName(part) : FileRules.safeName(part.name) }

    var body: some View {
        Button { Task { open = await model.media.original(part, key) } } label: {
            VStack(alignment: .leading, spacing: Spacing.xs) {
                HStack(spacing: Spacing.m) {
                    IconTile(systemImage: FileRules.symbol(part.type, name: MMSMedia.fileName(part)))
                    VStack(alignment: .leading, spacing: 0) {
                        Text(verbatim: BidiText.isolated(name)).lineLimit(2).truncationMode(.middle).foregroundStyle(Palette.textPrimary)
                        if part.size > 0 { Text(Int64(part.size), format: .byteCount(style: .file)).font(.footnote).foregroundStyle(Palette.textSecondary) }
                    }
                    if fetch?.isLoading == true { ProgressView().controlSize(.small) }
                }
                .padding(.horizontal, Spacing.m)
                .padding(.vertical, Spacing.s)
                .background(Palette.bubbleIncoming, in: RoundedRectangle(cornerRadius: Radius.bubble, style: .continuous))
                if let words = fetch?.words { FetchWords(words: words) }
            }
        }
        .buttonStyle(PressScaleStyle(scale: 0.98))
        .accessibilityElement(children: .combine)
        .accessibilityHint(Text("Shows the file"))
    }
}

private struct FetchOverlay: View {
    let fetch: MMSMedia.Fetch?
    let isMovie: Bool

    var body: some View {
        if case .loading(let part) = fetch {
            ProgressView(value: part ?? 0)
                .progressViewStyle(.circular)
                .tint(.white)
                .padding(Spacing.m)
                .background(.black.opacity(0.45), in: Circle())
        } else if isMovie {
            Image(systemName: "play.fill")
                .font(.title2)
                .foregroundStyle(.white)
                .padding(Spacing.m)
                .background(.black.opacity(0.45), in: Circle())
        }
    }
}

private struct FetchWords: View {
    let words: LocalizedStringKey

    var body: some View {
        Text(words)
            .font(.caption)
            .foregroundStyle(Palette.textSecondary)
            .multilineTextAlignment(.leading)
            .frame(maxWidth: 240, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true)
    }
}

extension MMSMedia.Fetch {
    var isLoading: Bool { if case .loading = self { true } else { false } }

    var words: LocalizedStringKey? {
        switch self {
        case .loading: nil
        case .needsWifi: "The whole picture needs Wi‑Fi."
        case .gone: "It is not on the Android phone any more."
        case .tooLarge: "Too large. Look at it on the Android phone."
        case .failed: "It could not be fetched. Tap to try again."
        }
    }
}

/// Who takes part in a group, and how to reach one of them.
struct GroupDetailView: View {
    let thread: MessageThread
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(thread.members, id: \.self) { address in
                        HStack(spacing: Spacing.m) {
                            let contact = model.contact(forNumber: address)
                            AvatarView(name: contact?.name ?? address, kind: contact == nil ? .unknown : .person, size: Size.avatarSmall, contact: contact)
                            VStack(alignment: .leading, spacing: 0) {
                                if let contact { Text(verbatim: contact.name) }
                                PhoneNumberText(number: address)
                                    .font(contact == nil ? Font.body : .footnote)
                                    .foregroundStyle(contact == nil ? Palette.textPrimary : Palette.textSecondary)
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            if AddressMatcher.canReply(to: address) {
                                Button {
                                    dismiss()
                                    model.showThread(withNumber: address)
                                } label: { Image(systemName: "message.fill").frame(minWidth: Size.minTouch, minHeight: Size.minTouch) }
                                    .accessibilityLabel(Text("Message \(model.personName(address))"))
                                Button {
                                    dismiss()
                                    Task {
                                        // The call screen cannot appear over a sheet.
                                        try? await Task.sleep(for: .seconds(0.6))
                                        model.placeCall(to: address)
                                    }
                                } label: { Image(systemName: "phone.fill").frame(minWidth: Size.minTouch, minHeight: Size.minTouch) }
                                    .accessibilityLabel(Text("Call \(model.personName(address))"))
                            }
                        }
                        .buttonStyle(.borderless)
                        .foregroundStyle(Palette.textPrimary)
                    }
                } footer: {
                    Text("Group messages can be read here. Answer them on the Android phone: Android lets only its own messaging app send them. A message to one person goes out as an ordinary text.")
                }
                MuteSection(threadID: thread.id)
            }
            .navigationTitle("Group")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
    }
}
