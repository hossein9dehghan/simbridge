import Foundation
import SimBridgeLink
import SimBridgeProtocol
import SwiftData
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct LinkControllerTests {
    // MARK: Storing and acknowledging

    @Test func anEventIsAcknowledgedOnlyAfterItIsStored() async throws {
        let gate = AsyncStream<Void>.makeStream()
        let world = World(makeStore: {
            for await _ in gate.stream { break }
            return try await MessageStore.inMemory()
        })
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "locked")
        await aMoment()
        #expect(world.link.acknowledged.isEmpty, "the store is not open yet")
        gate.continuation.yield()
        await eventually("acknowledged") { world.link.acknowledged == [1] }
        #expect(try await world.store().onlyThread()?.lastText == "locked")
    }

    @Test func aFailedWriteIsTriedAgainAndNotAcknowledged() async throws {
        let folder = URL.temporaryDirectory.appending(path: UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: folder) }
        let location = StoreLocation(directory: folder)
        _ = try await MessageStore.open { try location.makeContainer() }
        let world = World(makeStore: {
            try await MessageStore.open { try MessageStore.container(ModelConfiguration(url: location.storeURL, allowsSave: false, cloudKitDatabase: .none)) }
        })
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
        await aMoment()
        await aMoment()
        #expect(world.link.acknowledged.isEmpty)
        #expect(world.notifier.posted.isEmpty)
    }

    @Test func theStoreIsOpenedAgainUntilItWorks() async throws {
        let attempts = Counter()
        let world = World(makeStore: {
            if await attempts.next() == 1 { throw CocoaError(.fileReadNoPermission) }
            return try await MessageStore.inMemory()
        })
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
        await eventually("acknowledged") { world.link.acknowledged == [1] }
        #expect(await attempts.value == 2)
    }

    @Test func everyEventIsStoredInOrderAndAcknowledgedOnce() async throws {
        let world = World()
        world.controller.launch()
        for index in 1...20 { world.link.deliverSMS(UInt64(index), id: Int64(index), from: "+15550100", "m\(index)", dateMs: UInt64(1000 + index)) }
        await eventually("all acknowledged") { world.link.acknowledged.count == 20 }
        #expect(world.link.acknowledged == Array(1...20))
        let store = await world.store()
        let thread = try #require(try await store.onlyThread())
        #expect(try await store.texts(thread.id) == (1...20).map { "m\($0)" })
        await eventually("badge") { world.notifier.badge == 20 }
    }

    @Test func aRepeatAfterARelaunchIsAcknowledgedWithoutASecondNotification() async throws {
        let store = try await MessageStore.inMemory()
        var posted = 0
        for _ in 1...2 {
            let world = World(makeStore: { store })
            world.controller.launch()
            world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
            await eventually("acknowledged") { world.link.acknowledged == [1] }
            posted += world.notifier.posted.count
        }
        #expect(posted == 1)
        #expect(try await store.unreadCount() == 1)
    }

    @Test func theNotificationComesAfterStoringAndBeforeTheAcknowledgement() async throws {
        let world = World()
        var storedFirst = false, acknowledgedLater = false
        world.notifier.onPost = {
            storedFirst = (try? await world.store().onlyThread()) != nil
            acknowledgedLater = world.link.acknowledged.isEmpty
        }
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
        await eventually("acknowledged") { world.link.acknowledged == [1] }
        #expect(storedFirst && acknowledgedLater)
    }

    @Test func withoutNotificationsAMessageIsStillStored() async throws {
        let world = World()
        world.settings.notifiesMessages = false
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
        await eventually("acknowledged") { world.link.acknowledged == [1] }
        #expect(world.notifier.posted.isEmpty)
        #expect(try await world.store().unreadCount() == 1)
    }

    @Test func anEventThisVersionDoesNotKnowIsRefused() async {
        let world = World()
        world.controller.launch()
        world.link.deliver(4) { $0.ping = SBPing() }
        await eventually("answered") { world.link.refused == [4: .unsupported] }
        #expect(world.link.acknowledged.isEmpty)
    }

    // MARK: Sending

    private func send(_ world: World, _ text: String = "hi") async throws -> (UUID, LinkController.SendOutcome) {
        let thread = try await world.store().openThread("+15550100")
        return (thread, await world.controller.send(text, in: thread, subscriptionID: 2))
    }

    private func last(_ world: World, _ thread: UUID) async throws -> MessageSnapshot {
        try #require(try await world.store().all(thread).last)
    }

    @Test func aMessageFollowsItsReports() async throws {
        let world = World()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        let (thread, outcome) = try await send(world)
        #expect(outcome == .accepted)
        let sms = try #require(world.link.sent.first)
        #expect(sms.address == "+15550100" && sms.body == "hi" && sms.subscriptionID == 2 && UUID(uuidString: sms.clientMessageID) != nil)
        #expect(try await last(world, thread).status == .sending)
        for (index, state) in [SBSmsStatus.State.queued, .sent, .delivered].enumerated() {
            world.link.deliverStatus(UInt64(index + 1), sms.clientMessageID, state, messageID: 9)
        }
        await eventually("acknowledged") { world.link.acknowledged == [1, 2, 3] }
        #expect(try await last(world, thread).status == .delivered)
    }

    @Test func withoutAConnectionItFailsAtOnceAndCanBeSentAgain() async throws {
        let world = World()
        world.controller.launch()
        let (thread, outcome) = try await send(world)
        #expect(outcome == .notSent)
        let failed = try await last(world, thread)
        #expect(failed.status == .failed && !failed.isUnconfirmed)
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        #expect(await world.controller.retry(failed.id) == .accepted)
        #expect(Set(world.link.sent.map(\.clientMessageID)).count == 1)
        #expect(try await world.store().all(thread).count == 1)
    }

    @Test func aFailedReportAllowsARetryWithANewId() async throws {
        let world = World()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        let (thread, _) = try await send(world)
        let first = try #require(world.link.sent.first).clientMessageID
        world.link.deliverStatus(1, first, .failed)
        await eventually("failed") { (try? await last(world, thread).status) == .failed }
        #expect(await world.controller.retry(try await last(world, thread).id) == .accepted)
        #expect(world.link.sent.count == 2 && world.link.sent[1].clientMessageID != first)
        await eventually("told outside the app") { world.notifier.posted.contains { $0.identifier.hasPrefix("failed-") } }
    }

    @Test func anUnansweredMessageIsOfferedAgainWithTheSameId() async throws {
        let world = World(timing: .init(resendWindow: 600, confirmation: .seconds(60), replyWait: .zero, storeRetry: .milliseconds(10)))
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.answer = { _ in throw LinkError.connectionLost }
        let (thread, outcome) = try await send(world)
        #expect(outcome == .unknown)
        #expect(try await last(world, thread).status == .sending)
        world.link.set(.searching)
        world.link.answer = FakeLink.accept
        world.connect()
        await eventually("offered again") { world.link.sent.count == 2 }
        #expect(Set(world.link.sent.map(\.clientMessageID)).count == 1)
    }

    @Test func anUnansweredMessageIsShownAsNotConfirmedAndNotOfferedForEver() async throws {
        let world = World()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.answer = { _ in throw LinkError.timedOut }
        let (thread, _) = try await send(world)
        await eventually("not confirmed") { (try? await last(world, thread).isUnconfirmed) == true }
        world.link.set(.searching)
        world.link.answer = FakeLink.accept
        world.connect()
        await aMoment()
        #expect(world.link.sent.count == 1)
    }

    @Test func anInterruptedMessageOfAnEarlierLaunch() async throws {
        let store = try await MessageStore.inMemory()
        let thread = try await store.openThread("+15550100")
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        let old = try #require(try await store.addOutgoing("old", in: thread, subscriptionID: 1, now: start))
        _ = try await store.beginAttempt(old, now: start.addingTimeInterval(-3600))
        let recent = try #require(try await store.addOutgoing("recent", in: thread, subscriptionID: 1, now: start))
        _ = try await store.beginAttempt(recent, now: start.addingTimeInterval(-60))
        let world = World(makeStore: { store })
        world.controller.launch()
        world.connect()
        await eventually("recent one offered") { world.link.sent.map(\.body) == ["recent"] }
        await eventually("old one shown") { (try? await store.all(thread).first { $0.text == "old" }?.isUnconfirmed) == true }
    }

    @Test(arguments: [
        (LinkError.notConnected, LinkController.SendOutcome.notSent), (.busy, .notSent), (.messageTooLarge, .notSent),
        (.remote(.permissionDenied), .notSent), (.connectionLost, .unknown), (.timedOut, .unknown),
    ])
    func outcomes(_ error: LinkError, _ expected: LinkController.SendOutcome) {
        #expect(LinkController.outcome(of: error) == expected)
    }

    @Test func aReplyFromANotificationWaitsForTheConnection() async throws {
        let world = World(timing: .init(replyWait: .seconds(10)))
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "question", subscription: 2)
        await eventually("stored") { world.link.acknowledged == [1] }
        let thread = try #require(try await world.store().onlyThread())
        async let reply: Void = world.controller.reply("answer", in: thread.id)
        await aMoment()
        #expect(world.link.sent.isEmpty)
        world.connect()
        await reply
        #expect(world.link.sent.map(\.body) == ["answer"] && world.link.sent.first?.subscriptionID == 2)
        #expect(try await world.store().unreadCount() == 0)
        #expect(world.notifier.cleared == [thread.id])
    }

    @Test func aReplyWithoutAConnectionSaysSo() async throws {
        let world = World()
        world.settings.showsPreviews = false
        world.controller.launch()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "question")
        await eventually("stored") { world.link.acknowledged == [1] }
        let thread = try #require(try await world.store().onlyThread())
        await world.controller.reply("secret answer", in: thread.id)
        let failure = try #require(world.notifier.posted.last)
        #expect(failure.identifier.hasPrefix("failed-") && failure.thread == thread.id.uuidString)
        #expect(!failure.body.contains("secret") && !failure.body.contains("5550100") && !failure.title.contains("5550100"))
        #expect(try await last(world, thread.id).status == .failed)
    }

    // MARK: History

    /// Pages like the Android app: newest first, strictly before a date.
    private func history(_ all: [SBSmsMessage]) -> @MainActor @Sendable (SBEnvelope) -> SBEnvelope {
        { envelope in
            guard case .smsHistoryRequest(let request) = envelope.payload else { return FakeLink.accept(envelope) }
            let rows = all
                .filter { (request.threadID == 0 || $0.threadID == request.threadID) && (request.beforeDateMs == 0 || $0.dateMs < request.beforeDateMs) }
                .sorted { $0.dateMs > $1.dateMs }
            var reply = SBEnvelope()
            reply.smsHistoryPage.messages = Array(rows.prefix(Int(request.limit)))
            reply.smsHistoryPage.hasMore_p = rows.count > Int(request.limit)
            return reply
        }
    }

    private func messages(_ range: ClosedRange<Int>) -> [SBSmsMessage] {
        range.map { FakeLink.sms(Int64($0), "+15550100", "m\($0)", UInt64(1_000_000 + $0)) }
    }

    @Test func theFirstSyncReadsPartOfTheHistoryAndLaterOnesOnlyWhatIsNew() async throws {
        let world = World()
        world.link.answer = history(messages(1...300))
        world.controller.launch()
        world.connect()
        await eventually("first sync") { (try? await world.store().value("syncedThrough")) != nil }
        #expect(world.link.historyRequests.count == 12)
        #expect(world.link.historyRequests.allSatisfy { $0.limit == 16 && $0.threadID == 0 })
        #expect(world.notifier.posted.isEmpty)
        #expect(try await world.store().unreadCount() == 0)

        // Twenty more while away, some of them written on the phone itself.
        world.link.answer = history(messages(1...320))
        world.link.set(.searching)
        world.connect()
        await eventually("caught up") { (try? await world.store().onlyThread()?.lastText) == "m320" }
        await aMoment()
        #expect(world.link.historyRequests.count == 14)
        let thread = try #require(try await world.store().onlyThread())
        #expect(try await world.store().texts(thread.id) == (109...320).map { "m\($0)" })
    }

    @Test func anInterruptedSyncIsContinuedWithoutAGap() async throws {
        let world = World()
        let answer = history(messages(1...100))
        var served = 0
        world.link.answer = { envelope in
            if case .smsHistoryRequest = envelope.payload {
                served += 1
                if served == 3 { throw LinkError.connectionLost }
            }
            return answer(envelope)
        }
        world.controller.launch()
        world.connect()
        await eventually("interrupted") { served == 3 }
        await aMoment()
        #expect(try await world.store().value("syncedThrough") == nil)
        world.link.set(.searching)
        world.connect()
        await eventually("finished") { (try? await world.store().value("syncedThrough")) != nil }
        let thread = try #require(try await world.store().onlyThread())
        #expect(try await world.store().texts(thread.id).count == 100)
    }

    @Test func olderMessagesOfOneConversation() async throws {
        let world = World()
        world.link.answer = history(messages(1...40))
        _ = try await world.store().addHistory([phoneSMS(40, "m40", at: 1_000_040)])
        world.controller.launch()
        let thread = try #require(try await world.store().onlyThread()).id
        #expect(await world.controller.loadOlder(thread), "not connected: there may be more")
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        await eventually("synced") { (try? await world.store().value("syncedThrough")) != nil }
        while await world.controller.loadOlder(thread) {}
        #expect(try await world.store().texts(thread) == (1...40).map { "m\($0)" })
        #expect(try await world.store().thread(id: thread)?.isComplete == true)
    }

    // MARK: Pairing

    private static let code = PairingCodes.valid
    private static let otherCode = PairingCodes.other

    @Test func aNewInstallationForgetsOldKeysBeforeItStarts() async {
        let world = World()
        var installed = false
        world.controller.launch(isFreshInstall: true) { installed = true }
        await eventually("started") { world.link.calls.contains("start") }
        #expect(world.link.calls.prefix(2) == ["unpair", "start"] && installed)

        let failing = World()
        failing.link.unpairError = LinkError.storage(-1)
        var marked = false
        failing.controller.launch(isFreshInstall: true) { marked = true }
        await eventually("started") { failing.link.calls.contains("start") }
        #expect(!marked, "the next launch tries again")

        let normal = World()
        normal.controller.launch()
        await eventually("started") { normal.link.calls.contains("start") }
        #expect(!normal.link.calls.contains("unpair"))
    }

    @Test func theSamePhoneKeepsTheMessagesAnotherOneDoesNot() async throws {
        let world = World()
        world.controller.launch()
        try await world.controller.pair(with: Self.code)
        _ = try await world.store().receive(phoneSMS(1, "mine"), reading: nil)
        try await world.controller.pair(with: Self.code)
        #expect(try await world.store().onlyThread() != nil)
        try await world.controller.pair(with: Self.otherCode)
        #expect(try await world.store().onlyThread() == nil)
    }

    @Test func messagesThatArriveWhilePairingAreKept() async throws {
        let world = World()
        world.controller.launch()
        try await world.controller.pair(with: Self.code)
        _ = try await world.store().receive(phoneSMS(1, "of the old phone"), reading: nil)
        world.link.whilePairing = {
            world.link.set(.connected(.bluetooth), isPairing: true)
            world.link.tell {
                $0.simList.sims = [SBSim()]
                $0.simList.sims[0].subscriptionID = 5
            }
            world.link.deliverSMS(1, id: 10, from: "+15550100", "of the new phone")
            await aMoment()
            #expect(world.link.acknowledged.isEmpty)
        }
        try await world.controller.pair(with: Self.otherCode)
        await eventually("acknowledged") { world.link.acknowledged == [1] }
        let thread = try #require(try await world.store().onlyThread())
        #expect(try await world.store().texts(thread.id) == ["of the new phone"])
        #expect(world.controller.phone.sims.map(\.subscriptionID) == [5])
    }

    @Test func aFailedPairingChangesNothing() async throws {
        let world = World()
        world.controller.launch()
        try await world.controller.pair(with: Self.code)
        _ = try await world.store().receive(phoneSMS(1, "mine"), reading: nil)
        world.link.pairError = LinkError.pairingFailed
        await #expect(throws: PairingProblem.noAnswer) { try await world.controller.pair(with: PairingCodes.make(phone: 2, expiry: 1_900_000_000)) }
        #expect(try await world.store().onlyThread() != nil)
        // An old code explains the refusal, it does not prevent the attempt.
        await #expect(throws: PairingProblem.expired) { try await world.controller.pair(with: PairingCodes.make(phone: 2, expiry: 1_700_000_000)) }
        #expect(world.link.calls.filter { $0 == "pair" }.count == 3)
    }

    @Test func unpairingErasesEverythingHere() async throws {
        let world = World()
        world.controller.launch()
        world.connect()
        world.link.deliverSMS(1, id: 10, from: "+15550100", "x")
        await eventually("stored") { world.link.acknowledged == [1] }
        try await world.controller.unpair()
        #expect(try await world.store().threads(limit: 10).isEmpty)
        #expect(world.notifier.clearedAll == 1)
        #expect(world.link.calls.suffix(2) == ["unpair", "start"])

        let failing = World()
        failing.controller.launch()
        _ = try await failing.store().receive(phoneSMS(1), reading: nil)
        failing.link.unpairError = LinkError.storage(-1)
        await #expect(throws: LinkError.storage(-1)) { try await failing.controller.unpair() }
        #expect(try await failing.store().onlyThread() != nil)
    }

    // MARK: The phone itself

    @Test func whatThePhoneToldIsKeptForTheNextLaunch() async throws {
        let store = try await MessageStore.inMemory()
        let world = World(makeStore: { store })
        world.controller.launch()
        world.link.tell { envelope in
            envelope.simList.sims = [3, 8].enumerated().map { index, id in
                var sim = SBSim()
                sim.subscriptionID = Int32(id)
                sim.slotIndex = UInt32(index)
                sim.carrierName = "Carrier \(id)"
                return sim
            }
            envelope.simList.defaultSmsSubscriptionID = 8
        }
        world.link.tell { envelope in
            envelope.deviceStatus.batteryPercent = 55
            var signal = SBSimSignal()
            signal.subscriptionID = 8
            signal.level = 2
            signal.networkType = "LTE"
            envelope.deviceStatus.signals = [signal]
        }
        await eventually("applied") { world.controller.phone.battery == 55 }
        let phone = world.controller.phone
        #expect(phone.slot(for: 3) == .one && phone.slot(for: 8) == .two && phone.slot(for: 99) == nil)
        #expect(phone.defaultSlot == .two && phone.subscriptionID(for: .one) == 3)
        #expect(phone.cards.map(\.signal) == [nil, 2])
        await eventually("saved") { (try? await store.value("phone")).flatMap { $0 } != nil }
        await aMoment()

        let next = World(makeStore: { store })
        next.controller.launch()
        await eventually("loaded") { next.controller.phone.battery == 55 }
        #expect(next.controller.phone.cards.map(\.carrier) == ["Carrier 3", "Carrier 8"])
    }

    @Test func aLowBatteryIsSaidOnce() async {
        let world = World()
        world.controller.launch()
        for percent: UInt32 in [40, 19, 15, 10] { world.link.tell { $0.deviceStatus.batteryPercent = percent } }
        await eventually("applied") { world.controller.phone.battery == 10 }
        await eventually("posted") { world.notifier.posted.count == 1 }
        #expect(world.notifier.posted.first?.identifier == "low-battery")

        let silent = World()
        silent.settings.alertsLowBattery = false
        silent.controller.launch()
        silent.link.tell { $0.deviceStatus.batteryPercent = 5 }
        await eventually("applied") { silent.controller.phone.battery == 5 }
        await aMoment()
        #expect(silent.notifier.posted.isEmpty)
    }
}

actor Counter {
    private(set) var value = 0
    func next() -> Int {
        value += 1
        return value
    }
}

@Suite(.timeLimit(.minutes(2)))
struct PhoneSnapshotTests {
    @Test func lowBatteryAlert() {
        var alert = LowBatteryAlert()
        func expect(_ battery: Int?, _ isCharging: Bool, _ expected: Bool, sourceLocation: SourceLocation = #_sourceLocation) {
            let actual = alert.update(battery: battery, isCharging: isCharging)
            #expect(actual == expected, sourceLocation: sourceLocation)
        }
        expect(nil, false, false)
        expect(21, false, false)
        expect(20, false, true)
        expect(12, false, false)
        expect(25, false, false)
        expect(20, false, false)
        expect(20, true, false)
        expect(19, false, true)
    }

    @Test func aSingleSimKeepsItsSlot() {
        var phone = PhoneSnapshot()
        phone.sims = [.init(subscriptionID: 4, slotIndex: 1, name: "", carrier: "", number: "")]
        #expect(phone.slot(for: 4) == .two && phone.subscriptionID(for: .two) == 4 && phone.subscriptionID(for: .one) == nil)
    }

    @Test(arguments: [
        (SBSmsMessage.Box.inbox, false, MessageStatus.delivered), (.sent, true, .sent), (.outbox, true, .sending),
        (.queued, true, .sending), (.failed, true, .failed), (.unspecified, false, .delivered),
    ])
    func boxes(_ box: SBSmsMessage.Box, _ isOutgoing: Bool, _ status: MessageStatus) {
        let sms = PhoneSMS(FakeLink.sms(1, "+1", "x", 1, box: box))
        #expect(sms.isOutgoing == isOutgoing && sms.status == status)
    }
}
