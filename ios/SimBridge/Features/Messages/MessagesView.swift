import SwiftUI

struct MessagesView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @State private var query = ""
    @State private var isSearching = false
    @State private var deletion: DeleteRequest?

    @State private var results: [MessageThread] = []

    private var trimmedQuery: String { query.trimmingCharacters(in: .whitespaces) }

    var body: some View {
        @Bindable var model = model
        SplitPage(
            path: $model.messagesPath,
            placeholder: EmptyStateView(systemImage: "message", title: "No conversation selected", message: "Choose one from the list."),
            isReadable: false
        ) {
            content
                .rootAction("New Message", systemImage: "square.and.pencil") { model.isComposing = true }
                // Outside of what changes: a search field that comes later leaves the large title collapsed.
                .searchable(text: $query, isPresented: $isSearching, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search")
                .searchedByKeyboard(.messages, isSearching: $isSearching)
                .navigationTitle("Messages")
                .toolbar { ToolbarItem(placement: .topBarTrailing) { ConnectionButton() } }
        } detail: {
            ConversationView(threadID: $0, app: model)
        }
        .blockQuestion(isPresented: Binding { model.blockRequest != nil } set: { if !$0 { model.blockRequest = nil } }, addresses: model.blockRequest ?? [])
        .deleteQuestion($deletion)
        .sheet(item: $model.exportRequest) { ExportView(thread: $0) }
        .sheet(isPresented: $model.isComposing) { NewMessageView().softEdges() }
        .onAppear {
            if LaunchOptions.current.screen == .newMessage { model.isComposing = true }
        }
    }

    @ViewBuilder private var content: some View {
        if model.isStoreBroken {
            EmptyStateView(
                systemImage: "exclamationmark.triangle",
                title: "Messages can’t be opened",
                message: "The messages on this iPhone can’t be read right now. Nothing is lost: they are on your Android phone. Restart this iPhone if it stays like this."
            )
        } else if model.isLoading {
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if model.threads.isEmpty {
            EmptyStateView(
                systemImage: "message",
                title: "No messages yet",
                message: "Texts sent to your Android phone’s number will show up here."
            )
        } else {
            list
        }
    }

    private var list: some View {
        @Bindable var model = model
        return List(selection: $model.messagesPath.selection(isWide: isWide)) {
            if trimmedQuery.isEmpty, AirplaneNotice.isShown(model) { AirplaneNotice().noticeRow() }
            if trimmedQuery.isEmpty, !model.pinnedThreads.isEmpty {
                PinnedStrip(threads: model.pinnedThreads, deletion: $deletion)
                    .listRowInsets(EdgeInsets(top: Spacing.s, leading: 0, bottom: Spacing.l, trailing: 0))
                    .listRowSeparator(.hidden)
            }
            ForEach(trimmedQuery.isEmpty ? model.threads.filter { !$0.isPinned } : results) { thread in
                NavigationLink(value: thread.id) {
                    ThreadRow(thread: thread)
                }
                .navigationLinkIndicatorVisibility(.hidden)
                .listRowInsets(EdgeInsets(top: Spacing.s, leading: 0, bottom: Spacing.s, trailing: Spacing.screen))
                .alignmentGuide(.listRowSeparatorLeading) { _ in ThreadRow.textLeading }
                .swipeActions(edge: .leading) {
                    Button(thread.unreadCount > 0 ? "Read" : "Unread", systemImage: thread.unreadCount > 0 ? "message.fill" : "message.badge.fill") { model.toggleRead(thread) }
                        .tint(Palette.textSecondary)
                    Button(thread.isPinned ? "Unpin" : "Pin", systemImage: thread.isPinned ? "pin.slash.fill" : "pin.fill") { model.togglePinned(thread) }
                        .tint(Palette.textTertiary)
                }
                .swipeActions {
                    // Without the role: the row must not go before the question is answered.
                    Button("Delete", systemImage: "trash.fill") { deletion = .thread(thread) }
                        .tint(Palette.dangerFill)
                    Button(thread.isMuted ? "Unmute" : "Mute", systemImage: thread.isMuted ? "bell.fill" : "bell.slash.fill") { model.toggleMuted(thread) }
                        .tint(Palette.textSecondary)
                }
                .contextMenu { ThreadMenu(thread: thread, deletion: $deletion) }
            }
            if trimmedQuery.isEmpty, model.hasMoreThreads {
                // Reaching the end loads the next conversations.
                Color.clear.frame(height: 1).listRowSeparator(.hidden).onAppear { model.loadMoreThreads() }
            }
        }
        .listStyle(.plain)
        .overlay {
            if !trimmedQuery.isEmpty, results.isEmpty { ContentUnavailableView.search(text: trimmedQuery) }
        }
        .task(id: SearchKey(query: trimmedQuery, threads: model.threads)) {
            guard !trimmedQuery.isEmpty else {
                results = []
                return
            }
            try? await Task.sleep(for: .milliseconds(200))
            guard !Task.isCancelled else { return }
            let found = await model.search(trimmedQuery)
            if !Task.isCancelled { results = found }
        }
    }
}

/// Searches again when the text or the conversations change.
private struct SearchKey: Equatable {
    let query: String
    let threads: [MessageThread]
}

private struct ThreadMenu: View {
    let thread: MessageThread
    @Binding var deletion: DeleteRequest?
    @Environment(AppModel.self) private var model

    var body: some View {
        Button(thread.isPinned ? "Unpin" : "Pin", systemImage: thread.isPinned ? "pin.slash" : "pin") { model.togglePinned(thread) }
        Button(thread.unreadCount > 0 ? "Mark as Read" : "Mark as Unread", systemImage: thread.unreadCount > 0 ? "message" : "message.badge") { model.toggleRead(thread) }
        Button(thread.isMuted ? "Unmute" : "Mute", systemImage: thread.isMuted ? "bell" : "bell.slash") { model.toggleMuted(thread) }
        if thread.canReply {
            Button("Call", systemImage: "phone") { model.placeCall(to: thread.address, sim: model.wantedSim(for: thread.address) ?? thread.sim) }
        }
        if !thread.isGroup, !thread.address.isEmpty {
            if model.isBlocked([thread.address]) {
                Button("Unblock", systemImage: "hand.raised.slash") { model.unblock([thread.address]) }
            } else {
                Button("Block", systemImage: "hand.raised", role: .destructive) { model.blockRequest = [thread.address] }
            }
        }
        Button("Export…", systemImage: "square.and.arrow.up") { model.exportRequest = thread }
        Button("Delete", systemImage: "trash", role: .destructive) { deletion = .thread(thread) }
    }
}

/// Pinned conversations as large avatars.
private struct PinnedStrip: View {
    let threads: [MessageThread]
    @Binding var deletion: DeleteRequest?
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.isWide) private var isWide

    var body: some View {
        if typeSize.isAccessibilitySize {
            VStack(spacing: Spacing.l) {
                ForEach(threads) { thread in
                    Button { model.messagesPath = [thread.id] } label: { ThreadRow(thread: thread) }
                        .buttonStyle(.plain)
                        .contextMenu { ThreadMenu(thread: thread, deletion: $deletion) }
                }
            }
            .padding(.horizontal, Spacing.screen)
        } else {
            HStack(alignment: .top, spacing: 0) {
                ForEach(threads.prefix(3)) { thread in
                    Button { model.messagesPath = [thread.id] } label: { item(thread).background { chosen(thread) } }
                        .buttonStyle(PressScaleStyle())
                        .contextMenu { ThreadMenu(thread: thread, deletion: $deletion) }
                        .frame(maxWidth: .infinity)
                }
            }
            .padding(.horizontal, Spacing.s)
        }
    }

    /// As a chosen row of the list is marked.
    @ViewBuilder private func chosen(_ thread: MessageThread) -> some View {
        if isWide, model.messagesPath.first == thread.id { RoundedRectangle.card(Radius.l).fill(Palette.surfaceMuted).padding(-Spacing.s) }
    }

    private func item(_ thread: MessageThread) -> some View {
        VStack(spacing: Spacing.s) {
            AvatarView(name: thread.displayName, kind: thread.avatarKind, size: 88, contact: thread.contact)
            HStack(spacing: Spacing.xs) {
                if thread.unreadCount > 0 { UnreadDot() }
                Text(verbatim: firstName(thread))
                    .font(.subheadline)
                    .foregroundStyle(thread.unreadCount > 0 ? Palette.textPrimary : Palette.textSecondary)
                    .lineLimit(1)
                if let sim = thread.sim { SimBadge(slot: sim, tint: Palette.textTertiary) }
                if thread.isMuted { MutedMark() }
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: thread.displayName))
        .accessibilityValue(thread.unreadCount > 0 ? Text("\(thread.unreadCount) unread") : Text(verbatim: ""))
    }

    private func firstName(_ thread: MessageThread) -> String {
        guard thread.contact != nil else { return thread.displayName }
        return thread.displayName.split(separator: " ").first.map(String.init) ?? thread.displayName
    }
}

private struct UnreadDot: View {
    var body: some View { Circle().fill(Palette.brandFill).frame(width: 10, height: 10) }
}

private struct MutedMark: View {
    var body: some View {
        Image(systemName: "bell.slash.fill").font(.footnote).foregroundStyle(Palette.textTertiary).accessibilityLabel(Text("Notifications are off"))
    }
}

struct ThreadRow: View {
    let thread: MessageThread
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.isWide) private var isWide

    /// The column of the dot, the picture, and the space after it.
    nonisolated private static let dotColumn: CGFloat = 26
    nonisolated static let textLeading: CGFloat = dotColumn + Size.avatarRow + Spacing.m

    private var isUnread: Bool { thread.unreadCount > 0 }

    var body: some View {
        HStack(spacing: 0) {
            Group { if isUnread { UnreadDot() } else { Color.clear } }.frame(width: Self.dotColumn, height: 10)
            AvatarView(name: thread.displayName, kind: thread.avatarKind, contact: thread.contact)
                .padding(.trailing, Spacing.m)
            VStack(alignment: .leading, spacing: 1) {
                if typeSize.isAccessibilitySize {
                    name
                    meta
                } else {
                    HStack(alignment: .firstTextBaseline, spacing: Spacing.s) {
                        name
                        Spacer(minLength: Spacing.s)
                        meta
                    }
                }
                preview
                    .frame(maxWidth: .infinity, minHeight: typeSize.isAccessibilitySize ? nil : 40, alignment: .topLeading)
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityValue(isUnread ? Text("\(thread.unreadCount) unread") : Text(verbatim: ""))
    }

    @ViewBuilder private var name: some View {
        Group {
            if thread.avatarKind == .unknown {
                PhoneNumberText(number: thread.address)
            } else {
                Text(verbatim: thread.displayName)
            }
        }
        .font(.headline)
        .foregroundStyle(Palette.textPrimary)
        .lineLimit(typeSize.isAccessibilitySize ? 2 : 1)
    }

    private var meta: some View {
        HStack(spacing: Spacing.xs + 2) {
            if thread.isMuted { MutedMark() }
            if let sim = thread.sim { SimBadge(slot: sim, tint: Palette.textTertiary) }
            ListDateText(date: thread.lastDate)
            // Beside its page a row leads nowhere.
            if !typeSize.isAccessibilitySize, !isWide {
                Image(systemName: "chevron.forward")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(Palette.textTertiary.opacity(0.6))
                    .accessibilityHidden(true)
            }
        }
        .font(.subheadline)
        .foregroundStyle(Palette.textSecondary)
        .fixedSize()
    }

    private var preview: some View {
        let message = thread.lastMessage
        let text = message?.preview.replacingOccurrences(of: "\n", with: " ") ?? ""
        return HStack(alignment: .firstTextBaseline, spacing: Spacing.xs) {
            if message?.status.isFailure == true {
                Image(systemName: "exclamationmark.circle.fill")
                    .foregroundStyle(Palette.danger)
                    .accessibilityLabel(Text("Not sent"))
            }
            Text(verbatim: text)
                .multilineTextAlignment(.leading)
        }
        .font(.subheadline)
        .foregroundStyle(Palette.textSecondary)
        .lineLimit(typeSize.isAccessibilitySize ? 4 : 2)
        .accessibilityLabel(message?.direction == .outgoing ? Text("You: \(text)") : Text(verbatim: text))
    }
}
