import QuickLook
import SwiftUI

/// Files between the two phones: what waits for a yes, what is under way, what has arrived.
struct FilesView: View {
    @Environment(AppModel.self) private var model
    @State private var source: FileSource?
    @State private var preview: URL?
    @State private var saved: PhotoSaver.Outcome?

    private var files: FileTransfers { model.files }

    var body: some View {
        List {
            Section {
                Button { source = .photos } label: { Label("Send Photos or Videos", systemImage: "photo.on.rectangle") }
                Button { source = .files } label: { Label("Send Files", systemImage: "doc") }
                if files.preparing > 0 {
                    HStack(spacing: Spacing.s) {
                        ProgressView()
                        Text("Preparing…").foregroundStyle(Palette.textSecondary)
                    }
                }
            } footer: {
                Text("From any app, choose Share and then \(AppBrand.displayName). Your Android phone asks there before it takes a file, and saves it in Downloads.")
            }
            if !files.waiting.isEmpty {
                Section {
                    ForEach(files.waiting) { OfferRow(transfer: $0) }
                } header: {
                    Text("Waiting for your answer")
                }
            }
            if !files.underWay.isEmpty {
                Section {
                    ForEach(files.underWay) { transfer in
                        UnderWayRow(transfer: transfer)
                            .swipeActions { Button("Cancel", systemImage: "xmark", role: .destructive) { files.cancel(transfer.id) }.tint(Palette.dangerFill) }
                    }
                } header: {
                    Text("Under way")
                } footer: {
                    advice
                }
            }
            if !files.over.isEmpty {
                Section {
                    ForEach(files.over) { transfer in
                        OverRow(transfer: transfer, url: files.savedFile(transfer), preview: $preview, saved: $saved)
                            .swipeActions { Button("Remove", systemImage: "trash.fill", role: .destructive) { files.forget(transfer.id) }.tint(Palette.dangerFill) }
                    }
                } header: {
                    HStack {
                        Text("Recent")
                        Spacer()
                        Button("Clear") { withMotion { files.forgetAllOver() } }
                            .font(.subheadline)
                            .textCase(nil)
                    }
                } footer: {
                    Text("Files that arrived are in the Files app: On My iPhone, \(AppBrand.displayName). Removing a row here leaves the file there.")
                }
            }
        }
        .motion(value: files.transfers.map(\.state))
        .navigationTitle("Files")
        .navigationBarTitleDisplayMode(.inline)
        .sendsFiles(from: $source)
        .quickLookPreview($preview)
        .alert(savedTitle, isPresented: Binding { saved != nil && saved != .saved } set: { if !$0 { saved = nil } }) {
            if saved == .denied { Button("Open Settings", action: openAppSettings) }
            Button("OK", role: .cancel) {}
        }
        .sensoryFeedback(.success, trigger: saved) { $1 == .saved }
    }

    private var savedTitle: LocalizedStringKey {
        saved == .denied ? "\(AppBrand.displayName) may not add to your photos. You can allow it in Settings." : "Photos could not save it."
    }

    @ViewBuilder private var advice: some View {
        if !model.connection.isUsable {
            Text("It goes on when the phones are connected.")
        } else if model.transport == .bluetooth, files.underWay.contains(where: { $0.size > FileRules.largestOverBluetooth }) {
            Text("Over Bluetooth only files up to 1 MB are sent. Larger ones wait until both phones are on the same Wi‑Fi.")
        } else if files.isBlockedByCall {
            Text("Files wait while there is a call over Bluetooth.")
        } else if model.transport == .wifi {
            Text("Keep \(AppBrand.displayName) open: in the background iOS ends the Wi‑Fi connection. What has arrived stays, and it goes on from there.")
        }
    }
}

private struct FileIcon: View {
    let transfer: FileTransfer

    var body: some View { IconTile(systemImage: FileRules.symbol(transfer.type, name: transfer.name)) }
}

/// The name, in its own direction, and one line about it.
private struct FileRow<Detail: View, Trailing: View>: View {
    let transfer: FileTransfer
    @ViewBuilder var detail: Detail
    @ViewBuilder var trailing: Trailing
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Spacing.s)) : AnyLayout(HStackLayout(spacing: Spacing.m))
        layout {
            FileIcon(transfer: transfer)
            VStack(alignment: .leading, spacing: Spacing.xs) {
                Text(verbatim: BidiText.isolated(transfer.name))
                    .lineLimit(typeSize.isAccessibilitySize ? 4 : 2)
                    .truncationMode(.middle)
                    .foregroundStyle(Palette.textPrimary)
                detail.font(.subheadline).foregroundStyle(Palette.textSecondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            trailing
        }
        .padding(.vertical, Spacing.xxs)
    }
}

private func sizeText(_ size: Int64) -> Text { Text(size, format: .byteCount(style: .file)) }

private struct OfferRow: View {
    let transfer: FileTransfer
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.m) {
            FileRow(transfer: transfer) {
                sizeText(transfer.size)
            } trailing: {}
            let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(spacing: Spacing.s)) : AnyLayout(HStackLayout(spacing: Spacing.s))
            layout {
                Button { Task { await model.files.refuse(transfer.id) } } label: { Text("Decline").frame(maxWidth: .infinity) }
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("declineFile")
                Button { Task { await model.files.accept(transfer.id) } } label: { Text("Accept").foregroundStyle(Palette.onBrand).frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent)
                    .tint(Palette.brandFill)
                    .accessibilityIdentifier("acceptFile")
            }
            .buttonBorderShape(.capsule)
        }
    }
}

private struct UnderWayRow: View {
    let transfer: FileTransfer
    @Environment(AppModel.self) private var model

    var body: some View {
        FileRow(transfer: transfer) {
            VStack(alignment: .leading, spacing: Spacing.xs) {
                if transfer.received > 0 || transfer.state == .running {
                    ProgressView(value: transfer.fraction).accessibilityHidden(true)
                }
                words
            }
        } trailing: {
            Button { model.files.cancel(transfer.id) } label: {
                Image(systemName: "xmark.circle.fill")
                    .symbolRenderingMode(.hierarchical)
                    .font(.title2)
                    .foregroundStyle(Palette.textSecondary)
                    .frame(minWidth: Size.minTouch, minHeight: Size.minTouch)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("Cancel"))
        }
        .accessibilityElement(children: .combine)
        .accessibilityAction(named: Text("Cancel")) { model.files.cancel(transfer.id) }
    }

    @ViewBuilder private var words: some View {
        switch transfer.state {
        case .queued: Text("Waits for the connection")
        case .asking: Text("Waits for a yes on the Android phone")
        case .waitingForWifi: Text("Waits for Wi‑Fi")
        default:
            let part = min(transfer.received, transfer.size).formatted(.byteCount(style: .file)), whole = transfer.size.formatted(.byteCount(style: .file))
            transfer.isIncoming ? Text("Receiving, \(part) of \(whole)") : Text("Sending, \(part) of \(whole)")
        }
    }
}

private struct OverRow: View {
    let transfer: FileTransfer
    /// Where it is; nil when it is not here.
    let url: URL?
    @Binding var preview: URL?
    @Binding var saved: PhotoSaver.Outcome?

    private var isPicture: Bool { FileRules.isPicture(transfer.type, name: transfer.name) }
    private var isMovie: Bool { FileRules.isMovie(transfer.type, name: transfer.name) }

    var body: some View {
        Button { preview = url } label: {
            FileRow(transfer: transfer) {
                HStack(alignment: .firstTextBaseline, spacing: Spacing.xs) {
                    Image(systemName: symbol).accessibilityHidden(true)
                    Text(words)
                }
                .foregroundStyle(transfer.state == .done ? Palette.textSecondary : transfer.state == .failed ? Palette.danger : Palette.textSecondary)
            } trailing: {
                if url != nil { Image(systemName: "chevron.forward").font(.footnote.weight(.semibold)).foregroundStyle(Palette.textTertiary.opacity(0.6)).accessibilityHidden(true) }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .allowsHitTesting(url != nil)
        .contextMenu {
            if let url {
                ShareLink(item: url) { Label("Share", systemImage: "square.and.arrow.up") }
                if isPicture || isMovie {
                    Button("Save to Photos", systemImage: "square.and.arrow.down") { Task { saved = await PhotoSaver.save(url, isMovie: isMovie) } }
                }
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityHint(url == nil ? Text(verbatim: "") : Text("Shows the file"))
    }

    private var symbol: String {
        switch transfer.state {
        case .done: transfer.isIncoming ? "arrow.down.circle" : "checkmark.circle"
        case .refused, .cancelled: "xmark.circle"
        case .expired: "clock.badge.xmark"
        default: "exclamationmark.triangle"
        }
    }

    private var words: LocalizedStringKey {
        switch transfer.state {
        case .done where !transfer.isIncoming: return "Saved on the Android phone"
        case .done: return url == nil ? "Arrived, and not in the folder any more" : "Arrived"
        case .refused: return transfer.isIncoming ? "Declined" : "Declined on the Android phone"
        case .cancelled: return "Cancelled"
        case .expired: return transfer.isIncoming ? "No longer offered" : "Nobody answered on the Android phone"
        default: break
        }
        return switch transfer.failure {
        case .tooLarge: "Too large: at most 1 GB"
        case .noSpace: transfer.isIncoming ? "Not enough space on this iPhone" : "Not enough space on the Android phone"
        case .damaged: "Damaged on the way. Send it again"
        case .sourceGone: "The sender no longer has it"
        case .storage: "It could not be saved"
        case .tooMany: "Too many files at once"
        case .other, nil: "Not sent"
        }
    }
}
