import SwiftUI

/// Block or unblock somebody, with the question before it.
struct BlockButton: View {
    /// Every number of the person, or one, or a sender's name. Empty: withheld numbers.
    let addresses: [String]
    @Environment(AppModel.self) private var model
    @State private var asks = false

    var body: some View {
        if model.isBlocked(addresses) {
            Button("Unblock") { model.unblock(addresses) }
        } else {
            Button(addresses.contains("") ? "Block Withheld Numbers" : "Block", role: .destructive) { asks = true }
                .foregroundStyle(Palette.danger)
                .blockQuestion(isPresented: $asks, addresses: addresses)
        }
    }
}

extension View {
    func blockQuestion(isPresented: Binding<Bool>, addresses: [String]) -> some View {
        modifier(BlockQuestion(isPresented: isPresented, addresses: addresses))
    }
}

private struct BlockQuestion: ViewModifier {
    @Binding var isPresented: Bool
    let addresses: [String]
    @Environment(AppModel.self) private var model
    @State private var hasWritten = false
    @State private var problem: BlockList.Problem?

    private var isName: Bool { addresses.allSatisfy { $0.contains(where: \.isLetter) } }
    private var isWithheld: Bool { addresses.contains("") }

    func body(content: Content) -> some View {
        content
            .task(id: isPresented) { if isPresented { hasWritten = await model.hasWritten(to: addresses) } }
            .confirmationDialog(isWithheld ? "Block calls without a number?" : "Block this sender?", isPresented: $isPresented, titleVisibility: .visible) {
                if isWithheld || isName {
                    Button("Block", role: .destructive) { problem = model.block(addresses, calls: true, messages: true) }
                } else {
                    Button("Block Calls and Messages", role: .destructive) { problem = model.block(addresses, calls: true, messages: true) }
                    Button("Block Calls Only", role: .destructive) { problem = model.block(addresses, calls: true, messages: false) }
                }
            } message: {
                if isWithheld {
                    Text("Calls without a number don’t ring on this iPhone any more. They still ring on the Android phone.")
                } else if hasWritten {
                    Text("Calls don’t ring on this iPhone and messages arrive without a notification. You have written to this sender: the conversation moves to Settings, Blocked. The Android phone still rings.")
                } else {
                    Text("Calls don’t ring on this iPhone, and messages are put aside without a notification. The Android phone still rings. You can undo it in Settings, Blocked.")
                }
            }
            .blockProblem($problem)
    }
}

extension View {
    fileprivate func blockProblem(_ problem: Binding<BlockList.Problem?>) -> some View {
        alert("Not blocked", isPresented: Binding { problem.wrappedValue != nil } set: { if !$0 { problem.wrappedValue = nil } }, presenting: problem.wrappedValue) { _ in
            Button("OK", role: .cancel) {}
        } message: { problem in
            switch problem {
            case .invalid: Text("This number can’t be blocked. Emergency numbers never can.")
            case .tooMany: Text("The list can have at most 500 entries.")
            case .notKept: Text("It could not be kept on this iPhone. Try again.")
            }
        }
    }
}

/// The list in Settings.
struct BlockedView: View {
    @Environment(AppModel.self) private var model
    @State private var adding: BlockRule.Kind?
    @State private var editing: BlockRule?
    @State private var asksWithheld = false

    private var blocks: BlockList { model.blocks }

    var body: some View {
        List {
            notices
            Section {
                ForEach(blocks.rules) { rule in
                    Button { if rule.kind != .withheld { editing = rule } } label: { RuleRow(rule: rule) }
                        .swipeActions { Button("Unblock", systemImage: "hand.raised.slash.fill", role: .destructive) { withMotion { blocks.remove(rule) } }.tint(Palette.dangerFill) }
                }
                Menu {
                    Button("Number", systemImage: "number") { adding = .number }
                    Button("Numbers that Begin with…", systemImage: "text.insert") { adding = .prefix }
                    Button("Sender’s Name", systemImage: "textformat") { adding = .sender }
                    if !blocks.rules.contains(where: { $0.kind == .withheld }) {
                        Button("Calls without a Number", systemImage: "questionmark") { asksWithheld = true }
                    }
                } label: {
                    Label("Add", systemImage: "plus").frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                }
                .accessibilityIdentifier("addBlock")
                .blockQuestion(isPresented: $asksWithheld, addresses: [""])
            } footer: {
                Text("This is whom you don’t want to hear on this iPhone. It has nothing to do with the blocked numbers of Android itself. Emergency numbers are never blocked, and after an emergency call nothing is for 48 hours.")
            }
            if !model.asideThreads.isEmpty {
                Section {
                    NavigationLink {
                        AsideView()
                    } label: {
                        LabeledContent("Messages put aside") { Text(model.asideThreads.count, format: .number) }
                    }
                }
            }
            if !blocks.needsUpdate {
                Section {
                    Toggle("Reject on the Android phone too", isOn: Binding { blocks.rejectsOnPhone } set: { blocks.setRejectsOnPhone($0) }).tint(.green)
                } footer: {
                    VStack(alignment: .leading, spacing: Spacing.s) {
                        Text("Off: blocked calls ring there as always. On: Android rejects them before they ring, also for other iPhones that are paired.")
                        if blocks.rejectsOnPhone {
                            switch blocks.screening {
                            case .notAllowed: Text("Not working yet: on the Android phone, open \(AppBrand.displayName) and make it the app that screens calls.").foregroundStyle(Palette.warning)
                            case .notAvailable: Text("This Android phone does not offer it. Blocked calls ring there.").foregroundStyle(Palette.warning)
                            case .active, .unknown: EmptyView()
                            }
                        }
                    }
                }
            }
        }
        .motion(value: blocks.rules)
        .navigationTitle("Blocked")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $adding) { RuleEditor(kind: $0).softEdges() }
        .sheet(item: $editing) { RuleEditor(rule: $0).softEdges() }
        .alert("Another list on the Android phone", isPresented: Binding { blocks.conflict != nil } set: { _ in }) {
            Button("Use This iPhone’s") { blocks.settle(keepingMine: true) }
            Button("Use the Android Phone’s") { blocks.settle(keepingMine: false) }
        } message: {
            Text("The list on the Android phone changed meanwhile and has \(blocks.conflict?.rules.count ?? 0) entries. Which one counts?")
        }
    }

    @ViewBuilder private var notices: some View {
        if let until = blocks.pausedUntil {
            Section { Notice(symbol: "staroflife.fill", text: Text("After an emergency call nothing is blocked until \(until.formatted(.dateTime.weekday().hour().minute())).")) }
        }
        if blocks.needsUpdate {
            Section { Notice(symbol: "arrow.down.app", text: Text("The \(AppBrand.displayName) app on your Android phone doesn’t know this list yet. Only this iPhone filters, and only while it hears of a call.")) }
        } else if blocks.isRefused {
            Section { Notice(symbol: "exclamationmark.triangle", text: Text("The Android phone did not take the list. An entry may be an emergency number there. This iPhone filters all the same.")) }
        } else if !blocks.isOnPhone, blocks.conflict == nil {
            Section { Notice(symbol: "clock", text: Text("The Android phone gets the change when it is connected. This iPhone filters already.")) }
        }
    }
}

private struct Notice: View {
    let symbol: String
    let text: Text

    var body: some View { Label { text } icon: { Image(systemName: symbol).foregroundStyle(Palette.warning) } }
}

private struct RuleRow: View {
    let rule: BlockRule
    @Environment(\.locale) private var locale
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.xxs) {
            switch rule.kind {
            case .withheld: Text("Calls without a number")
            case .sender: Text(verbatim: rule.value)
            case .prefix: Text("Begins with \(BidiText.isolatedLTR(BidiText.localizedDigits(rule.value, locale: locale)))")
            case .number:
                if let contact = model.contact(forNumber: rule.value) {
                    Text(verbatim: contact.name)
                    PhoneNumberText(number: rule.value).font(.subheadline).foregroundStyle(Palette.textSecondary)
                } else {
                    PhoneNumberText(number: rule.value)
                }
            }
            if rule.kind != .withheld { what.font(.footnote).foregroundStyle(Palette.textSecondary) }
        }
        .foregroundStyle(Palette.textPrimary)
        .accessibilityElement(children: .combine)
    }

    private var what: Text {
        switch (rule.calls, rule.messages) {
        case (true, true): Text("Calls and messages")
        case (true, false): Text("Calls")
        case (false, true): Text("Messages")
        case (false, false): Text("Off")
        }
    }
}

extension BlockRule.Kind: Identifiable { var id: Self { self } }

private struct RuleEditor: View {
    private let old: BlockRule?
    private let kind: BlockRule.Kind
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var value: String
    @State private var calls: Bool
    @State private var messages: Bool
    @State private var problem: BlockList.Problem?
    @FocusState private var isFocused: Bool

    init(kind: BlockRule.Kind) {
        old = nil
        self.kind = kind
        _value = State(initialValue: "")
        _calls = State(initialValue: kind != .sender)
        _messages = State(initialValue: true)
    }

    init(rule: BlockRule) {
        old = rule
        kind = rule.kind
        _value = State(initialValue: rule.value)
        _calls = State(initialValue: rule.calls)
        _messages = State(initialValue: rule.messages)
    }

    private var rule: BlockRule {
        BlockRule(kind: kind, value: kind == .sender ? value.trimmingCharacters(in: .whitespaces) : BlockMatcher.plain(value), calls: calls && kind != .sender, messages: messages)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField(kind == .sender ? "Name, such as MyBank" : kind == .prefix ? "Beginning, such as +4470" : "Phone number", text: $value)
                        .keyboardType(kind == .sender ? .default : .phonePad)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                        .focused($isFocused)
                        .disabled(old != nil)
                } footer: {
                    switch kind {
                    case .prefix: Text("Every number that begins like this, at least three digits. Conversations in which you have written stay in the list.")
                    case .sender: Text("Senders with a name instead of a number, upper or lower case.")
                    case .number, .withheld: EmptyView()
                    }
                }
                if kind != .sender {
                    Section {
                        Toggle("Calls", isOn: $calls)
                        Toggle("Messages", isOn: $messages)
                    }
                    .tint(.green)
                }
                if let old {
                    Section {
                        Button("Unblock", role: .destructive) {
                            model.blocks.remove(old)
                            dismiss()
                        }
                        .foregroundStyle(Palette.danger)
                    }
                }
            }
            .navigationTitle(old == nil ? "Block" : "Blocked")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(old == nil ? "Add" : "Done") {
                        if let old {
                            if rule != old { model.blocks.replace(rule) }
                            return dismiss()
                        }
                        problem = model.blocks.add([rule])
                        if problem == nil { dismiss() }
                    }
                    .disabled(!rule.isValid || (!rule.calls && !rule.messages))
                    .accessibilityIdentifier("saveBlock")
                }
            }
            .blockProblem($problem)
        }
        .presentationDetents([.medium, .large])
        .onAppear { if old == nil, LaunchOptions.current.screen == nil { isFocused = true } }
    }
}

/// Conversations that are kept out of the list.
private struct AsideView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        List {
            ForEach(model.asideThreads) { thread in
                NavigationLink { ConversationView(threadID: thread.id, app: model) } label: { ThreadRow(thread: thread) }
                    .navigationLinkIndicatorVisibility(.hidden)
                    .swipeActions { Button("Unblock") { if let rule = model.blocks.messageRule(for: thread.address) { model.blocks.remove(rule) } } }
            }
        }
        .listStyle(.plain)
        .overlay { if model.asideThreads.isEmpty { EmptyStateView(systemImage: "tray", title: "Nothing put aside", message: "Messages from blocked senders show up here.") } }
        .navigationTitle("Put Aside")
        .navigationBarTitleDisplayMode(.inline)
    }
}
