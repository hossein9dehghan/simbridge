import Foundation
import SwiftData
import Testing
@testable import SimBridge

@Suite(.timeLimit(.minutes(2)))
struct StoreTests {
    private func notice(_ received: MessageStore.Received) -> IncomingNotice? {
        if case .announce(let notice) = received { notice } else { nil }
    }

    // MARK: Incoming

    @Test func storesANewMessageAsUnread() async throws {
        let store = try await MessageStore.inMemory()
        let new = notice(try await store.receive(phoneSMS(1, "hello"), reading: nil))
        #expect(new?.text == "hello" && new?.address == "+15550100")
        let thread = try #require(try await store.onlyThread())
        #expect(thread.unreadCount == 1 && thread.lastText == "hello" && thread.phoneThreadID == 7)
        #expect(try await store.unreadCount() == 1)
    }

    @Test func aRepeatIsNotStoredOrAnnouncedTwice() async throws {
        let store = try await MessageStore.inMemory()
        let first = try #require(notice(try await store.receive(phoneSMS(1), reading: nil)))
        try await store.markAnnounced(first.messageID)
        #expect(try await store.receive(phoneSMS(1), reading: nil) == .known(threadID: first.threadID))
        #expect(try await store.texts(first.threadID).count == 1)
        #expect(try await store.unreadCount() == 1)
    }

    /// The app ended between storing and notifying: the repeat must still be announced, as the same message.
    @Test func aRepeatThatWasNeverAnnouncedIsAnnounced() async throws {
        let store = try await MessageStore.inMemory()
        let first = notice(try await store.receive(phoneSMS(1), reading: nil))
        let second = notice(try await store.receive(phoneSMS(1), reading: nil))
        #expect(first != nil && first == second)
        #expect(try await store.unreadCount() == 1)
    }

    @Test func anIdThatAndroidUsedAgainIsANewMessage() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.receive(phoneSMS(5, "old", at: 1000), reading: nil)
        _ = try await store.receive(phoneSMS(5, "new", at: 2000), reading: nil)
        let thread = try #require(try await store.onlyThread())
        #expect(try await store.texts(thread.id) == ["old", "new"])
    }

    @Test func messagesWithoutAnIdAreComparedByContent() async throws {
        let store = try await MessageStore.inMemory()
        let a = try #require(notice(try await store.receive(phoneSMS(0, "one"), reading: nil)))
        try await store.markAnnounced(a.messageID)
        _ = try await store.receive(phoneSMS(0, "one"), reading: nil)
        _ = try await store.receive(phoneSMS(0, "two"), reading: nil)
        _ = try await store.receive(phoneSMS(0, "one", from: "+15550999"), reading: nil)
        #expect(try await store.texts(a.threadID) == ["one", "two"])
        #expect(try await store.threads(limit: 10).count == 2)
    }

    @Test func historyIsNeverUnreadButAPushOfItIs() async throws {
        let store = try await MessageStore.inMemory()
        let result = try await store.addHistory([phoneSMS(1, "old", at: 1000), phoneSMS(2, "new", at: 2000)])
        #expect(result.added == 2)
        #expect(try await store.unreadCount() == 0)
        #expect(notice(try await store.receive(phoneSMS(2, "new", at: 2000), reading: nil)) != nil)
        #expect(try await store.unreadCount() == 1)
        #expect(try await store.addHistory([phoneSMS(2, "new", at: 2000)]).known == 1)
        #expect(try await store.unreadCount() == 1)
    }

    @Test func aMessageInTheOpenConversationIsRead() async throws {
        let store = try await MessageStore.inMemory()
        let thread = try await store.openThread("+15550100")
        #expect(notice(try await store.receive(phoneSMS(1), reading: thread))?.threadID == thread)
        #expect(try await store.unreadCount() == 0)
        _ = try await store.receive(phoneSMS(2, at: 2), reading: UUID())
        #expect(try await store.unreadCount() == 1)
        #expect(try await store.markRead(thread))
        #expect(try await store.markRead(thread) == false)
        #expect(try await store.unreadCount() == 0)
        try await store.markUnread(thread)
        #expect(try await store.thread(id: thread)?.unreadCount == 1)
    }

    @Test func notationsOfANumberShareAConversation() async throws {
        let store = try await MessageStore.inMemory()
        let thread = try await store.openThread("0912 555 0132")
        _ = try await store.receive(phoneSMS(1, from: "+989125550132"), reading: nil)
        _ = try await store.receive(phoneSMS(2, from: "۰۹۱۲۵۵۵۰۱۳۲", at: 2), reading: nil)
        _ = try await store.receive(phoneSMS(3, from: "+449125550132", at: 3, thread: 8), reading: nil)
        #expect(try await store.texts(thread).count == 2)
        #expect(try await store.threads(limit: 10).count == 2)
    }

    // MARK: Sending

    private func outgoing(_ store: MessageStore, _ text: String = "hi") async throws -> (thread: UUID, id: UUID, job: OutgoingJob) {
        let thread = try await store.openThread("+15550100")
        let id = try #require(try await store.addOutgoing(text, in: thread, subscriptionID: 2, now: Date(timeIntervalSince1970: 1_800_000_000)))
        let job = try #require(try await store.beginAttempt(id, now: .now))
        return (thread, id, job)
    }

    private func status(_ store: MessageStore, _ thread: UUID) async throws -> [MessageStatus] { try await store.all(thread).map(\.status) }

    @Test func theStatusMovesOnlyForward() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, _, job) = try await outgoing(store)
        #expect(job.subscriptionID == 2 && job.address == "+15550100")
        #expect(try await store.applyStatus(clientID: job.clientID, phoneID: 0, status: .sending) == thread)
        #expect(try await status(store, thread) == [.sending])
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: .delivered)
        for late in [MessageStatus.sent, .sending, .failed] { _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: late) }
        #expect(try await status(store, thread) == [.delivered])
        #expect(try await store.thread(id: thread)?.lastStatus == .delivered)
        #expect(try await store.applyStatus(clientID: "unknown", phoneID: 1, status: .sent) == nil)
        #expect(try await store.applyStatus(clientID: "", phoneID: 1, status: .sent) == nil)
    }

    @Test func aRetryAfterTheModemFailedGetsANewId() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, id, job) = try await outgoing(store)
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: .failed)
        let again = try #require(try await store.beginAttempt(id, now: .now))
        #expect(again.clientID != job.clientID)
        #expect(try await status(store, thread) == [.sending])
        // Late reports about the first attempt change nothing, and its row in the phone's history stays out.
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: .delivered)
        _ = try await store.addHistory([phoneSMS(9, "hi", at: 1_800_000_000_500, isOutgoing: true, status: .failed)])
        #expect(try await status(store, thread) == [.sending])
        _ = try await store.applyStatus(clientID: again.clientID, phoneID: 10, status: .sent)
        _ = try await store.addHistory([phoneSMS(9, "hi", at: 1_800_000_000_500, isOutgoing: true, status: .failed), phoneSMS(10, "hi", at: 1_800_000_001_000, isOutgoing: true, status: .sent)])
        #expect(try await status(store, thread) == [.sent])
    }

    @Test func aRetryWithoutAnAnswerKeepsItsIdSoNothingIsSentTwice() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, id, job) = try await outgoing(store)
        #expect(try await store.markFailed(id, clientID: job.clientID, isUnconfirmed: true) == thread)
        #expect(try await store.all(thread).first?.isUnconfirmed == true)
        #expect(try await store.beginAttempt(id, now: .now)?.clientID == job.clientID)
        // The phone reports after we gave up.
        _ = try await store.markFailed(id, clientID: job.clientID, isUnconfirmed: true)
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 3, status: .sent)
        #expect(try await status(store, thread) == [.sent])
        #expect(try await store.all(thread).first?.isUnconfirmed == false)
        #expect(try await store.beginAttempt(id, now: .now) == nil)
    }

    @Test func givingUpDoesNotOverruleThePhone() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, id, job) = try await outgoing(store)
        try await store.markAccepted(id, clientID: job.clientID)
        #expect(try await store.markFailed(id, clientID: job.clientID, isUnconfirmed: true) == nil)
        #expect(try await status(store, thread) == [.sending])
        #expect(try await store.interrupted().isEmpty)
    }

    @Test func interruptedMessagesAreFound() async throws {
        let store = try await MessageStore.inMemory()
        let (_, id, job) = try await outgoing(store)
        let found = try await store.interrupted()
        #expect(found.map(\.id) == [id] && found.map(\.clientID) == [job.clientID])
    }

    @Test func thePhonesCopyOfASentMessageIsNotASecondMessage() async throws {
        // Report first, history later.
        let store = try await MessageStore.inMemory()
        let (thread, _, job) = try await outgoing(store)
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: .sent)
        _ = try await store.addHistory([phoneSMS(9, "hi", at: 1_800_000_090_000, isOutgoing: true, status: .sent)])
        #expect(try await store.texts(thread) == ["hi"])
        #expect(try await store.all(thread).first?.date == Date(timeIntervalSince1970: 1_800_000_090))

        // History first, while there is no report yet.
        let other = try await MessageStore.inMemory()
        let (thread2, _, job2) = try await outgoing(other)
        _ = try await other.addHistory([phoneSMS(9, "hi", at: 1_800_000_002_000, isOutgoing: true, status: .sent)])
        _ = try await other.applyStatus(clientID: job2.clientID, phoneID: 9, status: .delivered)
        #expect(try await other.texts(thread2) == ["hi"])
        #expect(try await status(other, thread2) == [.delivered])
    }

    @Test func aCopyThatCouldNotBeMatchedIsMergedByTheReport() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, _, job) = try await outgoing(store)
        // An hour apart: the clocks differ, so it is not recognized at first.
        _ = try await store.addHistory([phoneSMS(9, "hi", at: 1_800_003_600_000, isOutgoing: true, status: .sent)])
        #expect(try await store.texts(thread).count == 2)
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 9, status: .sent)
        #expect(try await store.texts(thread) == ["hi"])
    }

    @Test func theSameTextSentTwiceStaysTwo() async throws {
        let store = try await MessageStore.inMemory()
        let (thread, _, first) = try await outgoing(store)
        let (_, _, second) = try await outgoing(store)
        _ = try await store.applyStatus(clientID: first.clientID, phoneID: 9, status: .sent)
        _ = try await store.applyStatus(clientID: second.clientID, phoneID: 10, status: .sent)
        _ = try await store.addHistory([
            phoneSMS(10, "hi", at: 1_800_000_002_000, isOutgoing: true, status: .sent),
            phoneSMS(9, "hi", at: 1_800_000_001_000, isOutgoing: true, status: .sent),
            phoneSMS(8, "hi", at: 1_700_000_001_000, isOutgoing: true, status: .sent),
        ])
        #expect(try await store.texts(thread).count == 3)
    }

    @Test func anAnswerIsNeverAboveTheMessageItAnswers() async throws {
        let store = try await MessageStore.inMemory()
        // The phone's clock is an hour ahead.
        _ = try await store.receive(phoneSMS(1, "question", at: 1_800_003_600_000), reading: nil)
        let (thread, _, _) = try await outgoing(store, "answer")
        #expect(try await store.texts(thread) == ["question", "answer"])
    }

    @Test func thePhonesOwnFailedMessageIsCopiedForARetry() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.addHistory([phoneSMS(4, "lost", isOutgoing: true, status: .failed)])
        let thread = try #require(try await store.onlyThread())
        let id = try #require(try await store.all(thread.id).first?.id)
        #expect(try await store.beginAttempt(id, now: .now) == nil)
        let copy = try #require(try await store.copyForRetry(id, now: .now))
        #expect(try await store.beginAttempt(copy, now: .now)?.text == "lost")
        #expect(try await store.copyForRetry(copy, now: .now) == nil)
    }

    // MARK: Deleting

    @Test func aDeletedConversationDoesNotComeBackFromThePhone() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.addHistory([phoneSMS(1, "a", at: 1000), phoneSMS(2, "b", at: 2000)])
        let (thread, _, job) = try await outgoing(store, "c")
        _ = try await store.applyStatus(clientID: job.clientID, phoneID: 3, status: .sent)
        try await store.deleteThread(thread)
        #expect(try await store.threads(limit: 10).isEmpty)
        _ = try await store.addHistory([
            phoneSMS(1, "a", at: 1000), phoneSMS(2, "b", at: 2000), phoneSMS(0x99, "older", at: 500),
            phoneSMS(3, "c", at: 1_800_000_000_900, isOutgoing: true, status: .sent),
        ])
        #expect(try await store.threads(limit: 10).isEmpty)
        #expect(try await store.receive(phoneSMS(2, "b", at: 2000), reading: nil) == .known(threadID: thread))
        // A new message starts it again, also one with an older date (a wrong clock must not lose a text).
        _ = try await store.receive(phoneSMS(4, "new", at: 1500), reading: nil)
        #expect(try await store.texts(thread) == ["new"])
        #expect(try await store.search("b").isEmpty)
    }

    @Test func eraseAllLeavesNothing() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.receive(phoneSMS(1), reading: nil)
        try await store.setValue(Data([1]), "phone")
        try await store.eraseAll()
        #expect(try await store.threads(limit: 10).isEmpty)
        #expect(try await store.value("phone") == nil)
        #expect(try await store.unreadCount() == 0)
        if case .announce = try await store.receive(phoneSMS(1), reading: nil) {} else { Issue.record("a message after erasing is new") }
    }

    // MARK: Lists and pages

    @Test func theListIsPagedAndPinnedOnesAreAlwaysThere() async throws {
        let store = try await MessageStore.inMemory()
        for index in 1...30 { _ = try await store.receive(phoneSMS(index, from: "+1555\(1_000_000 + index)", at: index * 1000, thread: index), reading: nil) }
        let oldest = try #require(try await store.threads(limit: 100).last)
        try await store.setPinned(true, oldest.id)
        let page = try await store.threads(limit: 5)
        #expect(page.count == 6 && page.first?.id == oldest.id)
        #expect(page.dropFirst().map(\.lastDate) == page.dropFirst().map(\.lastDate).sorted(by: >))
        // An opened but empty conversation is not listed.
        _ = try await store.openThread("+15559999999")
        #expect(try await store.threads(limit: 100).count == 30)
    }

    @Test func pagesCoverEverythingOnceAlsoWithEqualDates() async throws {
        let store = try await MessageStore.inMemory()
        // Five messages per millisecond: every page border falls between equal dates.
        _ = try await store.addHistory((1...203).map { phoneSMS($0, "m\($0)", at: 1000 + $0 / 5) })
        let thread = try #require(try await store.onlyThread()).id
        var page = try await store.latest(in: thread, limit: 17)
        var texts = page.messages.map(\.text)
        while page.hasOlder {
            page = try await store.older(in: thread, than: try #require(page.messages.first).cursor, limit: 17)
            texts = page.messages.map(\.text) + texts
        }
        #expect(texts == (1...203).map { "m\($0)" })
        let first = try await store.newer(in: thread, from: MessageCursor(date: .distantPast, order: 0), limit: 17)
        let next = try await store.newer(in: thread, from: try #require(first.messages.last).cursor, limit: 17)
        #expect(first.messages.map(\.text) == (1...17).map { "m\($0)" } && first.hasNewer)
        #expect(next.messages.map(\.text) == (17...33).map { "m\($0)" })
    }

    @Test func historyContinuesBeforeTheOldestMessage() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.addHistory([phoneSMS(8, at: 8000), phoneSMS(9, at: 9000)])
        let thread = try #require(try await store.onlyThread()).id
        let position = try await store.historyPosition(thread)
        #expect(position?.phoneThreadID == 7 && position?.beforeMs == 8000)
        try await store.markComplete(thread)
        #expect(try await store.historyPosition(thread) == nil)
        let unknown = try await store.openThread("+15550777")
        #expect(try await store.historyPosition(unknown) == nil)
    }

    @Test func searchFindsTextAndNumbers() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.receive(phoneSMS(1, "Dinner on Thursday?"), reading: nil)
        _ = try await store.receive(phoneSMS(2, "سلام دنیا", from: "+989125550132", at: 5), reading: nil)
        #expect(try await store.search("thursday").count == 1)
        #expect(try await store.search("دنیا").count == 1)
        #expect(try await store.search("912 555").count == 1)
        #expect(try await store.search("nothing").isEmpty)
    }

    // MARK: Files

    @Test func messagesSurviveARelaunch() async throws {
        let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let location = StoreLocation(directory: folder)
        do {
            let store = try await MessageStore.open { try location.makeContainer() }
            let received = notice(try await store.receive(phoneSMS(1, "kept"), reading: nil))
            try await store.markAnnounced(try #require(received).messageID)
        }
        let store = try await MessageStore.open { try location.makeContainer() }
        let thread = try #require(try await store.onlyThread())
        #expect(thread.lastText == "kept" && thread.unreadCount == 1)
        #expect(try await store.receive(phoneSMS(1, "kept"), reading: nil) == .known(threadID: thread.id))
        #expect(try folder.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        // The simulator has no Data Protection and does not report the attribute; a device does.
        for file in try FileManager.default.contentsOfDirectory(atPath: folder.path) + [""] {
            let attributes = try FileManager.default.attributesOfItem(atPath: folder.appending(path: file).path)
            if let protection = attributes[.protectionKey] as? FileProtectionType { #expect(protection == .completeUntilFirstUserAuthentication) }
        }
        #expect(StoreLocation.protection == .completeUntilFirstUserAuthentication)
    }

    @Test func aFailedWriteThrowsAndLeavesNothing() async throws {
        let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let location = StoreLocation(directory: folder)
        _ = try await MessageStore.open { try location.makeContainer() }
        let readOnly = try await MessageStore.open {
            try MessageStore.container(ModelConfiguration(url: location.storeURL, allowsSave: false, cloudKitDatabase: .none))
        }
        await #expect(throws: (any Error).self) { try await readOnly.receive(phoneSMS(1), reading: nil) }
        #expect(try await readOnly.threads(limit: 10).isEmpty)
    }

    @Test func theInstallMarkerOutlivesNothingButTheApp() throws {
        let marker = InstallMarker(url: URL.temporaryDirectory.appending(path: UUID().uuidString).appending(path: "installed"))
        #expect(!marker.exists)
        try marker.create()
        #expect(marker.exists)
    }
}

@Suite(.timeLimit(.minutes(2)))
struct AddressTests {
    @Test(arguments: [
        ("+989125550132", "09125550132", true), ("00989125550132", "+98 912 555 0132", true),
        ("۰۹۱۲۵۵۵۰۱۳۲", "+989125550132", true), ("4155550132", "+1 (415) 555-0132", true),
        ("+14155550132", "+444155550132", false), ("+15550100", "+15550101", false),
        ("12345", "12345", true), ("12345", "+98912345", false), ("550132", "+989125550132", false),
        ("MyBank", "mybank", true), ("MyBank", "MyBank2", false), ("09125550132", "09135550132", false),
    ])
    func same(_ a: String, _ b: String, _ expected: Bool) {
        #expect(AddressMatcher.same(a, b) == expected)
        #expect(AddressMatcher.same(b, a) == expected)
    }

    @Test func cleanedIsWhatAndroidAccepts() {
        #expect(AddressMatcher.cleaned("\u{2066}+۹۸ ۹۱۲\u{2069}") == "+98 912")
        #expect(AddressMatcher.cleaned(" 0912،555 ") == "0912555")
        #expect(AddressMatcher.canReply(to: "+98912") && !AddressMatcher.canReply(to: "MyBank") && !AddressMatcher.canReply(to: ""))
    }
}
