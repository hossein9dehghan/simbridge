import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// The rows of an invented Android phone (rows.md).
@MainActor
private final class RowPhone {
    struct Row { var date: Int, isRead = false, address = "+15550100", thread = 7 }

    var rows: [RowKind: [Int: Row]] = [:]
    var messages = SBPhoneAccess.State.on
    var calls = SBPhoneAccess.State.on
    var isOld = false
    /// It tells the other devices what is read here (several.md).
    var relays = true
    /// Changes an answer before it is sent.
    var spoil: (SBEnvelope) throws -> SBEnvelope = { $0 }
    /// After a deletion, before it is answered.
    var loseAnswers = 0
    var refuses: SBError.Code?
    private(set) var checks: [(RowKind, Int)] = []
    private(set) var marks: [SBMarkThreadRead] = []
    private(set) var wishes: [SBDeleteRows] = []
    private(set) var stampsAsked = 0
    var history: [SBSmsMessage] = []

    private func kind(_ kind: SBRowKind) -> RowKind { RowKind.allCases.first { $0.message == kind }! }
    private func stamp(_ kind: RowKind, _ through: Int) -> UInt64 {
        rows[kind, default: [:]].filter { $0.key <= through }.reduce(1) { $0 &+ UInt64($1.key &* 31 &+ $1.value.date) &* 7 }
    }

    func answer(_ envelope: SBEnvelope) throws -> SBEnvelope {
        var reply = SBEnvelope()
        switch envelope.payload {
        case .phoneAccessRequest, .rowsRequest, .rowsCheck, .deleteRows, .markThreadRead:
            if isOld { throw LinkError.remote(.unsupported) }
        default: break
        }
        switch envelope.payload {
        case .elsewhereRequest:
            if !relays { throw LinkError.remote(.unsupported) }
            reply.ack = SBAck()
        case .phoneAccessRequest:
            reply.phoneAccess.messages = messages
            reply.phoneAccess.calls = calls
            reply.phoneAccess.contacts = true
        case .rowsRequest(let ask):
            stampsAsked += 1
            let kind = kind(ask.kind), all = rows[kind, default: [:]]
            reply.rowsState.kind = ask.kind
            reply.rowsState.throughID = Int64(all.keys.max() ?? 0)
            reply.rowsState.stamp = stamp(kind, all.keys.max() ?? 0)
            reply.rowsState.same = ask.stamp != 0 && ask.stamp == stamp(kind, Int(ask.throughID))
        case .rowsCheck(let ask):
            let kind = kind(ask.kind)
            checks.append((kind, ask.ids.count))
            #expect(ask.ids == ask.ids.sorted() && ask.ids.count == ask.datesMs.count && ask.ids.count <= 400)
            reply.rowsChecked.kind = ask.kind
            reply.rowsChecked.count = UInt32(ask.ids.count)
            for (place, (id, date)) in zip(ask.ids, ask.datesMs).enumerated() {
                let row = rows[kind]?[Int(id)]
                if row?.date != Int(date) { reply.rowsChecked.gone.append(UInt32(place)) } else if row?.isRead == true { reply.rowsChecked.read.append(UInt32(place)) }
            }
        case .markThreadRead(let mark):
            marks.append(mark)
            if messages != .on { throw LinkError.remote(.permissionDenied) }
            reply.ack = SBAck()
        case .deleteRows(let wish):
            wishes.append(wish)
            if let refuses { throw LinkError.remote(refuses) }
            let kind = kind(wish.kind)
            for ref in wish.rows where rows[kind]?[Int(ref.id)].map({ $0.date != Int(ref.dateMs) }) == true { reply.rowsDeleted.kept.append(ref.id) }
            let bound = wish.rows[0]
            for (id, row) in rows[kind, default: [:]] {
                let isMeant = wish.andOlder
                    ? id <= bound.id && row.date <= bound.dateMs && (kind == .call || row.thread == wish.threadID)
                    : wish.rows.contains { Int($0.id) == id && Int($0.dateMs) == row.date }
                if isMeant { rows[kind]?[id] = nil }
            }
            if reply.rowsDeleted.kept.isEmpty { reply.rowsDeleted = SBRowsDeleted() }
            if loseAnswers > 0 {
                loseAnswers -= 1
                throw LinkError.connectionLost
            }
        case .smsHistoryRequest:
            reply.smsHistoryPage.messages = history
        default:
            return FakeLink.accept(envelope)
        }
        return try spoil(reply)
    }
}

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct RowsTests {
    private let phone = RowPhone()
    private static let day = 1_800_000_000_000

    private func world() -> World {
        let world = World()
        world.link.answer = { [phone] in try phone.answer($0) }
        return world
    }

    /// As the phone and the iPhone have them: received messages 1 to `count` of one conversation.
    private func messages(_ world: World, _ count: Int, unread: Bool = false) async throws -> UUID {
        let store = await world.store()
        for id in 1...count {
            let sms = phoneSMS(id, "Text \(id)", at: Self.day + id)
            phone.rows[.sms, default: [:]][id] = .init(date: Self.day + id)
            if unread { _ = try await store.receive(sms, reading: nil) } else { _ = try await store.addHistory([sms]) }
        }
        return try #require(try await store.onlyThread()).id
    }

    private func start(_ world: World) async {
        world.controller.launch()
        world.connect()
        await eventually("asked") { world.controller.rows.isKnown }
    }

    private func texts(_ world: World, _ thread: UUID) async -> [String] { (try? await world.store().texts(thread)) ?? [] }

    // MARK: Access

    @Test func accessIsToldAndAnOldPhoneHidesIt() async {
        let world = world()
        phone.calls = .off
        phone.messages = .notYet
        await start(world)
        #expect(world.controller.rows.messages == .notYet && world.controller.rows.calls == .off && world.controller.rows.contacts == true)
        world.link.tell { $0.phoneAccess.messages = .on }
        await eventually("told again") { world.controller.rows.messages == .on }
        let old = World()
        old.link.answer = { [phone] in
            phone.isOld = true
            return try phone.answer($0)
        }
        old.controller.launch()
        old.connect()
        await eventually("hidden") { old.controller.rows.needsUpdate }
        await aMoment()
        #expect(phone.stampsAsked == 3, "only the first phone was asked")
    }

    // MARK: Deleted on Android

    @Test func whatIsDeletedThereGoesHereAndDoesNotComeBack() async throws {
        let world = world()
        let thread = try await messages(world, 3)
        phone.rows[.sms]?[2] = nil
        await start(world)
        await eventually("gone") { await texts(world, thread) == ["Text 1", "Text 3"] }
        let store = await world.store()
        _ = try await store.addHistory([phoneSMS(2, "Text 2", at: Self.day + 2)])
        #expect(await texts(world, thread) == ["Text 1", "Text 3"])
        // The same id for another message is another message.
        _ = try await store.receive(phoneSMS(2, "New", at: Self.day + 99), reading: nil)
        #expect(await texts(world, thread) == ["Text 1", "Text 3", "New"])
    }

    @Test func theSecondTimeOnlyTheStampIsCompared() async throws {
        let world = world()
        _ = try await messages(world, 3)
        await start(world)
        await eventually("checked") { phone.checks.contains { $0.0 == .sms } }
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        let before = phone.checks.count
        world.link.set(.searching)
        world.connect()
        await eventually("asked again") { phone.stampsAsked >= 6 }
        await aMoment()
        #expect(phone.checks.count == before)
        // A hint of the phone, and then it is looked at.
        phone.rows[.sms]?[1] = nil
        world.link.tell { $0.rowsState.kind = .sms }
        let thread = try #require(try await world.store().onlyThread()).id
        await eventually("gone") { await texts(world, thread) == ["Text 2", "Text 3"] }
    }

    @Test(arguments: 0..<7) func anAnswerThatIsNotWholeDeletesNothing(_ what: Int) async throws {
        let world = world()
        let thread = try await messages(world, 4)
        phone.rows[.sms]?[2] = nil
        phone.rows[.sms]?[3] = nil
        phone.spoil = { reply in
            guard case .rowsChecked(var answer) = reply.payload else { return reply }
            var reply = reply
            switch what {
            case 0: answer.count -= 1
            case 1: answer.gone = [2, 1]
            case 2: answer.gone = [1, 1]
            case 3: answer.gone = [1, 4]
            case 4: answer.kind = .mms
            case 5: answer.read = [1]
            default: throw LinkError.connectionLost
            }
            reply.rowsChecked = answer
            return reply
        }
        await start(world)
        await eventually("checked") { phone.checks.contains { $0.0 == .sms } }
        await aMoment()
        #expect(await texts(world, thread).count == 4)
        #expect((try await world.store().value("rows.sms")) == nil, "not finished with")
        phone.spoil = { $0 }
        world.link.tell { $0.rowsState.kind = .sms }
        await eventually("with a whole one") { await texts(world, thread) == ["Text 1", "Text 4"] }
    }

    @Test func muchAtOnceOnlyWhenItIsSaidTwice() async throws {
        let world = world()
        let thread = try await messages(world, 30)
        let all = phone.rows[.sms]!
        phone.rows[.sms] = all.filter { $0.key > 28 }
        await start(world)
        await eventually("checked") { phone.checks.contains { $0.0 == .sms } }
        #expect(await texts(world, thread).count == 30, "not the first time")
        // The store was only away for a moment.
        phone.rows[.sms] = all
        await eventually("a second look by itself") { phone.checks.count(where: { $0.0 == .sms }) >= 2 }
        await aMoment()
        #expect(await texts(world, thread).count == 30)
        phone.rows[.sms] = all.filter { $0.key > 28 }
        world.link.tell { $0.rowsState.kind = .sms }
        await eventually("said twice") { await texts(world, thread) == ["Text 29", "Text 30"] }
    }

    @Test func inPartsOfFourHundred() async throws {
        let world = world(), store = await world.store()
        for id in 1...900 { phone.rows[.sms, default: [:]][id] = .init(date: Self.day + id) }
        _ = try await store.addHistory((1...900).map { phoneSMS($0, "\($0)", at: Self.day + $0) })
        phone.rows[.sms]?[850] = nil
        await start(world)
        await eventually("gone") { ((try? await store.knownRows(.sms)) ?? []).count == 899 }
        #expect(phone.checks.filter { $0.0 == .sms }.map(\.1) == [400, 400, 100])
    }

    @Test func callsAreDeletedHereToo() async throws {
        let world = world(), store = await world.store()
        _ = try await store.addCalls((1...3).map { PhoneCall(id: $0, address: "+1555010\($0)", dateMs: Self.day + $0, kind: .missed) }, newSince: .distantPast)
        for id in 1...3 { phone.rows[.call, default: [:]][id] = .init(date: Self.day + id) }
        phone.rows[.call]?[3] = nil
        await start(world)
        await eventually("gone") { (try? await store.calls(limit: 10))?.map(\.address) == ["+15550102", "+15550101"] }
        #expect(try await store.newMissedCount() == 2)
        #expect(!world.notifier.clearedIdentifiers.isEmpty)
    }

    /// The phone tells of a change only up to what it was asked about: what comes during a session is asked about again, once for a burst.
    @Test func whatComesMeanwhileIsAskedAboutOnceAMomentLater() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        await start(world)
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        await aMoment()
        let asked = phone.stampsAsked
        for id in 3...5 {
            phone.rows[.sms, default: [:]][id] = .init(date: Self.day + id)
            world.link.deliverSMS(UInt64(id), id: Int64(id), from: "+15550100", "Text \(id)", dateMs: UInt64(Self.day + id))
        }
        await eventually("here") { await texts(world, thread).count == 5 }
        #expect(phone.stampsAsked == asked, "not at once")
        await eventually("asked again") { phone.stampsAsked == asked + 1 }
        try? await Task.sleep(for: .milliseconds(400))
        #expect(phone.stampsAsked == asked + 1, "once for all of them")
        let progress = try #require(try await world.store().value("rows.sms"))
        #expect(String(decoding: progress, as: UTF8.self).contains("\"throughID\":5"))
        // From now on the phone tells of them.
        phone.rows[.sms]?[4] = nil
        world.link.tell { $0.rowsState.kind = .sms }
        await eventually("gone") { await texts(world, thread) == ["Text 1", "Text 2", "Text 3", "Text 5"] }
    }

    @Test func whatGoesThereBeforeItIsAskedAboutGoesHereToo() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        await start(world)
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        phone.rows[.sms]?[3] = .init(date: Self.day + 3)
        world.link.deliverSMS(3, id: 3, from: "+15550100", "Text 3", dateMs: UInt64(Self.day + 3))
        await eventually("here") { await texts(world, thread).count == 3 }
        // Deleted on Android at once: up to what was asked about, nothing changed there.
        phone.rows[.sms]?[3] = nil
        await eventually("gone") { await texts(world, thread) == ["Text 1", "Text 2"] }
    }

    @Test func readThereSoonAfterItCame() async throws {
        let world = world()
        _ = try await messages(world, 1)
        await start(world)
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        phone.rows[.sms]?[2] = .init(date: Self.day + 2, isRead: true)
        let thread = try #require(try await world.store().onlyThread()).id
        world.link.deliverSMS(2, id: 2, from: "+15550100", "Text 2", dateMs: UInt64(Self.day + 2))
        await eventually("here") { await texts(world, thread).count == 2 }
        await eventually("read") { (try? await world.store().unreadCount()) == 0 }
        await eventually("its notification goes") { !world.notifier.clearedIdentifiers.isEmpty }
    }

    @Test func withoutAConnectionNothingIsAskedAgain() async throws {
        let world = world()
        _ = try await messages(world, 1)
        await start(world)
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        await aMoment()
        let asked = phone.stampsAsked
        world.controller.rows.arrived(.sms)
        world.link.set(.searching)
        try? await Task.sleep(for: .milliseconds(400))
        #expect(phone.stampsAsked == asked)
        world.controller.rows.arrived(.call)
        try? await Task.sleep(for: .milliseconds(400))
        #expect(phone.stampsAsked == asked)
    }

    @Test func whatCameOutOfABackupIsNotLookedFor() async throws {
        let store = await world().store()
        _ = try await store.addHistory([phoneSMS(1, "a", at: Self.day)])
        _ = try await store.restore([BackupThread(id: UUID(), address: "+15550100", phoneID: 7, isPinned: false, isComplete: false, members: nil)], samePhone: true, now: Date(timeIntervalSince1970: Double(Self.day) / 1000))
        #expect(try await store.knownRows(.sms).isEmpty)
        _ = try await store.addHistory([phoneSMS(2, "b", at: Self.day + 1)])
        #expect(try await store.knownRows(.sms).map(\.ref.id) == [2])
    }

    // MARK: Read

    @Test func whatIsReadThereIsReadHere() async throws {
        let world = world()
        let thread = try await messages(world, 3, unread: true)
        phone.rows[.sms]?[1]?.isRead = true
        phone.rows[.sms]?[2]?.isRead = true
        await start(world)
        await eventually("read") { (try? await world.store().thread(id: thread))??.unreadCount == 1 }
        await eventually("their notifications go") { world.notifier.clearedIdentifiers.count == 2 }
        phone.rows[.sms]?[3]?.isRead = true
        world.link.tell { $0.rowsState.kind = .sms }
        await eventually("all") { (try? await world.store().unreadCount()) == 0 }
        await eventually("the badge too") { world.notifier.badge == 0 }
    }

    @Test func whatTheUserMarkedUnreadStaysUnread() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        for id in 1...2 { phone.rows[.sms]?[id]?.isRead = true }
        await world.controller.markUnread(thread)
        await start(world)
        await eventually("checked") { phone.stampsAsked >= 3 }
        await aMoment()
        #expect(try await world.store().unreadCount() == 1)
        await world.controller.markRead(thread)
        #expect(try await world.store().decoded([UUID].self, "unreadWishes") == [])
    }

    @Test func whatIsSeenHereIsReadThereUpToTheNewestThatIsHere() async throws {
        let world = world()
        let thread = try await messages(world, 3, unread: true)
        // Came after, and is not here.
        phone.rows[.sms]?[4] = .init(date: Self.day + 4)
        await start(world)
        await world.controller.markRead(thread)
        await eventually("told") { phone.marks.count == 1 }
        let mark = try #require(phone.marks.first)
        #expect(mark.threadID == 7 && mark.sms.id == 3 && mark.sms.dateMs == UInt64(Self.day + 3) && !mark.hasMms)
        await world.controller.markRead(thread)
        await aMoment()
        #expect(phone.marks.count == 1, "nothing new")
    }

    @Test func withoutAConnectionItIsKeptAndToldLater() async throws {
        let world = world()
        let thread = try await messages(world, 2, unread: true)
        world.controller.launch()
        await world.controller.markRead(thread)
        await eventually("kept") { (try? await world.store().decoded([UUID: ReadBound].self, "readMarks")).flatMap { $0 }?.count == 1 }
        world.connect()
        await eventually("told") { phone.marks.count == 1 }
        await eventually("and done with") { (try? await world.store().decoded([UUID: ReadBound].self, "readMarks")).flatMap { $0 } == [:] }
    }

    @Test func withoutPermissionItStaysHere() async throws {
        let world = world()
        phone.messages = .off
        phone.relays = false
        let thread = try await messages(world, 2, unread: true)
        await start(world)
        await world.controller.markRead(thread)
        await aMoment()
        #expect(phone.marks.isEmpty)
        #expect(try await world.store().unreadCount() == 0)
    }

    /// A phone that tells the other devices is told also when it may not mark it read itself (several.md); it refuses, and nothing is left to do.
    @Test func withoutPermissionTheOtherDevicesAreToldAllTheSame() async throws {
        let world = world()
        phone.messages = .off
        let thread = try await messages(world, 2, unread: true)
        await start(world)
        await eventually("asked") { world.link.requests.contains { if case .elsewhereRequest = $0.payload { true } else { false } } }
        await world.controller.markRead(thread)
        await eventually("told") { phone.marks.count == 1 }
        await eventually("and done with") { (try? await world.store().decoded([UUID: ReadBound].self, "readMarks")).flatMap { $0 } == [:] }
        #expect(phone.rows[.sms]?.values.allSatisfy { !$0.isRead } == true)
    }

    @Test func blockingMarksNothingThere() async throws {
        let world = world()
        let thread = try await messages(world, 2, unread: true)
        await start(world)
        await world.controller.markRead(thread, isSeen: false)
        await aMoment()
        #expect(phone.marks.isEmpty)
        #expect(try await world.store().unreadCount() == 0)
    }

    // MARK: Deleting on both

    @Test func aMessageGoesOnBothPhones() async throws {
        let world = world()
        let thread = try await messages(world, 3)
        await start(world)
        let ids = try await world.store().all(thread).map(\.id)
        #expect(await world.controller.delete(messages: [ids[1]], everywhere: true) == .done)
        #expect(await texts(world, thread) == ["Text 1", "Text 3"])
        #expect(phone.rows[.sms]?.keys.sorted() == [1, 3])
        let wish = try #require(phone.wishes.first)
        #expect(wish.rows.map(\.id) == [2] && wish.rows[0].address == "+15550100" && !wish.andOlder && !wish.clientID.isEmpty)
    }

    @Test func onlyHereAsksNobody() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        await start(world)
        let ids = try await world.store().all(thread).map(\.id)
        #expect(await world.controller.delete(messages: [ids[0]], everywhere: false) == .done)
        #expect(await texts(world, thread) == ["Text 2"])
        #expect(phone.wishes.isEmpty && phone.rows[.sms]?.count == 2)
    }

    @Test(arguments: [(SBError.Code.permissionDenied, PhoneRows.Outcome.notAllowed), (.notFound, .changed), (.busy, .busy), (.internal, .failed), (.unsupported, .failed)])
    func aRefusalDeletesNothingHere(_ code: SBError.Code, _ outcome: PhoneRows.Outcome) async throws {
        let world = world()
        let thread = try await messages(world, 2)
        await start(world)
        phone.refuses = code
        let ids = try await world.store().all(thread).map(\.id)
        #expect(await world.controller.delete(messages: ids, everywhere: true) == outcome)
        #expect(await world.controller.deleteThread(everywhere: thread) == outcome)
        #expect(await texts(world, thread).count == 2)
        #expect(world.controller.rows.deleting.isEmpty)
    }

    @Test func aConversationWithoutThePhonesNumberGoesMessageByMessage() async throws {
        let world = world()
        let store = await world.store()
        for id in 1...3 {
            phone.rows[.sms, default: [:]][id] = .init(date: Self.day + id)
            _ = try await store.addHistory([phoneSMS(id, "Text \(id)", at: Self.day + id, thread: 0)])
        }
        let thread = try #require(try await store.onlyThread()).id
        await start(world)
        #expect(await world.controller.deleteThread(everywhere: thread) == .done)
        #expect(phone.rows[.sms]?.isEmpty == true)
        let wish = try #require(phone.wishes.first)
        #expect(phone.wishes.count == 1 && !wish.andOlder && wish.rows.map(\.id).sorted() == [1, 2, 3])
        #expect(await texts(world, thread).isEmpty)
    }

    @Test func whatStaysThereStaysHere() async throws {
        let world = world()
        let thread = try await messages(world, 3)
        await start(world)
        await eventually("checked") { phone.checks.contains { $0.0 == .sms } }
        // Another message has the id now.
        phone.rows[.sms]?[2]?.date = 5
        let ids = try await world.store().all(thread).map(\.id)
        #expect(await world.controller.delete(messages: ids, everywhere: true) == .kept(1))
        #expect(await texts(world, thread) == ["Text 2"])
    }

    @Test func aLostAnswerIsAskedAgainWithTheSameID() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        await start(world)
        phone.loseAnswers = 1
        let ids = try await world.store().all(thread).map(\.id)
        #expect(await world.controller.delete(messages: [ids[0]], everywhere: true) == .pending)
        #expect(await texts(world, thread).count == 2, "not before the answer")
        #expect(world.controller.rows.deleting == [ids[0]])
        world.link.set(.searching)
        world.connect()
        await eventually("gone") { await texts(world, thread) == ["Text 2"] }
        #expect(phone.wishes.count == 2 && Set(phone.wishes.map(\.clientID)).count == 1)
        await eventually("done with") { world.controller.rows.deleting.isEmpty }
    }

    @Test func withoutAConnectionNothingIsDeleted() async throws {
        let world = world()
        let thread = try await messages(world, 2)
        world.controller.launch()
        #expect(await world.controller.deleteThread(everywhere: thread) == .notConnected)
        #expect(await texts(world, thread).count == 2 && phone.wishes.isEmpty)
    }

    @Test func aConversationGoesWithItsPictures() async throws {
        let world = world(), store = await world.store()
        let thread = try await messages(world, 2)
        let mms = PhoneMMS(id: 5, threadID: 7, dateMs: Self.day + 5000, isOutgoing: false, sender: "+15550100", text: "Picture")
        phone.rows[.mms] = [5: .init(date: Self.day + 5000)]
        _ = try await store.addMMS([mms], isNews: false, reading: nil)
        // Older ones that never came here, and another conversation.
        phone.rows[.sms]?[100] = .init(date: Self.day + 500, thread: 8)
        try await store.setPinned(true, thread)
        try await store.setMuted(true, thread)
        await start(world)
        #expect(await world.controller.deleteThread(everywhere: thread) == .done)
        #expect(phone.rows[.sms]?.keys.sorted() == [100] && phone.rows[.mms]?.isEmpty == true)
        #expect(phone.wishes.map(\.kind) == [.sms, .mms] && phone.wishes.allSatisfy { $0.andOlder && $0.threadID == 7 && $0.rows.count == 1 })
        #expect(phone.wishes[0].rows[0].id == 2)
        let gone = try #require(try await store.thread(id: thread))
        #expect(!gone.hasMessages && !gone.isPinned && !gone.isMuted)
    }

    @Test func whatComesWhileAConversationIsDeletedStays() async throws {
        let world = world(), store = await world.store()
        let thread = try await messages(world, 2)
        await start(world)
        world.link.answer = { [phone] in
            if case .deleteRows = $0.payload { _ = try await store.receive(phoneSMS(3, "Later", at: Self.day + 3), reading: nil) }
            return try phone.answer($0)
        }
        #expect(await world.controller.deleteThread(everywhere: thread) == .done)
        #expect(await texts(world, thread) == ["Later"])
    }

    @Test func callsOneSeveralAndAll() async throws {
        let world = world(), store = await world.store()
        _ = try await store.addCalls((1...5).map { PhoneCall(id: $0, address: "+1555010\($0)", dateMs: Self.day + $0, kind: .incoming) }, newSince: nil)
        for id in 1...5 { phone.rows[.call, default: [:]][id] = .init(date: Self.day + id) }
        await start(world)
        let ids = try await store.calls(limit: 10).map(\.id)
        #expect(await world.controller.delete(calls: [ids[0], ids[1]], everywhere: true) == .done)
        #expect(phone.rows[.call]?.keys.sorted() == [1, 2, 3])
        #expect(await world.controller.delete(calls: [ids[2]], everywhere: false) == .done)
        #expect(phone.rows[.call]?.count == 3, "only here")
        // One that the iPhone does not know yet stays.
        phone.rows[.call]?[9] = .init(date: Self.day + 9)
        #expect(await world.controller.delete(calls: nil, everywhere: true) == .done)
        #expect(phone.rows[.call]?.keys.sorted() == [3, 9] || phone.rows[.call]?.keys.sorted() == [9])
        #expect(try await store.calls(limit: 10).isEmpty)
    }

    @Test func manyAreAskedInHundreds() async throws {
        let world = world(), store = await world.store()
        for id in 1...250 { phone.rows[.sms, default: [:]][id] = .init(date: Self.day + id) }
        _ = try await store.addHistory((1...250).map { phoneSMS($0, "\($0)", at: Self.day + $0) })
        await start(world)
        let thread = try #require(try await store.onlyThread()).id
        #expect(await world.controller.delete(messages: try await store.all(thread).map(\.id), everywhere: true) == .done)
        #expect(phone.wishes.map(\.rows.count) == [100, 100, 50] && Set(phone.wishes.map(\.clientID)).count == 3)
    }

    @Test func aFailedOneOfThisIPhoneOnlyGoesHere() async throws {
        let world = world(), store = await world.store()
        let thread = try await store.openThread("+15550100")
        let id = try #require(try await store.addOutgoing("Hi", in: thread, subscriptionID: 1, now: .now))
        await start(world)
        #expect(await world.controller.delete(messages: [id], everywhere: true) == .done)
        #expect(phone.wishes.isEmpty)
        #expect(await texts(world, thread).isEmpty)
    }

    @Test func unpairingForgetsWhatWasAgreed() async throws {
        let world = world()
        _ = try await messages(world, 2)
        await start(world)
        await eventually("kept") { (try? await world.store().value("rows.sms")).flatMap { $0 } != nil }
        world.link.set(.unpaired)
        await eventually("forgotten") { (try? await world.store().value("rows.sms")).flatMap { $0 } == nil }
        #expect(world.controller.rows.messages == .unknown)
    }

    // MARK: Muted

    @Test func aMutedConversationIsCountedAndNotAnnounced() async throws {
        let world = world()
        let thread = try await messages(world, 1)
        await start(world)
        await world.controller.setMuted(true, thread)
        #expect(try await world.store().thread(id: thread)?.isMuted == true)
        world.link.deliverSMS(1, id: 50, from: "+15550100", "Hello", dateMs: UInt64(Self.day + 50))
        await eventually("stored and acknowledged") { world.link.acknowledged.contains(1) }
        #expect(world.notifier.posted.isEmpty)
        await eventually("counted") { world.notifier.badge == 1 }
        // Nothing is announced later either.
        world.link.deliverSMS(2, id: 50, from: "+15550100", "Hello", dateMs: UInt64(Self.day + 50))
        await eventually("acknowledged") { world.link.acknowledged.contains(2) }
        #expect(world.notifier.posted.isEmpty)
        world.link.deliverSMS(3, id: 51, from: "+15550999", "Others", dateMs: UInt64(Self.day + 51))
        await eventually("others are announced") { world.notifier.posted.count == 1 }
        await world.controller.setMuted(false, thread)
        world.link.deliverSMS(4, id: 52, from: "+15550100", "Again", dateMs: UInt64(Self.day + 52))
        await eventually("and this one again") { world.notifier.posted.count == 2 }
    }

    @Test func muteIsPartOfTheBackup() async throws {
        let store = await world().store()
        _ = try await store.addHistory([phoneSMS(1), phoneSMS(2, from: "+15550199", at: 1_800_000_000_500)])
        let muted = try #require(try await store.findThread("+15550199"))
        try await store.setMuted(true, muted)
        let records = try await store.backupThreads()
        #expect(records.filter { $0.isMuted == true }.map(\.address) == ["+15550199"])
        let line = String(decoding: try BackupJSON.encoder().encode(records[0]), as: UTF8.self)
        #expect(records[0].isMuted == true || !line.contains("isMuted"))
        let other = try await MessageStore.inMemory()
        _ = try await other.restore(records, samePhone: false)
        let restored = try #require(try await other.findThread("+15550199"))
        #expect(try await other.isMuted(restored))
        #expect(try await other.mutedThreads().count == 1)
        // One that was made before there was such a thing.
        let old = try BackupJSON.decoder().decode(BackupThread.self, from: Data(#"{"id":"\#(UUID().uuidString)","address":"1","phoneID":1,"isPinned":false,"isComplete":false}"#.utf8))
        #expect(old.isMuted == nil)
    }

    // MARK: Contacts

    private func contact(_ name: String, version: String, starred: Bool = false) -> SBContact {
        var contact = SBContact(), number = SBPhoneNumber(), email = SBEmailAddress()
        number.number = "+15550100"
        number.normalized = "+15550100"
        number.label = "Handy"
        number.kind = "mobile"
        number.id = 11
        email.address = "a@example.com"
        email.label = "Privat"
        email.kind = "home"
        email.id = 12
        contact.lookupKey = "a"
        contact.displayName = name
        contact.numbers = [number]
        contact.emails = [email]
        contact.version = version
        contact.starred = starred
        return contact
    }

    @MainActor private final class Book { var contact = SBContact(), token = "t1", edits: [SBEditContact] = [], stars: [SBStarContact] = [], conflict = false }

    private func contactWorld(_ book: Book) async -> (World, AppModel) {
        let world = World()
        let model = world.model()
        world.link.answer = {
            var reply = SBEnvelope()
            switch $0.payload {
            case .contactsSyncRequest:
                reply.contactsPage.contacts = [book.contact]
                reply.contactsPage.nextToken = book.token
            case .editContact(let edit):
                book.edits.append(edit)
                if book.contact.version != edit.version { throw LinkError.remote(.conflict) }
                reply.contactSaved.lookupKey = "a"
            case .starContact(let star):
                book.stars.append(star)
                reply.contactSaved.lookupKey = "a"
            default: return FakeLink.accept($0)
            }
            return reply
        }
        world.controller.launch()
        world.connect()
        await eventually("synced") { model.contacts.count == 1 && model.connection == .connected }
        return (world, model)
    }

    @Test func anEditGoesWithItsVersionAndTheRowsOfThePhone() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "v1")
        let (world, model) = await contactWorld(book)
        let ali = try #require(model.contacts.first), there = try #require(ali.android)
        #expect(ali.canEditOnAndroid && ali.phones.first?.label == .mobile)
        #expect(there.numbers.first?.rowID == 11 && there.emails.first?.rowID == 12)
        #expect(await model.edit("a", version: there.version, name: "Ali Reza", numbers: there.numbers, emails: there.emails) == nil)
        await eventually("sent") { book.edits.count == 1 }
        let edit = try #require(book.edits.first)
        #expect(edit.version == "v1" && edit.displayName == "Ali Reza" && edit.numbers.map(\.id) == [11] && edit.numbers.map(\.label) == ["Handy"] && edit.emails.map(\.id) == [12])
        await eventually("saved") { model.drafts.first?.state == .saved }
        book.contact = contact("Ali Reza", version: "v2")
        book.token = "t2"
        await model.refreshContacts()
        await eventually("here") { model.drafts.isEmpty && model.contacts.first?.name == "Ali Reza" }
        _ = world
    }

    @Test func offlineAnEditIsKeptAndALaterOneTakesItsPlace() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "v1")
        let (world, model) = await contactWorld(book)
        world.link.set(.searching)
        await eventually("away") { model.connection != .connected }
        let there = try #require(model.contacts.first?.android)
        _ = await model.edit("a", version: "v1", name: "One", numbers: there.numbers, emails: [])
        _ = await model.edit("a", version: "v1", name: "Two", numbers: there.numbers, emails: [])
        #expect(model.drafts.map(\.name) == ["Two"])
        world.connect()
        await eventually("sent") { book.edits.map(\.displayName).contains("Two") }
        #expect(!book.edits.map(\.displayName).contains("One"))
    }

    @Test func aConflictAsksTheUser() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "v1")
        let (_, model) = await contactWorld(book)
        let there = try #require(model.contacts.first?.android)
        book.contact = contact("Changed there", version: "v2")
        book.token = "t2"
        _ = await model.edit("a", version: "v1", name: "Mine", numbers: there.numbers, emails: [])
        await eventually("conflict") { model.drafts.first?.state == .conflict }
        await eventually("what is there now is asked for") { model.contacts.first?.name == "Changed there" }
        let draft = try #require(model.drafts.first)
        await model.resolve(draft, useMine: true)
        await eventually("sent with the new version") { book.edits.last?.version == "v2" }
        #expect(book.edits.map(\.displayName) == ["Mine", "Mine"] && Set(book.edits.map(\.clientID)).count == 2)
        await eventually("the old one is gone") { !model.drafts.contains { $0.id == draft.id } }
    }

    @Test func theOtherChoiceKeepsThePhones() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "v2")
        let (_, model) = await contactWorld(book)
        _ = await model.edit("a", version: "v1", name: "Mine", numbers: [ContactNumber(number: "1", normalized: "", label: "")], emails: [])
        await eventually("conflict") { model.drafts.first?.state == .conflict }
        await model.resolve(try #require(model.drafts.first), useMine: false)
        #expect(model.drafts.isEmpty && book.edits.count == 1)
    }

    @Test func favouritesBothWays() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "v1", starred: true)
        let (_, model) = await contactWorld(book)
        #expect(model.hasFavorites && model.favorites.map(\.name) == ["Ali"])
        let ali = try #require(model.contacts.first)
        model.setFavorite(false, ali)
        await eventually("at once here") { model.favorites.isEmpty }
        await eventually("and there") { book.stars.map(\.starred) == [false] }
        #expect(book.stars.first?.lookupKey == "a")
        book.contact = contact("Ali", version: "v1", starred: false)
        book.token = "t2"
        await model.refreshContacts()
        await eventually("settled") { model.drafts.isEmpty && model.favorites.isEmpty }
    }

    @Test func aPhoneThatTellsNoneOfItHasNothingToEdit() async throws {
        let book = Book()
        book.contact = contact("Ali", version: "")
        book.contact.emails = []
        let (_, model) = await contactWorld(book)
        #expect(!model.hasFavorites && model.contacts.first?.canEditOnAndroid == false)
    }

    @Test func contactsAreAskedForOnceMoreFromTheBeginning() async throws {
        let store = try await MessageStore.inMemory()
        var old = ContactProgress(token: "old", generation: 3)
        old.finishedAt = Date(timeIntervalSince1970: 1_800_000_000)
        try await store.setContactProgress(old)
        let world = World(makeStore: { store })
        world.link.answer = {
            guard case .contactsSyncRequest = $0.payload else { return FakeLink.accept($0) }
            var reply = SBEnvelope()
            reply.contactsPage.nextToken = "new"
            return reply
        }
        world.controller.launch()
        world.connect()
        await eventually("from the beginning") { world.link.contactTokens == [""] }
        await eventually("kept") { (try? await store.contactProgress())?.token == "new" }
        world.link.set(.searching)
        world.connect()
        await eventually("the session was looked at") { world.link.callRequestsForLog.count == 2 }
        await aMoment()
        #expect(world.link.contactTokens == [""], "once")
    }

    @Test func emails() {
        #expect(AndroidContactEditor.isEmail("a@b.example"))
        #expect(!AndroidContactEditor.isEmail("a.example") && !AndroidContactEditor.isEmail("a b@c") && !AndroidContactEditor.isEmail(String(repeating: "a", count: 200) + "@b"))
    }
}
