import SwiftUI

/// The keypad: the number, whom it may be, the keys, and the call button in the middle with the SIM on its left.
struct KeypadView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.locale) private var locale
    @Environment(\.isWide) private var isWide
    @Environment(\.scenePhase) private var scenePhase
    @State private var number = ""
    /// For the call button of an empty keypad, also after a call that could not be placed.
    @State private var lastTyped: String?
    @State private var chosenSim: SimSlot?
    @State private var problem: CallCenter.Problem?
    @State private var showsMatches = false
    @State private var isDeleting = false
    @State private var adding: AddNumber?
    @State private var code: ServiceCodeRequest?
    @State private var size = CGSize(width: 402, height: 700)

    private var sim: SimSlot { chosenSim ?? (number.isEmpty ? nil : model.wantedSim(for: number)) ?? model.defaultSim }
    private var layout: KeypadLayout { KeypadLayout(size, taken: 150) }

    var body: some View {
        let matches = model.dialMatches(number)
        VStack(spacing: 0) {
            Spacer(minLength: 0)
            display
            suggestion(matches)
            Spacer(minLength: 0).frame(maxHeight: 24)
            KeypadGrid(layout: layout, press: press) { replaceZero() }
            actions.padding(.top, layout.row)
            // Under the thumb on an iPhone, in the middle of a wide window.
            Spacer(minLength: 0).frame(maxHeight: isWide ? .infinity : 28)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .overlay(alignment: .top) {
            if SoundNotice.isShown(model) { SoundNotice().dynamicTypeSize(...DynamicTypeSize.xxLarge) }
        }
        .background(Palette.background)
        // The typed number takes hardware keys; nothing comes up for it.
        .ignoresSafeArea(.keyboard)
        .onGeometryChange(for: CGSize.self) { $0.size } action: { size = $0 }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text("Keypad"))
        .alert(Text("Call"), isPresented: Binding { problem != nil } set: { if !$0 { problem = nil } }, presenting: problem) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0.message) }
        .sheet(isPresented: $showsMatches) {
            DialMatchesSheet(matches: matches) { number = TypedNumber.accepted($0.phone.number) }
                .softEdges()
        }
        .addsContacts($adding)
        .runsServiceCodes($code) { number = "" }
        .onAppear {
            guard [.dialer, .dialerMatches, .serviceCode].contains(LaunchOptions.current.screen) else { return }
            number = UserDefaults.standard.string(forKey: "SBNumber") ?? ""
            showsMatches = LaunchOptions.current.screen == .dialerMatches
            if LaunchOptions.current.screen == .serviceCode { model.runServiceCode("*141#", sim: .one, changesService: false) }
        }
    }

    // MARK: Number

    private var display: some View {
        Text(verbatim: number.isEmpty ? " " : BidiText.isolatedLTR(BidiText.localizedDigits(TypedNumber.grouped(number), locale: locale)))
            .font(.system(size: 38))
            .foregroundStyle(Palette.textPrimary)
            .lineLimit(1)
            .minimumScaleFactor(0.4)
            .truncationMode(.head)
            .frame(maxWidth: .infinity, minHeight: 52)
            .padding(.horizontal, Spacing.xxl)
            .overlay {
                NumberInput(
                    number: number,
                    isActive: model.selectedTab == .keypad && scenePhase == .active && !showsMatches && adding == nil && code == nil && model.serviceCodes.run == nil && problem == nil && (model.activeCall == nil || model.isCallHidden),
                    insert: { type($0) }, paste: { number = String(TypedNumber.accepted($0).prefix(40)) },
                    delete: { if !number.isEmpty { number.removeLast() } }, call: call
                )
            }
            .accessibilityElement()
            .accessibilityLabel(Text("Number"))
            .accessibilityValue(Text(verbatim: number).speechSpellsOutCharacters())
            .accessibilityAddTraits(.updatesFrequently)
            .accessibilityIdentifier("typedNumber")
            .accessibilityAction(named: Text("Copy")) { UIPasteboard.general.string = number }
            .accessibilityAction(named: Text("Paste")) { number = TypedNumber.accepted(UIPasteboard.general.string ?? "") }
    }

    /// The best match; more behind it.
    private func suggestion(_ matches: [DialIndex.Match]) -> some View {
        Group {
            if let first = matches.first {
                Button { choose(first, of: matches.count) } label: {
                    HStack(spacing: Spacing.xs + 2) {
                        Text(verbatim: first.contact.name).fontWeight(.medium).foregroundStyle(Palette.textPrimary)
                        if matches.count > 1, !first.isComplete {
                            Text("\(matches.count - 1) more")
                            Image(systemName: "chevron.down").font(.caption2.weight(.bold)).accessibilityHidden(true)
                        } else {
                            first.phone.label.text
                        }
                    }
                    .foregroundStyle(Palette.textSecondary)
                    .lineLimit(1)
                    .frame(minHeight: Size.minTouch)
                    .contentShape(Rectangle())
                }
                .buttonStyle(PressScaleStyle())
                .accessibilityHint(matches.count > 1 && !first.isComplete ? Text("Shows all matches") : Text(verbatim: ""))
                .accessibilityIdentifier("suggestion")
            } else if AddressMatcher.digits(number).count >= 3, AddressMatcher.canReply(to: number), !number.contains(where: { "*#".contains($0) }) {
                Menu {
                    AddNumberButtons(number: number, request: $adding)
                } label: {
                    Text("Add Number").foregroundStyle(Palette.textPrimary).frame(minHeight: Size.minTouch).contentShape(Rectangle())
                }
                .accessibilityIdentifier("addNumber")
            } else {
                Color.clear
            }
        }
        .font(.body)
        .frame(height: Size.minTouch)
        .padding(.horizontal, Spacing.xxl)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }

    private func choose(_ match: DialIndex.Match, of count: Int) {
        if match.isComplete {
            model.selectedTab = .contacts
            model.contactsPath = [match.contact.id]
        } else if count > 1 {
            showsMatches = true
        } else {
            number = TypedNumber.accepted(match.phone.number)
        }
    }

    // MARK: Call row

    private var actions: some View {
        let key = layout.key
        return HStack(spacing: layout.column) {
            Group {
                if model.device.sims.count > 1 { simMenu(key) } else { Color.clear }
            }
            .frame(width: key, height: key)
            Button(action: call) {
                Image(systemName: "phone.fill")
                    .font(.system(size: key * 0.43))
                    .foregroundStyle(.white)
                    .frame(width: key, height: key)
                    .glassSurface(in: Circle(), tint: Palette.callGreen, interactive: true)
                    .contentShape(Circle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text("Call"))
            .accessibilityIdentifier("keypad.call")
            Group {
                if number.isEmpty { Color.clear } else { deleteButton(key) }
            }
            .frame(width: key, height: key)
        }
        .environment(\.layoutDirection, .leftToRight)
    }

    private func deleteButton(_ key: CGFloat) -> some View {
        Image(systemName: "delete.backward.fill")
            .font(.system(size: key * 0.32))
            .foregroundStyle(Palette.textSecondary.opacity(isDeleting ? 0.5 : 1))
            .frame(width: key, height: key)
            .contentShape(Rectangle())
            .touchDown($isDeleting, hold: {
                Haptics.play(.tap)
                number = ""
            }) {
                Haptics.play(.selection)
                if !number.isEmpty { number.removeLast() }
            }
            .accessibilityElement()
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { if !number.isEmpty { number.removeLast() } }
            .accessibilityLabel(Text("Delete"))
            .accessibilityAction(named: Text("Clear")) { number = "" }
    }

    private func simMenu(_ key: CGFloat) -> some View {
        SimMenu(sim: Binding { sim } set: { chosenSim = $0 }) {
            VStack(spacing: Spacing.xs) {
                HStack(spacing: Spacing.xs + 1) {
                    SimBadge(slot: sim, tint: Palette.textPrimary).scaleEffect(1.3)
                    Image(systemName: "chevron.up.chevron.down").font(.system(size: 11, weight: .semibold)).foregroundStyle(Palette.textSecondary)
                }
                .frame(height: 22)
                Text(verbatim: model.sim(sim)?.carrier ?? "")
                    .font(.system(size: 12))
                    .foregroundStyle(Palette.textSecondary)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .frame(width: key, height: key)
            .contentShape(Rectangle())
        }
        .dynamicTypeSize(...DynamicTypeSize.xLarge)
    }

    // MARK: Keys

    private func press(_ key: Character) {
        guard number.count < 40 else { return }
        Haptics.play(.selection)
        if model.activeCall == nil, model.phoneCalls.isEmpty { KeypadTones.shared.play(key) }
        number.append(key)
    }

    private func replaceZero() {
        guard number.hasSuffix("0") else { return }
        Haptics.play(.tap)
        number.removeLast()
        number.append("+")
    }

    /// From a hardware keyboard.
    private func type(_ text: String) {
        let accepted = TypedNumber.accepted(text)
        if accepted == "+" { number.append("+") } else { accepted.forEach(press) }
    }

    /// With nothing typed, the number called last comes back, as on an iPhone.
    private func call() {
        guard !number.isEmpty else {
            number = lastTyped ?? model.lastDialed.map(TypedNumber.accepted) ?? ""
            return
        }
        if let kind = ServiceCode.kind(of: number) {
            code = ServiceCodeRequest(code: number, kind: kind, sim: sim)
            return
        }
        problem = EmergencyNumbers.problem(with: number)
        guard problem == nil else { return }
        let dialed = number
        lastTyped = dialed
        number = ""
        model.placeCall(to: dialed, sim: sim)
    }
}

/// Everybody the typed digits may mean.
private struct DialMatchesSheet: View {
    let matches: [DialIndex.Match]
    let choose: (DialIndex.Match) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List(matches) { match in
                Button {
                    choose(match)
                    dismiss()
                } label: {
                    HStack(spacing: Spacing.m) {
                        AvatarView(name: match.contact.name, size: Size.avatarSmall, contact: match.contact)
                        VStack(alignment: .leading, spacing: Spacing.xxs) {
                            Text(verbatim: match.contact.name).foregroundStyle(Palette.textPrimary)
                            HStack(spacing: Spacing.xs) {
                                match.phone.label.text
                                PhoneNumberText(number: match.phone.number)
                            }
                            .font(.subheadline)
                            .foregroundStyle(Palette.textSecondary)
                        }
                    }
                }
            }
            .listStyle(.plain)
            .navigationTitle("Matches")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }
}
