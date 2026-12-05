import SwiftUI

struct ConversationView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    /// There from the first frame: what comes into the bar during the push is placed twice.
    @State private var conversation: ConversationModel

    init(threadID: MessageThread.ID, app: AppModel) {
        _conversation = State(initialValue: ConversationModel(threadID: threadID, app: app))
    }

    var body: some View {
        ConversationScreen(conversation: conversation)
            .background { Palette.background.ignoresSafeArea() }
            .toolbarVisibility(isWide ? .automatic : .hidden, for: .tabBar)
            .onAppear {
                model.conversationAppeared(conversation)
                conversation.refresh()
            }
            .onDisappear { model.conversationDisappeared(conversation) }
    }
}

private struct ConversationScreen: View {
    let conversation: ConversationModel

    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.isWide) private var isWide
    @State private var draft = ""
    @State private var sim: SimSlot?
    @State private var showsContact = false
    @State private var position = ScrollPosition(edge: .bottom)
    @State private var visible = VisibleMessages()
    @State private var isNearTop = false
    @State private var isMoving = false
    @State private var isNearBottom = true
    @State private var source: FileSource?
    @State private var isScheduling = false
    /// Nil: nothing is being chosen.
    @State private var chosen: Set<Message.ID>?
    @State private var deletion: DeleteRequest?

    var body: some View {
        if let thread = conversation.thread {
            ScrollView {
                MessageList(conversation: conversation, chosen: $chosen, delete: { deletion = .messages([$0]) }) { model.retry($0) }
                    .padding(.horizontal, Spacing.l)
                    .padding(.vertical, Spacing.s)
            }
            .defaultScrollAnchor(.bottom)
            .scrollPosition($position)
            .scrollDismissesKeyboard(.interactively)
            .onScrollGeometryChange(for: Bool.self) { $0.contentOffset.y + $0.contentInsets.top < 1200 } action: { isNearTop = $1 }
            .onScrollGeometryChange(for: Bool.self) { $0.visibleRect.maxY > $0.contentSize.height - 300 } action: { isNearBottom = $1 }
            .onScrollTargetVisibilityChange(idType: Message.ID.self, threshold: 0.2) { visible.ids = $0 }
            // Not while it moves: the page comes in above, and what is shown would jump by it.
            .task(id: isNearTop && !isMoving && conversation.hasOlder && conversation.isLoaded) {
                while isNearTop, !isMoving, !Task.isCancelled, conversation.hasOlder {
                    await load { await conversation.loadOlder() }
                }
            }
            .task(id: isNearBottom && conversation.hasNewer && conversation.isLoaded) {
                while isNearBottom, !Task.isCancelled, conversation.hasNewer {
                    // At the end nothing on the screen moves.
                    guard await conversation.loadNewer() else { break }
                    try? await Task.sleep(for: .milliseconds(250))
                }
            }
            .onScrollPhaseChange { _, phase in
                isMoving = phase != .idle
                if phase == .idle { trim() }
            }
            .background(Palette.background)
            .overlay { if conversation.isLoaded, conversation.messages.isEmpty, model.scheduled.inThread(conversation.threadID).isEmpty { emptyHint(thread) } }
            .safeAreaBar(edge: .bottom) { footer(thread) }
            .toolbar { toolbar(thread) }
            .toolbarRole(.editor)
            .navigationBarTitleDisplayMode(.inline)
            .sendsFiles(from: $source)
            .deleteQuestion($deletion) { chosen = nil }
            .onAppear { if draft.isEmpty { draft = model.unsentTexts.removeValue(forKey: conversation.threadID) ?? "" } }
            // The window got another shape, or another conversation was chosen beside this one.
            .onDisappear { if isWide || model.messagesPath.last == conversation.threadID { model.unsentTexts[conversation.threadID] = draft.isEmpty ? nil : draft } }
            .onAppear {
                guard LaunchOptions.current.screen == .sendLater, draft.isEmpty else { return }
                draft = thread.lastMessage?.text ?? ""
                isScheduling = true
            }
            .sheet(isPresented: $isScheduling) {
                let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
                SendLaterSheet(text: text) { date in
                    let problem = await model.schedule(text, in: thread, sim: currentSim, at: date)
                    if problem == nil {
                        draft = ""
                        position.scrollTo(edge: .bottom)
                    }
                    return problem
                }
                .softEdges()
            }
            .sheet(isPresented: $showsContact) {
                if thread.isGroup {
                    GroupDetailView(thread: thread).softEdges()
                } else if let contact = thread.contact {
                    NavigationStack { ContactDetailView(contactID: contact.id, showsClose: true, thread: thread.id) }.softEdges()
                } else if thread.canReply {
                    NumberDetailView(number: thread.address, thread: thread.id).softEdges()
                } else {
                    SenderDetailView(name: thread.address, thread: thread.id).softEdges()
                }
            }
        } else if isWide {
            // Deleted in the list beside it.
            EmptyStateView(systemImage: "message", title: "No conversation selected", message: "Choose one from the list.")
        }
    }

    /// Adds a page and keeps what is on the screen where it is.
    private func load(_ page: () async -> Bool) async {
        guard await page() else {
            // Nothing came, for example without a connection: not again at once.
            try? await Task.sleep(for: .seconds(2))
            return
        }
        let order = conversation.messages.map(\.id)
        let shown = visible.ids.compactMap(order.firstIndex).sorted()
        if let top = shown.first, let bottom = shown.last {
            // The one nearer to the end that did not change is the steadier anchor.
            if top > order.count / 2 { position.scrollTo(id: order[bottom], anchor: .bottom) } else { position.scrollTo(id: order[top], anchor: .top) }
        }
        // The new layout decides whether the edge is still near.
        try? await Task.sleep(for: .milliseconds(250))
    }

    /// When nothing moves: what is above the screen and far away is let go of.
    private func trim() {
        // Not for a few: each time what is on the screen may move a little.
        guard conversation.messages.count > ConversationModel.maximum + 2 * ConversationModel.pageSize else { return }
        let order = conversation.messages.map(\.id)
        let shown = visible.ids.compactMap(order.firstIndex).sorted()
        guard let top = shown.first, let bottom = shown.last, top > ConversationModel.pageSize else { return }
        conversation.trimOlder(keeping: order[top - ConversationModel.pageSize])
        position.scrollTo(id: order[bottom], anchor: .bottom)
    }

    /// Not observed: it changes with every scrolled bubble.
    private final class VisibleMessages {
        var ids: [Message.ID] = []
    }

    /// Chosen here, then the wish for this person, then the SIM of the conversation.
    private var currentSim: SimSlot {
        sim ?? conversation.thread.flatMap { model.wantedSim(for: $0.address) } ?? conversation.thread?.sim ?? model.defaultSim
    }

    private func emptyHint(_ thread: MessageThread) -> some View {
        VStack(spacing: Spacing.m) {
            AvatarView(name: thread.displayName, kind: thread.avatarKind, size: 88, contact: thread.contact)
            Group {
                if let carrier = model.sim(currentSim)?.carrier, !carrier.isEmpty {
                    Text("Your first message goes out from \(carrier).")
                } else {
                    Text("Your first message goes out from your Android phone.")
                }
            }
                .font(.subheadline)
                .foregroundStyle(Palette.textSecondary)
                .multilineTextAlignment(.center)
                .frame(maxWidth: 260)
        }
        .padding(.bottom, Spacing.huge)
    }

    @ViewBuilder private func footer(_ thread: MessageThread) -> some View {
        if let chosen {
            chooser(chosen)
        } else {
            writer(thread)
        }
    }

    private func chooser(_ ids: Set<Message.ID>) -> some View {
        HStack {
            Button("Done") { withMotion(Motion.snappy) { chosen = nil } }
                .buttonStyle(.bordered)
                .accessibilityIdentifier("chooseDone")
            Spacer()
            Text("\(ids.count) selected").font(.subheadline).foregroundStyle(Palette.textSecondary)
            Spacer()
            Button("Delete", systemImage: "trash", role: .destructive) { deletion = .messages(conversation.messages.map(\.id).filter(ids.contains)) }
                .buttonStyle(.bordered)
                .disabled(ids.isEmpty)
                .accessibilityIdentifier("chooseDelete")
        }
        .buttonBorderShape(.capsule)
        .padding(.horizontal, Spacing.l)
        .padding(.bottom, Spacing.s)
    }

    @ViewBuilder private func writer(_ thread: MessageThread) -> some View {
        VStack(spacing: Spacing.s) {
            if model.needsConnectionNotice {
                Button { model.isShowingConnection = true } label: {
                    HStack(spacing: Spacing.s) {
                        ConnectionSymbol(state: model.connection).imageScale(.small)
                        Text(model.connection.title).font(.footnote.weight(.semibold))
                        Image(systemName: "chevron.forward").font(.caption2.weight(.bold)).foregroundStyle(Palette.textTertiary)
                    }
                    .foregroundStyle(Palette.textPrimary)
                    .padding(.horizontal, Spacing.l)
                    .frame(minHeight: 36)
                    .glassSurface(in: Capsule(), interactive: true)
                }
                .buttonStyle(.plain)
            }
            if let ringing = model.ringing { RingingAccessory(call: ringing).glassSurface(in: Capsule(), interactive: true) }
            FilesNote()
            if thread.canReply {
                Composer(draft: $draft, sim: Binding { currentSim } set: { sim = $0 }, sendLater: model.scheduled.needsUpdate ? nil : { isScheduling = true }) {
                    let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard !text.isEmpty else { return }
                    draft = ""
                    let chosen = currentSim
                    Task {
                        if conversation.hasNewer { await conversation.showLatest() }
                        model.send(text, in: conversation.threadID, sim: chosen)
                        position.scrollTo(edge: .bottom)
                    }
                } more: {
                    if !model.scheduled.needsUpdate {
                        Button("Send Later…", systemImage: "clock") { isScheduling = true }
                            .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    Button("Select Messages", systemImage: "checkmark.circle") { withMotion(Motion.snappy) { chosen = [] } }
                    if !model.files.needsUpdate {
                        // Not to the person: an SMS carries no files.
                        Section("To the Android phone") {
                            Button("Photo or Video", systemImage: "photo.on.rectangle") { source = .photos }
                            Button("File", systemImage: "doc") { source = .files }
                        }
                    }
                }
            } else if thread.isGroup {
                Button { showsContact = true } label: {
                    Text("Groups can only be read here. Tap to write to one person.")
                        .font(.footnote)
                        .foregroundStyle(Palette.textSecondary)
                        .multilineTextAlignment(.center)
                        .frame(minHeight: Size.minTouch)
                }
                .buttonStyle(.plain)
                .contextMenu { Button("Select Messages", systemImage: "checkmark.circle") { withMotion(Motion.snappy) { chosen = [] } } }
            } else {
                Text("This sender can’t receive replies.")
                    .font(.footnote)
                    .foregroundStyle(Palette.textSecondary)
                    .padding(.vertical, Spacing.s)
            }
        }
        .padding(.horizontal, Spacing.m)
        .padding(.bottom, Spacing.s)
    }

    @ToolbarContentBuilder private func toolbar(_ thread: MessageThread) -> some ToolbarContent {
        // Beside the back button (`toolbarRole`): in the middle, its left edge moves with the length of the name.
        ToolbarItem(placement: .principal) {
            Button { showsContact = true } label: {
                HStack(spacing: Spacing.s) {
                    AvatarView(name: thread.displayName, kind: thread.avatarKind, size: 34, contact: thread.contact)
                    VStack(alignment: .leading, spacing: 0) {
                        Group {
                            if thread.avatarKind == .unknown {
                                PhoneNumberText(number: thread.address)
                            } else {
                                Text(verbatim: thread.displayName)
                            }
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Palette.textPrimary)
                        if thread.isGroup {
                            Text("\(thread.members.count) people").font(.caption2).foregroundStyle(Palette.textSecondary)
                        } else if let sim = thread.sim {
                            HStack(spacing: Spacing.xs) {
                                SimBadge(slot: sim)
                                Text(verbatim: model.sim(sim)?.carrier ?? "")
                                    .font(.caption2)
                                    .foregroundStyle(Palette.textSecondary)
                            }
                        }
                    }
                    .lineLimit(1)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            // Large bubbles pass under the name: on glass it stays readable.
            .modifier(NameGlass(isShown: typeSize.isAccessibilitySize))
            .allowsHitTesting(thread.contact != nil || !thread.address.isEmpty || thread.isGroup)
            .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        }
        if thread.canReply {
            ToolbarItem(placement: .primaryAction) {
                Button("Call", systemImage: "phone.fill") {
                    model.placeCall(to: thread.address, sim: currentSim)
                }
            }
        }
    }
}

/// A sender with a name instead of a number: it can only be blocked.
private struct SenderDetailView: View {
    let name: String
    let thread: MessageThread.ID
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(spacing: Spacing.m) {
                        AvatarView(name: name, kind: .service, size: 100)
                        Text(verbatim: name).font(.title.weight(.semibold)).accessibilityAddTraits(.isHeader)
                    }
                    .frame(maxWidth: .infinity)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
                MuteSection(threadID: thread)
                Section { BlockButton(addresses: [name]) }
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .presentationDetents([.medium])
    }
}

/// Files that go to the Android phone meanwhile, and the way to them.
private struct FilesNote: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let sending = model.files.underWay.filter { !$0.isIncoming }
        if !sending.isEmpty || model.files.preparing > 0 {
            Button { model.showSettings(.files) } label: {
                HStack(spacing: Spacing.s) {
                    if model.files.isMoving || model.files.preparing > 0 { ProgressView().controlSize(.small) } else { Image(systemName: "arrow.up.doc").imageScale(.small) }
                    Text("\(max(sending.count, 1)) files to the Android phone").font(.footnote.weight(.semibold))
                    Image(systemName: "chevron.forward").font(.caption2.weight(.bold)).foregroundStyle(Palette.textTertiary)
                }
                .foregroundStyle(Palette.textPrimary)
                .padding(.horizontal, Spacing.l)
                .frame(minHeight: 36)
                .glassSurface(in: Capsule(), interactive: true)
            }
            .buttonStyle(.plain)
            .transition(.opacity)
        }
    }
}

private struct NameGlass: ViewModifier {
    let isShown: Bool

    func body(content: Content) -> some View {
        if isShown { content.padding(.leading, Spacing.xs).padding(.trailing, Spacing.m).glassSurface(in: Capsule(), interactive: true) } else { content }
    }
}

/// Bubbles grouped by day and by sender. The window is limited, so all of its bubbles exist at once (see
/// `ConversationModel`): a lazy stack did not open at the last message with large Persian text.
private struct MessageList: View {
    let conversation: ConversationModel
    @Binding var chosen: Set<Message.ID>?
    let delete: (Message.ID) -> Void
    let retry: (Message.ID) -> Void
    @Environment(AppModel.self) private var model

    private var messages: [Message] { conversation.messages }

    var body: some View {
        VStack(spacing: 0) {
            if conversation.isLoadingOlder {
                ProgressView().padding(Spacing.m).accessibilityLabel(Text("Loading earlier messages"))
            }
            let lastOutgoing = conversation.hasNewer ? nil : messages.last { $0.direction == .outgoing }?.id
            ForEach(Array(messages.enumerated()), id: \.element.id) { index, message in
                let previous = index > 0 ? messages[index - 1] : nil
                VStack(spacing: 0) {
                    if startsSection(message, after: previous) { DaySeparator(date: message.date) }
                    if let previous, let sim = message.sim, let before = previous.sim, before != sim { SimChange(sim: sim) }
                    if let sender = message.sender, message.direction == .incoming, previous?.sender != sender || startsSection(message, after: previous) {
                        Text(verbatim: sender)
                            .font(.caption)
                            .foregroundStyle(Palette.textSecondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.leading, Spacing.m)
                            .padding(.top, Spacing.s)
                            .accessibilityHidden(true)
                    }
                    HStack(spacing: Spacing.s) {
                        if let chosen {
                            Image(systemName: chosen.contains(message.id) ? "checkmark.circle.fill" : "circle")
                                .font(.title3)
                                .foregroundStyle(chosen.contains(message.id) ? Palette.textPrimary : Palette.textTertiary)
                                .accessibilityHidden(true)
                        }
                        MessageBubble(
                            message: message,
                            showsStatus: message.status == .sending || message.status.isFailure || message.id == lastOutgoing,
                            retry: { retry(message.id) }, delete: { delete(message.id) }, select: { withMotion(Motion.snappy) { chosen = [message.id] } }
                        )
                        .allowsHitTesting(chosen == nil)
                    }
                    .opacity(model.rows.deleting.contains(message.id) ? 0.4 : 1)
                    .contentShape(Rectangle())
                    .modifier(Choosing(id: message.id, chosen: $chosen))
                    .padding(.top, joins(previous, message) ? 2 : Spacing.s)
                }
            }
            if !conversation.hasNewer { ForEach(model.scheduled.inThread(conversation.threadID)) { ScheduledBubble(text: $0) } }
        }
        .motion(Motion.snappy, value: model.scheduled.inThread(conversation.threadID))
        .scrollTargetLayout()
    }

    private func startsSection(_ message: Message, after previous: Message?) -> Bool {
        guard let previous else { return true }
        return message.date.timeIntervalSince(previous.date) > 2_700 || !Calendar.current.isDate(message.date, inSameDayAs: previous.date)
    }

    private func joins(_ first: Message?, _ second: Message) -> Bool {
        guard let first else { return false }
        return first.direction == second.direction && first.sender == second.sender && second.date.timeIntervalSince(first.date) < 120
    }
}

/// While messages are chosen, a touch on one chooses it.
private struct Choosing: ViewModifier {
    let id: Message.ID
    @Binding var chosen: Set<Message.ID>?

    func body(content: Content) -> some View {
        if let ids = chosen {
            content
                .onTapGesture { if ids.contains(id) { chosen?.remove(id) } else { chosen?.insert(id) } }
                .accessibilityAddTraits(ids.contains(id) ? [.isButton, .isSelected] : .isButton)
                .accessibilityAction { if ids.contains(id) { chosen?.remove(id) } else { chosen?.insert(id) } }
        } else {
            content
        }
    }
}

struct MessageBubble: View {
    let message: Message
    let showsStatus: Bool
    let retry: () -> Void
    let delete: () -> Void
    let select: () -> Void
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    /// A number in the text that was touched.
    @State private var touched: NumberFinder.Found?
    @State private var adding: AddNumber?

    /// Lines that are longer are hard to read, however wide the window is.
    private static let readable: CGFloat = 560

    private var isOutgoing: Bool { message.direction == .outgoing }
    /// Pictures are not sent from here, so they are not sent again either.
    private var canRetry: Bool { message.status.isFailure && message.mms == nil }
    /// An MMS may have pictures alone.
    private var hasBubble: Bool { !message.text.isEmpty || message.mms == nil || message.mms?.attachments.isEmpty == true || message.mms?.subject.isEmpty == false }
    /// What is read out: in a group with its sender.
    private var spoken: String { [message.sender, message.mms?.subject, text].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: ", ") }

    private var text: String {
        guard message.text.isEmpty, let mms = message.mms, mms.attachments.isEmpty else { return message.text }
        return mms.isNotDownloaded ? String(localized: "Picture message. The Android phone has not downloaded it.") : mms.subject.isEmpty ? String(localized: "Picture message") : ""
    }

    var body: some View {
        VStack(alignment: isOutgoing ? .trailing : .leading, spacing: Spacing.xs) {
            HStack(spacing: Spacing.s) {
                if isOutgoing { Spacer(minLength: 64) }
                VStack(alignment: isOutgoing ? .trailing : .leading, spacing: Spacing.xs) {
                    if let mms = message.mms { AttachmentsView(message: message, mms: mms) }
                    if hasBubble { bubble }
                    if let mms = message.mms, mms.isTextCut { WholeTextButton(message: message, mms: mms) }
                }
                if canRetry {
                    Button(action: retry) {
                        Image(systemName: "exclamationmark.circle.fill")
                            .font(.system(size: 22))
                            .foregroundStyle(Palette.danger)
                            .frame(minWidth: 30, minHeight: Size.minTouch)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Text("Send Again"))
                }
                if !isOutgoing { Spacer(minLength: 64) }
            }
            if let code = message.verificationCode { CopyCodeButton(code: code) }
            if showsStatus, isOutgoing {
                if canRetry {
                    Button(action: retry) { status }.buttonStyle(.plain)
                } else {
                    status
                }
            }
        }
        .frame(maxWidth: isWide ? Self.readable : .infinity, alignment: isOutgoing ? .trailing : .leading)
        .frame(maxWidth: .infinity, alignment: isOutgoing ? .trailing : .leading)
        .transition(.scale(scale: 0.9, anchor: isOutgoing ? .bottomTrailing : .bottomLeading).combined(with: .opacity))
    }

    private var bubble: some View {
        VStack(alignment: .leading, spacing: Spacing.xs) {
            if let subject = message.mms?.subject, !subject.isEmpty { Text(verbatim: subject).font(.body.weight(.semibold)) }
            if !text.isEmpty { Text(NumberText.linked(text)).italic(message.mms?.isNotDownloaded == true) }
        }
            .tint(isOutgoing ? Palette.onBrand : Palette.textPrimary)
            .environment(\.openURL, OpenURLAction { url in
                touched = NumberText.number(url, in: text)
                return .handled
            })
            .confirmationDialog(
                Text(verbatim: BidiText.isolatedLTR(touched?.text ?? "")), isPresented: Binding { touched != nil } set: { if !$0 { touched = nil } },
                titleVisibility: .visible, presenting: touched, actions: numberActions
            )
            .addsContacts($adding)
            .font(.body)
            .foregroundStyle(isOutgoing ? Palette.onBrand : Palette.textPrimary)
            .multilineTextAlignment(.leading)
            .naturalDirection(for: message.text)
            .padding(.horizontal, Spacing.m + 2)
            .padding(.vertical, Spacing.s)
            .background {
                shape.fill(isOutgoing ? AnyShapeStyle(Palette.brandFill) : AnyShapeStyle(Palette.bubbleIncoming))
            }
            .contentShape(.contextMenuPreview, shape)
            .contextMenu {
                Button { UIPasteboard.general.string = message.text } label: { Label("Copy", systemImage: "doc.on.doc") }
                if canRetry {
                    Button(action: retry) { Label("Send Again", systemImage: "arrow.clockwise") }
                }
                Button("Select Messages", systemImage: "checkmark.circle", action: select)
                Button("Delete", systemImage: "trash", role: .destructive, action: delete)
            }
            .accessibilityElement(children: .combine)
            .accessibilityLabel(isOutgoing ? Text("You: \(spoken)") : Text(verbatim: spoken))
            .accessibilityValue(Text(message.date, format: .dateTime.hour().minute()))
            .accessibilityActions { ForEach(NumberFinder.numbers(in: text)) { found in Button { touched = found } label: { Text(verbatim: BidiText.isolatedLTR(found.text)) } } }
    }

    /// Nothing is done with a number before one of these is touched.
    @ViewBuilder private func numberActions(_ found: NumberFinder.Found) -> some View {
        Button("Call") { model.placeCall(to: found.number) }
        Button("Message") { model.showThread(withNumber: found.number) }
        Button("Copy") { UIPasteboard.general.string = found.number }
        if model.contact(forNumber: found.number) == nil { Button("Add to Contacts") { adding = AddNumber(number: found.number) } }
        Button("Cancel", role: .cancel) {}
    }

    private var shape: RoundedRectangle { RoundedRectangle(cornerRadius: Radius.bubble, style: .continuous) }

    private var status: some View {
        Group {
            switch message.status {
            case .sending:
                Text("Sending…")
            case .sent:
                Text("Sent")
            case .delivered:
                Text("Delivered")
            case .failed:
                if canRetry { Text("Not sent. Tap to try again.") } else { Text("Not sent by the Android phone") }
            case .unconfirmed:
                Text("Not confirmed. Tap to try again.")
            }
        }
        .font(.caption2.weight(.semibold))
        .foregroundStyle(message.status.isFailure ? Palette.danger : Palette.textTertiary)
        .padding(.horizontal, Spacing.xs)
        .contentTransition(.opacity)
        .accessibilityElement(children: .combine)
    }
}

/// Phone numbers in a bubble, to be touched.
nonisolated enum NumberText {
    /// Only inside a bubble: no link of the system's.
    private static let scheme = "dev-simbridge-number"

    private final class Linked {
        let text: AttributedString
        init(_ text: AttributedString) { self.text = text }
    }

    /// Looking for numbers takes a moment, and a conversation is drawn often. Safe on any thread.
    private nonisolated(unsafe) static let known: NSCache<NSString, Linked> = {
        let cache = NSCache<NSString, Linked>()
        cache.countLimit = 400
        return cache
    }()

    static func linked(_ text: String) -> AttributedString {
        if let found = known.object(forKey: text as NSString) { return found.text }
        let result = look(text)
        known.setObject(Linked(result), forKey: text as NSString)
        return result
    }

    private static func look(_ text: String) -> AttributedString {
        var result = AttributedString(), rest = text.startIndex
        for (index, (range, _)) in NumberFinder.ranges(in: text).enumerated() {
            // In Persian text the groups of a number would stand in the wrong order.
            var number = AttributedString(BidiText.isolatedLTR(String(text[range])))
            number.link = URL(string: "\(scheme):\(index)")
            number.underlineStyle = .single
            result += AttributedString(text[rest..<range.lowerBound]) + number
            rest = range.upperBound
        }
        return result + AttributedString(text[rest...])
    }

    static func number(_ url: URL, in text: String) -> NumberFinder.Found? {
        guard url.scheme == scheme, let index = Int(url.absoluteString.dropFirst(scheme.count + 1)) else { return nil }
        let all = NumberFinder.ranges(in: text)
        return all.indices.contains(index) ? all[index].found : nil
    }
}

/// A long text of an MMS comes cut; the rest is fetched when it is wanted.
private struct WholeTextButton: View {
    let message: Message
    let mms: MMSContent
    @Environment(AppModel.self) private var model

    var body: some View {
        let part = mms.parts.first(where: \.isText)
        if let part {
            Button {
                Task { await model.controller.loadWholeText(message.id, mms) }
            } label: {
                HStack(spacing: Spacing.s) {
                    if model.media.fetches[mms.key(part)]?.isLoading == true { ProgressView().controlSize(.small) }
                    Text("Show the Whole Message").font(.subheadline.weight(.medium))
                }
            }
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
        }
    }
}

/// Where a conversation moved to the other SIM.
private struct SimChange: View {
    let sim: SimSlot
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(spacing: Spacing.xs) {
            SimBadge(slot: sim, tint: Palette.textTertiary)
            Text(verbatim: model.sim(sim)?.carrier ?? "")
        }
        .font(.caption)
        .foregroundStyle(Palette.textTertiary)
        .padding(.top, Spacing.l)
        .padding(.bottom, Spacing.xs)
        .accessibilityElement(children: .combine)
    }
}

/// Copies a one-time code from a message.
private struct CopyCodeButton: View {
    let code: String
    @State private var copied = false
    @Environment(\.locale) private var locale

    var body: some View {
        Button {
            Pasteboard.copy(code, for: 600)
            Haptics.play(.tap)
            withMotion(Motion.snappy) { copied = true }
            Task {
                try? await Task.sleep(for: .seconds(2))
                withMotion(Motion.snappy) { copied = false }
            }
        } label: {
            Label {
                if copied {
                    Text("Copied")
                } else {
                    Text("Copy code \(BidiText.isolatedLTR(BidiText.localizedDigits(code, locale: locale)))")
                        .monospacedDigit()
                }
            } icon: {
                Image(systemName: copied ? "checkmark" : "doc.on.doc").contentTransition(.symbolEffect(.replace))
            }
            .font(.subheadline.weight(.medium))
        }
        .buttonStyle(.bordered)
        .buttonBorderShape(.capsule)
        .padding(.top, Spacing.xxs)
    }
}

/// More, SIM choice, text field and send button on glass.
struct Composer<More: View>: View {
    @Binding var draft: String
    @Binding var sim: SimSlot
    /// Nil: not possible.
    var sendLater: (() -> Void)?
    let send: () -> Void
    /// What the plus button offers.
    @ViewBuilder let more: More

    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize
    @FocusState private var isFocused: Bool

    private var canSend: Bool {
        !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !isTooLong
    }

    private var isTooLong: Bool { draft.utf16.count > SMSLength.maximum }

    var body: some View {
        GlassGroup(spacing: Spacing.s) {
            HStack(alignment: .bottom, spacing: Spacing.s) {
                Menu { more } label: {
                    Image(systemName: "plus")
                        .font(.system(size: 19, weight: .medium))
                        .foregroundStyle(Palette.textPrimary)
                        .frame(width: 44, height: 44)
                        .contentShape(Circle())
                        .glassSurface(in: Circle(), interactive: true)
                }
                .buttonStyle(.plain)
                .menuOrder(.fixed)
                .accessibilityLabel(Text("More"))
                .accessibilityIdentifier("composerMore")
                HStack(alignment: .bottom, spacing: Spacing.xs) {
                    if !model.device.sims.isEmpty {
                        SimMenu(sim: $sim) {
                            SimBadge(slot: sim, tint: Palette.textSecondary)
                                .scaleEffect(1.1)
                                .frame(width: 38, height: 44)
                                .contentShape(Rectangle())
                        }
                        .padding(.trailing, -Spacing.m)
                    }
                    TextField(text: $draft, prompt: Text("Text message").foregroundStyle(Palette.textTertiary), axis: .vertical) { Text("Text message") }
                        .lineLimit(1...6)
                        .font(.body)
                        .focused($isFocused)
                        .sendsWithReturn { if canSend { send() } }
                        .padding(.vertical, 11)
                        .padding(.leading, model.device.sims.isEmpty ? Spacing.l : Spacing.s)
                    if isTooLong {
                        Text("Too long")
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(Palette.danger)
                            .padding(.bottom, 15)
                    } else if let parts = SMSLength.parts(of: draft), parts > 1 {
                        Text("\(parts) SMS")
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(Palette.textTertiary)
                            .padding(.bottom, 15)
                    }
                    // Touch and hold: later.
                    Menu {
                        if let sendLater { Button("Send Later…", systemImage: "clock", action: sendLater) }
                        Button("Send", systemImage: "arrow.up", action: send)
                    } label: {
                        Image(systemName: "arrow.up")
                            .font(.system(size: 17, weight: .bold))
                            .foregroundStyle(canSend ? Palette.onBrand : Palette.textTertiary)
                            .frame(width: 34, height: 34)
                            .background(canSend ? Palette.brandFill : Palette.surfaceMuted, in: Circle())
                            .padding(5)
                            .contentShape(Rectangle())
                    } primaryAction: { send() }
                    .menuStyle(.button)
                    .buttonStyle(PressScaleStyle())
                    .disabled(!canSend)
                    .motion(Motion.snappy, value: canSend)
                    .accessibilityLabel(Text("Send"))
                }
                // A bubble of the other color passes under it: the words in the field stay readable.
                .glassSurface(in: RoundedRectangle(cornerRadius: 23, style: .continuous), tint: Palette.background.opacity(typeSize.isAccessibilitySize ? 0.85 : 0.2), interactive: true)
            }
        }
    }
}

/// Picks the SIM for a message or call.
struct SimMenu<Label: View>: View {
    @Binding var sim: SimSlot
    @ViewBuilder var label: Label
    @Environment(AppModel.self) private var model

    var body: some View {
        Menu {
            Picker("SIM", selection: $sim) {
                ForEach(model.device.sims) { card in
                    Button {} label: {
                        Text("SIM \(card.slot.rawValue)")
                        Text(verbatim: card.carrier)
                    }
                    .tag(card.slot)
                }
            }
        } label: {
            label
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text("Send from"))
        .accessibilityValue(Text("SIM \(sim.rawValue)"))
    }
}

/// How many SMS a text takes: 160 characters in plain Latin, 70 in any other script
/// (153 and 67 when split).
enum SMSLength {
    /// The Android app refuses longer texts.
    static let maximum = 1600

    static func parts(of text: String) -> Int? {
        guard !text.isEmpty else { return nil }
        let isPlain = text.unicodeScalars.allSatisfy { $0.value < 0x80 }
        let count = text.utf16.count
        let (single, split) = isPlain ? (160, 153) : (70, 67)
        return count <= single ? 1 : Int((Double(count) / Double(split)).rounded(.up))
    }
}
