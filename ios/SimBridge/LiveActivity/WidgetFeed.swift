import Foundation
import WidgetKit

/// Keeps the widgets' file true. Writes only what changed, because iOS redraws the widgets of an app in the background only so often.
final class WidgetFeed {
    struct Timing: Sendable {
        /// Several changes at once are one.
        var change: Duration = .seconds(1)
        /// A connection that comes back at once is no news.
        var loss: Duration = .seconds(8)
        /// How old the file may get while nothing changes.
        var refresh: TimeInterval = 1800
    }

    struct Input: Equatable {
        /// Nil: not known yet (locked since the restart).
        var isPaired: Bool?
        var isConnected: Bool
        /// Nil: not read yet.
        var messages: Messages?

        struct Messages: Equatable {
            var unread: Int
            var latest: Date?
            var items: [GlanceData.Item]
            var hidesContent: Bool
        }
    }

    private let file: GlanceFile
    private let timing: Timing
    private let now: () -> Date
    private let reload: () -> Void
    private var written: GlanceData?
    private var isRead = false
    private var wanted: Input?
    private var pending: Task<Void, Never>?
    private var isWaitingForLoss = false

    init(
        file: GlanceFile, timing: Timing = Timing(), now: @escaping () -> Date = { .now },
        reload: @escaping () -> Void = { WidgetCenter.shared.reloadAllTimelines() }
    ) {
        self.file = file
        self.timing = timing
        self.now = now
        self.reload = reload
    }

    func update(_ input: Input) {
        wanted = input
        guard let isPaired = input.isPaired else { return cancel() }
        guard isPaired else {
            cancel()
            return erase()
        }
        readOnce()
        guard let next = next(input) else { return cancel() }
        let isLoss = written?.isConnected == true && !next.isConnected
        // What waits already takes the newest input with it.
        if pending != nil, isLoss || !isWaitingForLoss { return }
        cancel()
        isWaitingForLoss = isLoss
        let pause = isLoss ? timing.loss : timing.change
        pending = Task { [weak self] in
            // Long enough to see whether the connection stays away, also in the background.
            await BackgroundTime.run("widgets") { try? await Task.sleep(for: pause) }
            guard !Task.isCancelled else { return }
            self?.write()
        }
    }

    /// The process ends: nobody looks for the phone any more.
    func terminate() {
        cancel()
        guard var last = written, last.isConnected else { return }
        last.isConnected = false
        last.since = now()
        store(last)
    }

    private func cancel() {
        pending?.cancel()
        pending = nil
    }

    private func readOnce() {
        guard !isRead else { return }
        isRead = true
        written = file.read()
    }

    private func write() {
        pending = nil
        guard let wanted, wanted.isPaired == true, let next = next(wanted) else { return }
        store(next)
    }

    private func store(_ data: GlanceData) {
        guard file.write(data) else { return }
        written = data
        reload()
    }

    private func erase() {
        written = nil
        isRead = true
        if file.erase() { reload() }
    }

    /// Nil when the file says it already.
    private func next(_ input: Input) -> GlanceData? {
        guard let messages = input.messages ?? written.map({ .init(unread: $0.unread, latest: $0.latest, items: $0.items, hidesContent: $0.hidesContent) }) else { return nil }
        let now = now()
        let isSame = written?.isConnected == input.isConnected
        var next = GlanceData(
            isConnected: input.isConnected, since: isSame ? written?.since ?? now : now, checkedAt: now, unread: messages.unread,
            latest: messages.latest, items: messages.items, hidesContent: messages.hidesContent
        )
        guard let written, now.timeIntervalSince(written.checkedAt) < timing.refresh else { return next }
        next.checkedAt = written.checkedAt
        guard next != written else { return nil }
        next.checkedAt = now
        return next
    }
}

extension WidgetFeed.Input.Messages {
    /// The newest conversations. Without previews only how many messages there are.
    init(_ threads: [MessageThread], unread: Int, showsPreviews: Bool) {
        let newest = threads.filter { $0.lastMessage != nil }.sorted { $0.lastDate > $1.lastDate }
        self.unread = unread
        latest = newest.first?.lastDate
        hidesContent = !showsPreviews
        items = showsPreviews ? newest.prefix(GlanceData.maximumItems).map { GlanceData.Item($0) } : []
    }
}

extension GlanceData.Item {
    init(_ thread: MessageThread) {
        let text = thread.lastMessage?.preview ?? ""
        self.init(
            id: thread.id, name: thread.displayName, isNumber: thread.contact == nil && !thread.isGroup && !thread.address.contains(where: \.isLetter),
            text: String(text.split(whereSeparator: \.isNewline).joined(separator: " ").prefix(GlanceData.maximumText)),
            date: thread.lastDate, isOutgoing: thread.lastMessage?.direction == .outgoing, isUnread: thread.unreadCount > 0
        )
    }
}
