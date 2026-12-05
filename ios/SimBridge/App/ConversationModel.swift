import SwiftUI

/// A window of one conversation. It holds a limited number of messages however long the conversation is: loading
/// older ones lets go of the newest, and scrolling back down reads them again.
@Observable
final class ConversationModel {
    static let pageSize = 40
    static let maximum = 120
    /// While it scrolls.
    static let limit = 320

    let threadID: UUID
    private(set) var thread: MessageThread?
    private(set) var messages: [Message] = []
    /// Older messages exist here or on the phone.
    private(set) var hasOlder = false
    /// The window does not reach the newest message.
    private(set) var hasNewer = false
    private(set) var isLoadingOlder = false
    private(set) var isLoaded = false

    @ObservationIgnored private let app: AppModel
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    @ObservationIgnored private var needsRefresh = false
    /// Grows when the window moves.
    @ObservationIgnored private var moves = 0
    /// The phone's history was asked to its end, or cannot be asked now.
    @ObservationIgnored private var phoneHasOlder = true

    init(threadID: UUID, app: AppModel) {
        self.threadID = threadID
        self.app = app
        thread = app.thread(threadID)
    }

    func refresh() {
        guard refreshTask == nil else {
            needsRefresh = true
            return
        }
        refreshTask = Task { [weak self] in
            await self?.reload()
            self?.refreshTask = nil
            if self?.needsRefresh == true {
                self?.needsRefresh = false
                self?.refresh()
            }
        }
    }

    private func reload() async {
        let store = await app.controller.openedStore()
        guard let snapshot = try? await store.thread(id: threadID) else {
            thread = nil
            return
        }
        thread = app.makeThread(snapshot)
        let page: MessagePage?
        let before = moves
        if let first = messages.first?.cursor {
            // What is on the screen, and everything newer if the end was on the screen.
            page = try? await store.newer(in: threadID, from: first, limit: hasNewer ? messages.count : max(messages.count, Self.maximum) + Self.pageSize)
            if app.controller.status.transport != nil, canAskPhone(snapshot) { hasOlder = true }
        } else {
            page = try? await store.latest(in: threadID, limit: Self.pageSize)
            if let page { hasOlder = page.hasOlder || canAskPhone(snapshot) }
        }
        guard let page else { return }
        guard before == moves else {
            // Scrolled meanwhile: what was read is the window of before, and would take back what was loaded.
            needsRefresh = true
            return
        }
        if !hasNewer, page.hasNewer, !messages.isEmpty {
            // Many new messages at once: start again at the end.
            await showLatest()
        } else {
            let size = max(messages.count, Self.maximum)
            if page.messages.count > size { hasOlder = true }
            apply(page.messages.suffix(size), hasNewer: page.hasNewer)
        }
        isLoaded = true
    }

    private func make(_ snapshot: MessageSnapshot) -> Message { app.makeMessage(snapshot, isInGroup: thread?.isGroup == true) }

    private func canAskPhone(_ snapshot: ThreadSnapshot) -> Bool {
        phoneHasOlder && !snapshot.isComplete && snapshot.phoneThreadID != 0
    }

    private func apply(_ snapshots: some Sequence<MessageSnapshot>, hasNewer: Bool) {
        let new = snapshots.map(make)
        self.hasNewer = hasNewer
        guard new != messages else { return }
        if isLoaded { withMotion(Motion.snappy) { messages = new } } else { messages = new }
    }

    /// Goes to the end, after sending or when asked to.
    func showLatest() async {
        let store = await app.controller.openedStore()
        guard let page = try? await store.latest(in: threadID, limit: Self.pageSize) else { return }
        moves += 1
        hasOlder = true
        hasNewer = false
        messages = page.messages.map(make)
    }

    /// True when messages were added.
    func loadOlder() async -> Bool {
        guard isLoaded, hasOlder, !isLoadingOlder, let first = messages.first, let cursor = first.cursor else { return false }
        isLoadingOlder = true
        defer { isLoadingOlder = false }
        let store = await app.controller.openedStore()
        guard var page = try? await store.older(in: threadID, than: cursor, limit: Self.pageSize) else { return false }
        if page.messages.count < Self.pageSize, phoneHasOlder {
            phoneHasOlder = await app.controller.loadOlder(threadID)
            if let again = try? await store.older(in: threadID, than: cursor, limit: Self.pageSize) { page = again }
        }
        guard messages.first?.id == first.id else { return false }
        let isConnected = app.controller.status.transport != nil
        hasOlder = page.hasOlder || (phoneHasOlder && isConnected && !page.messages.isEmpty)
        guard !page.messages.isEmpty else { return false }
        var window = page.messages.map(make) + messages
        if window.count > Self.maximum {
            window.removeLast(window.count - Self.maximum)
            hasNewer = true
        }
        moves += 1
        messages = window
        return true
    }

    /// True when messages were added. Nothing is let go of at the other end: that moves what is on the screen, so it waits for
    /// `trimOlder()`, when nothing scrolls.
    func loadNewer() async -> Bool {
        guard isLoaded, hasNewer, let last = messages.last, let cursor = last.cursor else { return false }
        let store = await app.controller.openedStore()
        guard let page = try? await store.newer(in: threadID, from: cursor, limit: Self.pageSize + 1), messages.last?.id == last.id else { return false }
        hasNewer = page.hasNewer
        moves += 1
        messages += page.messages.dropFirst().map(make)
        // Scrolled without a stop through a very long conversation.
        if messages.count > Self.limit { trimOlder() }
        return true
    }

    /// Lets go of the oldest, except those from `first` on.
    func trimOlder(keeping first: Message.ID? = nil) {
        var surplus = messages.count - Self.maximum
        if let first, let index = messages.firstIndex(where: { $0.id == first }) { surplus = min(surplus, index) }
        guard surplus > 0 else { return }
        moves += 1
        hasOlder = true
        messages.removeFirst(surplus)
    }
}
