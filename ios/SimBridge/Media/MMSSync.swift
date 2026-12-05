import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// The MMS of the phone (mms.md): pulled on every new session, pushed from then on. Nothing is written back, and nothing here logs.
final class MMSSync {
    private static let key = "mmsSyncedThrough"
    static let firstLimit = 100
    static let limit = 50
    /// The row may have come later than its date.
    static let overlapMs = 10 * 60 * 1000
    /// A bound against a phone that never ends.
    private static let pages = 400

    private let link: any LinkService
    private let store: () async -> MessageStore?
    private let apply: (MessageStore.MMSResult) async -> Void
    /// Which of these senders are blocked.
    var asides: (Set<String>) async -> Set<String> = { _ in [] }
    private var task: Task<Void, Never>?
    /// The phone does not know it yet, or may not read them.
    private(set) var isUnavailable = false

    init(link: any LinkService, store: @escaping () async -> MessageStore?, apply: @escaping (MessageStore.MMSResult) async -> Void) {
        self.link = link
        self.store = store
        self.apply = apply
    }

    func opened(_ session: UInt64) {
        let before = task
        before?.cancel()
        task = Task {
            await before?.value
            guard !Task.isCancelled else { return }
            await BackgroundTime.run("mms") { await pull(session) }
        }
    }

    func reset() {
        task?.cancel()
        task = nil
    }

    private func pull(_ session: UInt64) async {
        guard let store = await store() else { return }
        let synced = (try? await store.value(Self.key)).flatMap { $0 }.flatMap { Int(String(decoding: $0, as: UTF8.self)) }
        let since = synced.map { max(0, $0 - Self.overlapMs) } ?? 0
        var before = 0, newest = synced ?? 0, count = 0
        for _ in 0..<Self.pages where !Task.isCancelled {
            var envelope = SBEnvelope()
            envelope.mmsSyncRequest.sinceDateMs = UInt64(since)
            envelope.mmsSyncRequest.beforeDateMs = UInt64(before)
            envelope.mmsSyncRequest.limit = UInt32(synced == nil ? Self.firstLimit : Self.limit)
            let page: SBMmsPage
            do {
                guard case .mmsPage(let answer) = try await link.request(envelope, on: session, timeout: .seconds(30)).payload else { return }
                page = answer
                isUnavailable = false
            } catch LinkError.remote {
                return isUnavailable = true
            } catch {
                return
            }
            let list = page.messages.compactMap(PhoneMMS.init)
            guard let result = try? await store.addMMS(list, isNews: false, reading: nil) else { return }
            await apply(result)
            count += list.count
            newest = max(newest, list.map(\.dateMs).max() ?? 0)
            guard page.hasMore_p, let oldest = list.map(\.dateMs).min(), before == 0 || oldest < before else { break }
            // The first time only the newest.
            if synced == nil, count >= Self.firstLimit { break }
            before = oldest
        }
        guard !Task.isCancelled else { return }
        try? await store.setValue(Data(String(newest).utf8), Self.key)
    }

    /// What the phone pushes. Throws when it could not be stored: then it must not be acknowledged.
    func ingest(_ page: SBMmsPage, reading: UUID?) async throws {
        guard let store = await store() else { throw CancellationError() }
        let list = page.messages.prefix(200).compactMap(PhoneMMS.init)
        let asides = await asides(Set(list.filter { !$0.isGroup && !$0.isOutgoing }.map(\.sender)))
        await apply(try await store.addMMS(list, isNews: true, reading: reading, asides: asides))
    }
}
