import SwiftUI

/// Contacts that the Android phone does not have yet, and why.
struct DraftSection: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        // A favourite shows itself; only trouble with it is said.
        let drafts = model.drafts.filter { $0.star == nil || ($0.state != .waiting && $0.state != .saved) }
        if !drafts.isEmpty {
            Section {
                ListHeading(Text("On the way to \(BidiText.isolatedLTR(model.device.name))"))
                ForEach(drafts) { DraftRow(draft: $0) }
            }
            .listSectionSeparator(.hidden)
        }
    }
}

/// A heading in a plain list that scrolls with it. A section's header would stay at the top, over the names and pictures that
/// fade out there.
struct ListHeading: View {
    private let text: Text
    init(_ text: Text) { self.text = text }

    var body: some View {
        text
            .font(.headline)
            .foregroundStyle(Palette.textSecondary)
            .accessibilityAddTraits(.isHeader)
            .listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: Spacing.l, leading: Spacing.screen, bottom: 0, trailing: Spacing.screen))
    }
}

private struct DraftRow: View {
    let draft: ContactDraft
    @Environment(AppModel.self) private var model
    @State private var isDeciding = false

    private var canRetry: Bool { model.connection.isUsable && draft.state != .saved && model.sendingDraft != draft.id && draft.state != .refused && draft.state != .gone && draft.state != .conflict }

    var body: some View {
        HStack(alignment: .top, spacing: Spacing.m) {
            AvatarView(name: draft.name, size: Size.avatarSmall)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(verbatim: draft.name)
                if let number = draft.numbers.first { PhoneNumberText(number: number.number).font(.subheadline).foregroundStyle(Palette.textSecondary) }
                HStack(alignment: .firstTextBaseline, spacing: Spacing.xs) {
                    Image(systemName: symbol).accessibilityHidden(true)
                    Text(words)
                }
                    .font(.footnote)
                    .foregroundStyle(isTrouble ? Palette.warning : Palette.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
                if draft.state == .conflict {
                    Button("Decide…") { isDeciding = true }
                        .font(.footnote.weight(.semibold))
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .padding(.top, Spacing.xs)
                }
                if canRetry {
                    Button("Try Again") { model.retryDraft(draft.id) }
                        .font(.footnote.weight(.semibold))
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .padding(.top, Spacing.xs)
                }
            }
        }
        .padding(.vertical, Spacing.xs)
        .swipeActions {
            if draft.state != .saved {
                Button("Discard", systemImage: "trash.fill", role: .destructive) { model.discardDraft(draft.id) }.tint(Palette.dangerFill)
            }
        }
        .accessibilityAction(named: Text("Discard")) { model.discardDraft(draft.id) }
        .sheet(isPresented: $isDeciding) { ContactConflictView(draft: draft).softEdges() }
    }

    private var isTrouble: Bool { draft.state != .waiting && draft.state != .saved }

    private var symbol: String {
        if model.sendingDraft == draft.id { return "arrow.up.circle" }
        return switch draft.state {
        case .waiting, .held: "clock"
        case .saved: "checkmark.circle"
        case .needsPermission, .needsUpdate, .refused, .gone, .conflict: "exclamationmark.triangle"
        }
    }

    private var words: LocalizedStringKey {
        if model.sendingDraft == draft.id { return "Sending…" }
        return switch draft.state {
        case .waiting: model.connection.isUsable ? "Not answered yet. It is sent again." : "Kept here. It is sent when the Android phone is connected."
        case .needsPermission: "On your Android phone, open \(AppBrand.displayName) and allow it to add contacts. Then try again."
        case .conflict: "Changed on the Android phone meanwhile. Nothing was written."
        case .needsUpdate: "The \(AppBrand.displayName) app on your Android phone can’t save contacts yet. Update it, then try again."
        case .refused: "The Android phone doesn’t accept this name or number. Discard it and add it again."
        case .gone: "The contact is not on the Android phone any more. Discard it and make a new one."
        case .held: "It was meant for the phone that was paired before. Try again to send it to this one."
        case .saved: "Saved. It shows up here in a moment."
        }
    }
}
