import SwiftUI

struct ContactDetailView: View {
    let contactID: Contact.ID
    var showsClose = false
    /// Opened from its conversation.
    var thread: MessageThread.ID?

    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false
    @State private var editor: ContactEditor.Request?
    @State private var isEditing = false

    var body: some View {
        if let contact = model.contact(contactID) {
            List {
                Section {
                    VStack(spacing: Spacing.xl) {
                        header(contact)
                        actions(contact)
                    }
                    .frame(maxWidth: .infinity)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
                Section { ForEach(contact.phones, id: \.self) { phoneRow(contact, $0) } }
                if let emails = contact.android?.emails, !emails.isEmpty { Section { ForEach(emails, id: \.self, content: emailRow) } }
                if let thread { MuteSection(threadID: thread) }
                if model.device.sims.count > 1 { simPicker(contact) }
                recents(contact)
                Section {
                    if contact.androidKey != nil, model.hasFavorites {
                        let isFavorite = model.isFavorite(contact)
                        Button(isFavorite ? "Remove from Favorites" : "Add to Favorites") { model.setFavorite(!isFavorite, contact) }
                    }
                    if contact.bookID == nil, contact.androidKey != nil { Button("Save to This iPhone") { copy(contact, to: .iPhone) } }
                    if contact.androidKey == nil, contact.bookID != nil { Button("Save to the Android Phone") { copy(contact, to: .android) } }
                } footer: {
                    place(contact)
                }
                Section { BlockButton(addresses: contact.phones.map(\.number)) }
            }
            .navigationBarTitleDisplayMode(.inline)
            .sheet(isPresented: $isEditing) { if let android = contact.android { AndroidContactEditor(android).softEdges() } }
            .sheet(item: $editor) { ContactEditor($0, places: model.defaultPlaces).softEdges() }
            .toolbar {
                if contact.canEditOnAndroid {
                    ToolbarItem(placement: .primaryAction) { Button("Edit") { isEditing = true }.accessibilityIdentifier("editOnAndroid") }
                }
                if showsClose {
                    ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } }
                }
            }
        }
    }

    private func header(_ contact: Contact) -> some View {
        VStack(spacing: Spacing.m) {
            AvatarView(name: contact.name, size: 100, contact: contact)
            VStack(spacing: Spacing.xs) {
                Text(verbatim: contact.name)
                    .font(.title.weight(.semibold))
                    .foregroundStyle(Palette.textPrimary)
                    .accessibilityAddTraits(.isHeader)
                if let other = contact.otherName {
                    Text("On the Android phone: \(Text(verbatim: "\u{2068}\(other)\u{2069}"))").font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
            }
            .multilineTextAlignment(.center)
        }
    }

    private func actions(_ contact: Contact) -> some View {
        GlassGroup(spacing: 0) { HStack(spacing: Spacing.s) {
            CircleActionButton(title: "Message", systemImage: "message.fill") { message(contact) }
            CircleActionButton(title: "Call", systemImage: "phone.fill") { call(contact.primaryNumber) }
            CircleActionButton(title: copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc.fill") {
                UIPasteboard.general.string = contact.primaryNumber
                Haptics.play(.tap)
                copied = true
            }
        } }
    }

    private func phoneRow(_ contact: Contact, _ phone: PhoneNumber) -> some View {
        Button { call(phone.number) } label: {
            HStack {
                VStack(alignment: .leading, spacing: Spacing.xxs) {
                    phone.label.text.font(.subheadline).foregroundStyle(Palette.textSecondary)
                    PhoneNumberText(number: phone.number).foregroundStyle(Palette.textPrimary)
                }
                .layoutPriority(1)
                Spacer(minLength: Spacing.s)
                Image(systemName: "phone").foregroundStyle(Palette.textPrimary).accessibilityHidden(true)
            }
            .contentShape(Rectangle())
        }
        .contextMenu {
            Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = phone.number }
            ForEach(model.device.sims) { sim in
                Button { call(phone.number, sim.slot) } label: {
                    Text("Call with SIM \(sim.slot.rawValue)")
                    Text(verbatim: sim.carrier)
                }
            }
        }
        .accessibilityHint(Text("Calls this number"))
    }

    private func emailRow(_ email: ContactEmail) -> some View {
        VStack(alignment: .leading, spacing: Spacing.xxs) {
            PhoneLabel(email.kind ?? email.label).text.font(.subheadline).foregroundStyle(Palette.textSecondary)
            Text(verbatim: BidiText.isolatedLTR(email.address)).foregroundStyle(Palette.textPrimary).textSelection(.enabled)
        }
        .contextMenu { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = email.address } }
        .accessibilityElement(children: .combine)
    }

    private func simPicker(_ contact: Contact) -> some View {
        Section {
            Picker("SIM", selection: Binding { model.wantedSim(for: contact.primaryNumber) } set: { model.setWantedSim($0, for: contact) }) {
                Text("Automatic").tag(SimSlot?.none)
                ForEach(model.device.sims) { sim in
                    Text("SIM \(sim.slot.rawValue) · \(sim.carrier)").tag(SimSlot?.some(sim.slot))
                }
            }
            .tint(Palette.textSecondary)
        } footer: {
            Text("For calls and texts to this contact. Automatic: replies stay on the SIM that received the message.")
        }
    }

    @ViewBuilder private func recents(_ contact: Contact) -> some View {
        let calls = model.recentCalls(for: contact).prefix(3)
        if !calls.isEmpty {
            Section {
                ForEach(calls) { RecentCallRow(record: $0) }
            } header: {
                Text("Recent calls")
            }
        }
    }

    private func place(_ contact: Contact) -> Text {
        switch (contact.bookID != nil, contact.androidKey != nil) {
        case (true, true): Text("On this iPhone and \(BidiText.isolatedLTR(model.device.name))")
        case (true, false): Text("Only on this iPhone. It is not sent to the Android phone unless you save it there.")
        default: Text("Synced from \(BidiText.isolatedLTR(model.device.name))")
        }
    }

    /// To the other phone, with a look at it first.
    private func copy(_ contact: Contact, to place: ContactPlace) {
        let name = try? PersonNameComponents(contact.name, strategy: .name)
        editor = .init(
            givenName: name?.givenName ?? contact.name, familyName: name?.familyName ?? "", numbers: contact.phones.map(\.number),
            labels: contact.phones.map(\.label.key), places: [place]
        )
    }

    private func message(_ contact: Contact) {
        if showsClose { dismiss() }
        model.showThread(with: contact)
    }

    private func call(_ number: String, _ sim: SimSlot? = nil) {
        if showsClose { dismiss() }
        Task {
            if showsClose { try? await Task.sleep(for: .seconds(0.6)) }
            model.placeCall(to: number, sim: sim)
        }
    }
}

/// No notifications for a conversation; calls are not affected.
struct MuteSection: View {
    let threadID: MessageThread.ID
    @Environment(AppModel.self) private var model

    var body: some View {
        Section {
            Toggle(isOn: Binding { model.thread(threadID)?.isMuted ?? false } set: { model.setMuted($0, threadID) }) {
                Label("Mute", systemImage: "bell.slash")
            }
            .tint(.green)
            .accessibilityIdentifier("mute")
        } footer: {
            Text("No notifications for new messages. They are still counted. Calls ring as always.")
        }
    }
}

/// A call on a contact card: the person is known, so only what happened.
private struct RecentCallRow: View {
    let record: CallRecord
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Spacing.xs)) : AnyLayout(HStackLayout(spacing: Spacing.s))
        layout {
            HStack(spacing: Spacing.xs) {
                Image(systemName: record.kind.symbol).imageScale(.small).environment(\.layoutDirection, .leftToRight)
                Text(record.kind.title)
                if let sim = record.sim { SimBadge(slot: sim, tint: Palette.textTertiary) }
            }
            .foregroundStyle(record.kind == .missed ? Palette.danger : Palette.textPrimary)
            if !typeSize.isAccessibilitySize { Spacer(minLength: Spacing.s) }
            ListDateText(date: record.date).font(.subheadline).foregroundStyle(Palette.textSecondary)
        }
        .accessibilityElement(children: .combine)
    }
}
