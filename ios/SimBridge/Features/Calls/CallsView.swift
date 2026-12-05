import SwiftUI

struct CallsView: View {
    private enum Filter: Hashable { case all, missed }

    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @State private var filter = Filter.all
    @State private var query = ""
    @State private var isSearching = false
    @State private var deletion: DeleteRequest?
    /// Nil: nothing is being chosen.
    @State private var chosen: Set<CallRecord.ID>?

    private var records: [CallRecord] {
        let digits = AddressMatcher.digits(query)
        return model.calls.filter { record in
            guard filter == .all || record.kind == .missed else { return false }
            return query.isEmpty || SearchText.contains(record.displayName, query) || record.contact?.matches(query) == true
                || (digits.count >= 2 && AddressMatcher.digits(record.number).contains(digits))
        }
    }

    var body: some View {
        @Bindable var model = model
        SplitPage(
            path: $model.callsPath,
            placeholder: EmptyStateView(systemImage: "phone", title: "No call selected", message: "Choose one from the list.")
        ) {
            content
                .onAppear { model.callsAppeared() }
                .onDisappear { model.callsDisappeared() }
                .searchable(text: $query, isPresented: $isSearching, prompt: "Search")
                .searchedByKeyboard(.calls, isSearching: $isSearching)
                .deleteQuestion($deletion) { chosen = nil }
                .navigationTitle("Calls")
                .toolbar {
                    if !model.calls.isEmpty {
                        ToolbarItem(placement: .principal) {
                            Picker("Show", selection: $filter.animation()) {
                                Text("All").tag(Filter.all)
                                Text("Missed").tag(Filter.missed)
                            }
                            .pickerStyle(.segmented)
                            .frame(minWidth: 180)
                        }
                    }
                    if !model.calls.isEmpty {
                        ToolbarItem(placement: .topBarLeading) {
                            Button(chosen == nil ? "Edit" : "Done") { withMotion(Motion.snappy) { chosen = chosen == nil ? [] : nil } }.accessibilityIdentifier("editCalls")
                        }
                    }
                    if chosen == nil {
                        ToolbarItem(placement: .topBarTrailing) { ConnectionButton() }
                    } else {
                        ToolbarItem(placement: .topBarTrailing) { deleteMenu }
                    }
                }
        } detail: {
            CallDetailView(recordID: $0)
        }
    }

    private var deleteMenu: some View {
        Menu("Delete") {
            let records = model.calls.filter { chosen?.contains($0.id) == true }
            Button("Delete Selected", systemImage: "trash", role: .destructive) { deletion = .calls(records) }.disabled(records.isEmpty)
            Button("Delete All Calls", systemImage: "trash.slash", role: .destructive) { deletion = .allCalls }
        }
        .accessibilityIdentifier("deleteCalls")
    }

    private var content: some View {
        @Bindable var model = model
        return List(selection: $model.callsPath.selection(isWide: isWide && chosen == nil)) {
            if query.isEmpty, AirplaneNotice.isShown(model) { AirplaneNotice().noticeRow() }
            if !model.phoneCalls.isEmpty {
                Section { ForEach(model.phoneCalls) { PhoneCallRow(call: $0) } }
            }
            if query.isEmpty, SoundNotice.isShown(model) {
                SoundNotice()
                    .listRowSeparator(.hidden)
                    .listRowInsets(EdgeInsets(top: 0, leading: Spacing.screen, bottom: 0, trailing: Spacing.m))
            }
            if model.showsAccessNotice(.calls) {
                AccessNotice(list: .calls)
            }
            Section { ForEach(records) { row($0) } }
                .listSectionSeparator(.hidden, edges: .top)
        }
        .listStyle(.plain)
        .overlay {
            if model.calls.isEmpty, model.phoneCalls.isEmpty, !model.showsAccessNotice(.calls) {
                EmptyStateView(
                    systemImage: "phone",
                    title: "No calls yet",
                    message: model.callAccess == .denied
                        ? "The Android phone does not share its list of calls. Calls you answer or place here are in the Phone app’s Recents."
                        : "Calls to and from your Android phone’s number will show up here.",
                    actionTitle: "Open Keypad"
                ) { model.selectedTab = .keypad }
            } else if !query.isEmpty, records.isEmpty {
                ContentUnavailableView.search(text: query)
            } else if !model.calls.isEmpty, records.isEmpty {
                EmptyStateView(systemImage: "phone", title: "No missed calls", message: "You’re all caught up.")
            }
        }
    }

    private func row(_ record: CallRecord) -> some View {
        HStack(spacing: Spacing.s) {
            if let chosen {
                Image(systemName: chosen.contains(record.id) ? "checkmark.circle.fill" : "circle")
                    .font(.title3)
                    .foregroundStyle(chosen.contains(record.id) ? Palette.textPrimary : Palette.textTertiary)
                    .accessibilityHidden(true)
            }
            if isWide, chosen == nil {
                // Beside its details, where the button for a call is, a row is only chosen.
                CallRow(record: record)
            } else {
                Button {
                    if let chosen {
                        if chosen.contains(record.id) { self.chosen?.remove(record.id) } else { self.chosen?.insert(record.id) }
                    } else if record.canCall { model.placeCall(to: record.number, sim: model.wantedSim(for: record.number) ?? record.sim) } else { model.callsPath = [record.id] }
                } label: {
                    CallRow(record: record)
                }
                .buttonStyle(.plain)
                .accessibilityHint(chosen != nil ? Text("Selects") : record.canCall ? Text("Calls back") : Text("Shows details"))
                .accessibilityAddTraits(chosen?.contains(record.id) == true ? .isSelected : [])
                Button { model.callsPath = [record.id] } label: {
                    Image(systemName: "info.circle")
                        .font(.title3)
                        .foregroundStyle(Palette.textPrimary)
                        .frame(minWidth: 36, minHeight: Size.minTouch)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .dynamicTypeSize(...DynamicTypeSize.accessibility1)
                .accessibilityLabel(Text("Details"))
            }
        }
        .tag(record.id)
        .listRowInsets(EdgeInsets(top: Spacing.s, leading: Spacing.screen, bottom: Spacing.s, trailing: Spacing.m))
        .alignmentGuide(.listRowSeparatorLeading) { _ in Size.avatarSmall + Spacing.m }
        .swipeActions {
            // Without the role: the row must not go before the question is answered.
            Button("Delete", systemImage: "trash.fill") { deletion = .calls([record]) }
                .tint(Palette.dangerFill)
        }
        .swipeActions(edge: .leading) {
            if record.canCall {
                Button("Message", systemImage: "message.fill") { model.showThread(withNumber: record.number) }.tint(Palette.textSecondary)
            }
        }
        .contextMenu {
            if record.canCall {
                Button("Call", systemImage: "phone") { model.placeCall(to: record.number, sim: model.wantedSim(for: record.number) ?? record.sim) }
                Button("Message", systemImage: "message") { model.showThread(withNumber: record.number) }
                Button("Copy Number", systemImage: "doc.on.doc") { UIPasteboard.general.string = record.number }
            }
            Button("Delete", systemImage: "trash", role: .destructive) { deletion = .calls([record]) }
        }
    }
}

/// A call that the Android phone handles alone, with a way to end it.
private struct PhoneCallRow: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(spacing: Spacing.m) {
            Image(systemName: "phone.fill").foregroundStyle(Palette.callGreen).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Group {
                    if call.contact == nil, !call.number.isEmpty {
                        PhoneNumberText(number: call.number)
                    } else {
                        Text(verbatim: call.displayName)
                    }
                }
                .font(.headline)
                Text(detail).font(.subheadline).foregroundStyle(Palette.textSecondary)
                if call.canTake {
                    Button("Continue Here", systemImage: ThisDevice.symbol) { model.takeHere(call.id) }
                        .font(.subheadline.weight(.medium))
                        .buttonStyle(.bordered)
                        .buttonBorderShape(.capsule)
                        .padding(.top, Spacing.xs)
                }
            }
            Spacer(minLength: Spacing.s)
            Button { model.endCall(call.id) } label: {
                Image(systemName: "phone.down.fill")
                    .foregroundStyle(.white)
                    .frame(width: Size.minTouch, height: Size.minTouch)
                    .background(Palette.dangerFill, in: Circle())
            }
            .buttonStyle(PressScaleStyle())
            .disabled(call.phase == .ending)
            .accessibilityLabel(call.phase == .ringing ? Text("Decline") : Text("End call"))
        }
        .padding(.vertical, Spacing.xs)
    }

    private var detail: LocalizedStringKey {
        if call.isLinkLost { return "Connection lost. The call may go on, on the Android phone." }
        if call.endFailed { return "Not ended. Use the Android phone." }
        return switch call.phase {
        case .ringing: "Ringing on the Android phone"
        case .ending: "Ending…"
        case .held: "On hold on the Android phone"
        case .dialing: "Calling on the Android phone"
        case .connected: "In progress on the Android phone"
        }
    }
}

struct CallRow: View {
    let record: CallRecord
    @Environment(\.dynamicTypeSize) private var typeSize

    private var isMissed: Bool { record.kind == .missed }

    var body: some View {
        HStack(spacing: Spacing.m) {
            AvatarView(name: record.displayName, kind: record.avatarKind, size: Size.avatarSmall, contact: record.contact)
            VStack(alignment: .leading, spacing: 1) {
                title
                detail
                if typeSize.isAccessibilitySize { time }
            }
            Spacer(minLength: Spacing.s)
            if !typeSize.isAccessibilitySize { time }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }

    private var title: some View {
        HStack(spacing: Spacing.xs) {
            Group {
                if record.contact == nil, !record.number.isEmpty {
                    PhoneNumberText(number: record.number)
                } else {
                    Text(verbatim: record.displayName)
                }
            }
            .lineLimit(typeSize.isAccessibilitySize ? 2 : 1)
            if record.count > 1 {
                Text("(\(record.count))")
            }
        }
        .font(.headline)
        .foregroundStyle(isMissed ? Palette.danger : Palette.textPrimary)
    }

    private var detail: some View {
        HStack(spacing: Spacing.xs) {
            Image(systemName: record.kind.symbol)
                .imageScale(.small)
                .environment(\.layoutDirection, .leftToRight)
            Text(record.kind.title)
            if let sim = record.sim { SimBadge(slot: sim, tint: Palette.textTertiary) }
        }
        .font(.subheadline)
        .foregroundStyle(Palette.textSecondary)
        .lineLimit(typeSize.isAccessibilitySize ? 2 : 1)
    }

    private var time: some View {
        ListDateText(date: record.date)
            .font(.subheadline)
            .foregroundStyle(Palette.textSecondary)
            .fixedSize()
    }
}

/// Once, and kindly: the phone does not give this list out, and what to do about it there.
struct AccessNotice: View {
    let list: AppTab
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.m) {
            HStack(alignment: .top, spacing: Spacing.m) {
                IconTile(systemImage: list == .calls ? "phone.fill" : "person.crop.circle")
                VStack(alignment: .leading, spacing: Spacing.xs) {
                    Text(list == .calls ? "Your calls can be here too" : "Your contacts can be here too").font(.headline)
                    Text(list == .calls
                        ? "On your Android phone, open \(AppBrand.displayName) and allow it to read the call log. The list then comes by itself. Everything else works without it."
                        : "On your Android phone, open \(AppBrand.displayName) and allow it to read the contacts. The names then come by themselves. Everything else works without them.")
                        .font(.subheadline)
                        .foregroundStyle(Palette.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            Button("OK") { withMotion { model.dismissAccessNotice(list) } }
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
        }
        .padding(.vertical, Spacing.s)
        .listRowSeparator(.hidden, edges: .top)
    }
}
