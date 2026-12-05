import SwiftUI

/// One person or number in the list of calls: who, the calls behind the row, and what to do now.
struct CallDetailView: View {
    let recordID: CallRecord.ID
    @Environment(AppModel.self) private var model
    @State private var copied = false
    @State private var adding: AddNumber?
    @State private var deletion: DeleteRequest?

    var body: some View {
        List {
            if let record = model.call(recordID) {
                Section {
                    VStack(spacing: Spacing.xl) {
                        header(record)
                        if record.canCall { actions(record) }
                    }
                    .frame(maxWidth: .infinity)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
                Section {
                    ForEach(record.members) { call in
                        CallDetailRow(call: call, sim: model.controller.phone.slot(for: call.subscriptionID))
                    }
                } header: {
                    Text("Calls")
                }
                if let contact = record.contact {
                    Section {
                        Button("Show Contact") {
                            model.selectedTab = .contacts
                            model.contactsPath = [contact.id]
                        }
                    }
                } else if record.canCall {
                    Section { AddNumberButtons(number: record.number, request: $adding) }
                }
                if record.kind != .outgoing || record.canCall { Section { BlockButton(addresses: record.contact?.phones.map(\.number) ?? [record.number]) } }
                Section { Button("Delete", role: .destructive) { deletion = .calls([record]) }.foregroundStyle(Palette.danger) }
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .addsContacts($adding)
        .deleteQuestion($deletion)
        // Removed here, or unpaired.
        .onChange(of: model.call(recordID) == nil) { _, isGone in if isGone { model.callsPath = [] } }
    }

    private func header(_ record: CallRecord) -> some View {
        VStack(spacing: Spacing.m) {
            AvatarView(name: record.displayName, kind: record.avatarKind, size: 100, contact: record.contact)
            VStack(spacing: Spacing.xs) {
                Group {
                    if record.contact == nil, !record.number.isEmpty {
                        PhoneNumberText(number: record.number)
                    } else {
                        Text(verbatim: record.displayName)
                    }
                }
                .font(.title.weight(.semibold))
                .foregroundStyle(Palette.textPrimary)
                .multilineTextAlignment(.center)
                .accessibilityAddTraits(.isHeader)
                if let other = record.contact?.otherName {
                    Text(verbatim: other).font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
                if record.contact != nil, !record.number.isEmpty {
                    PhoneNumberText(number: record.number).font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
                if record.number.isEmpty {
                    Text("The number was withheld.").font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
            }
        }
    }

    private func actions(_ record: CallRecord) -> some View {
        GlassGroup(spacing: 0) { HStack(spacing: Spacing.s) {
            CircleActionButton(title: "Message", systemImage: "message.fill") { model.showThread(withNumber: record.number) }
            CircleActionButton(title: "Call", systemImage: "phone.fill") { model.placeCall(to: record.number, sim: model.wantedSim(for: record.number) ?? record.sim) }
            CircleActionButton(title: copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc.fill") {
                UIPasteboard.general.string = record.number
                Haptics.play(.tap)
                copied = true
            }
        } }
    }
}

private struct CallDetailRow: View {
    let call: CallSnapshot
    let sim: SimSlot?
    @Environment(\.locale) private var locale
    @Environment(\.dynamicTypeSize) private var typeSize

    private var kind: CallKind { CallKind(call.kind) }
    private var duration: String {
        Duration.seconds(call.duration).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .abbreviated, maximumUnitCount: 2).locale(locale))
    }

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Spacing.xs)) : AnyLayout(HStackLayout(spacing: Spacing.m))
        layout {
            VStack(alignment: .leading, spacing: 1) {
                HStack(spacing: Spacing.xs) {
                    Text(kind.title)
                    if let sim { SimBadge(slot: sim, tint: Palette.textTertiary) }
                }
                .foregroundStyle(kind == .missed ? Palette.danger : Palette.textPrimary)
                if call.duration > 0 { Text(verbatim: duration).font(.footnote).foregroundStyle(Palette.textSecondary) }
            }
            if !typeSize.isAccessibilitySize { Spacer(minLength: Spacing.s) }
            Text(call.date, format: .dateTime.weekday(.abbreviated).day().month(.abbreviated).hour().minute())
                .font(.subheadline)
                .foregroundStyle(Palette.textSecondary)
        }
        .accessibilityElement(children: .combine)
    }
}
