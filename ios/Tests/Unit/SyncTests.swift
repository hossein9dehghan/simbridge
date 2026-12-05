import Foundation
import SimBridgeLink
import SimBridgeProtocol
import SwiftData
import Testing
import UIKit
@testable import SimBridge

/// sync.md, on the iPhone's side.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct SyncTests {
    private let day = 24 * 3600 * 1000
    private var nowMs: Int { 1_800_000_000_000 }

    private static func row(_ id: Int, _ dateMs: Int, _ type: SBCallLogEntry.TypeEnum = .incoming, _ address: String = "+15550100", duration: Int = 0, sim: Int = 1) -> SBCallLogEntry {
        var entry = SBCallLogEntry()
        entry.id = Int64(id)
        entry.dateMs = UInt64(dateMs)
        entry.type = type
        entry.address = address
        entry.durationS = UInt32(duration)
        entry.subscriptionID = Int32(sim)
        return entry
    }

    private static func contact(_ key: String, _ name: String, _ numbers: [(String, String)], photo: Data = Data(), deleted: Bool = false) -> SBContact {
        var contact = SBContact()
        contact.lookupKey = key
        contact.displayName = name
        contact.numbers = numbers.map { number, normalized in
            var phone = SBPhoneNumber()
            phone.number = number
            phone.normalized = normalized
            phone.label = "Mobile"
            return phone
        }
        contact.thumbnailJpeg = photo
        contact.deleted = deleted
        return contact
    }

    /// A phone with a log and contacts.
    private func world(calls: @escaping @MainActor (SBCallLogSyncRequest) throws -> SBCallLogPage = { _ in SBCallLogPage() },
                       contacts: @escaping @MainActor (String) throws -> SBContactsPage = { _ in SBContactsPage() }) -> World {
        let world = World()
        world.link.answer = { envelope in
            var reply = SBEnvelope()
            switch envelope.payload {
            case .callLogSyncRequest(let request): reply.callLogPage = try calls(request)
            case .contactsSyncRequest(let request): reply.contactsPage = try contacts(request.sinceToken)
            default: return FakeLink.accept(envelope)
            }
            return reply
        }
        world.controller.launch()
        return world
    }

    private func pushCalls(_ world: World, _ request: UInt64, _ rows: [SBCallLogEntry]) { world.link.deliver(request) { $0.callLogPage.entries = rows } }
    private func shown(_ world: World) async throws -> [CallSnapshot] { try await world.store().calls(limit: 1000) }

    // MARK: Calls

    @Test func theFirstSyncAndEverySessionAfterIt() async throws {
        var page = SBCallLogPage()
        page.entries = [Self.row(2, nowMs - 1000, .missed), Self.row(1, nowMs - 2000, .outgoing, duration: 65)]
        page.hasMore_p = true
        let world = world(calls: { _ in page })
        world.connect(.bluetooth)
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        #expect(world.link.callRequestsForLog[0].sinceDateMs == 0 && world.link.callRequestsForLog[0].limit == 200)
        await eventually("stored") { (try? await shown(world).count) == 2 }
        await aMoment()
        #expect(world.link.callRequestsForLog.count == 1, "older ones are not fetched at the first sync")
        // History is no news: nothing is counted or announced.
        #expect(try await world.store().newMissedCount() == 0 && world.notifier.posted.isEmpty)
        // A new session over the same transport, with nothing between.
        page.hasMore_p = false
        world.connect(.bluetooth)
        await eventually("asked again") { world.link.callRequestsForLog.count == 2 }
        #expect(world.link.callRequestsForLog[1].sinceDateMs == UInt64(nowMs - 1000 - 600_000) && world.link.callRequestsForLog[1].limit == 100)
        await aMoment()
        #expect(try await shown(world).count == 2, "repeats")
    }

    @Test func widensWhileThereIsMore() async throws {
        let world = world(calls: { request in
            var page = SBCallLogPage()
            let limit = Int(request.limit)
            page.entries = (0..<min(limit, 700)).map { Self.row(5000 - $0, 1_800_000_000_000 - $0 * 1000) }
            page.hasMore_p = limit < 700
            return page
        })
        _ = try await world.store().addCalls([PhoneCall(id: 1, address: "1", dateMs: nowMs - day, kind: .incoming)], newSince: nil)
        world.connect()
        await eventually("widened") { world.link.callRequestsForLog.map(\.limit) == [100, 300, 900] }
        await eventually("stored") { (try? await shown(world).count) == 701 }
        await aMoment()
        #expect(world.link.callRequestsForLog.count == 3)
    }

    @Test func pushesAreStoredAnnouncedAndAcknowledged() async throws {
        let world = world()
        world.connect(.bluetooth)
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        pushCalls(world, 41, [Self.row(9, nowMs, .missed, "+15550142")])
        await eventually("acknowledged") { world.link.acknowledged == [41] }
        await eventually("announced") { world.notifier.posted.count == 1 }
        let content = try #require(world.notifier.posted.first)
        #expect(content.title.contains("+15550142") && content.body == "Missed call" && content.category == .missedCall && content.thread == "calls")
        #expect(!content.identifier.contains("5550142"))
        await eventually("badge") { world.notifier.badge == 1 }
        // Again, after a reconnect: acknowledged, not announced.
        pushCalls(world, 42, [Self.row(9, nowMs, .missed, "+15550142")])
        await eventually("acknowledged") { world.link.acknowledged == [41, 42] }
        await aMoment()
        #expect(world.notifier.posted.count == 1)
        #expect(try await shown(world).count == 1)
        // The same id for another call (Android reuses them).
        pushCalls(world, 43, [Self.row(9, nowMs + 5, .outgoing)])
        await eventually("both") { (try? await shown(world).count) == 2 }
    }

    /// The second field bug: without an answer the phone ends the session every 20 s.
    @Test func nothingIsLeftWithoutAnAnswer() async throws {
        let world = world()
        world.connect(.bluetooth)
        pushCalls(world, 1, [])
        pushCalls(world, 2, [Self.row(1, 0), Self.row(2, .max), SBCallLogEntry()])
        world.link.deliver(3) { $0.contactsPage.nextToken = "x" }
        world.link.deliver(4) { $0.smsHistoryPage = SBSmsHistoryPage() }
        await eventually("all") { Set(world.link.acknowledged).union(world.link.refused.keys) == [1, 2, 3, 4] }
        #expect(world.link.acknowledged.sorted() == [1, 2] && world.link.refused == [3: .unsupported, 4: .unsupported])
        #expect(try await shown(world).isEmpty, "rows without a date are nothing")
    }

    @Test func whatIsAnnounced() async throws {
        let world = world()
        world.connect(.bluetooth)
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        // Too old, another kind, blocked: in the list at most.
        pushCalls(world, 1, [Self.row(1, nowMs - day - 1, .missed), Self.row(2, nowMs, .incoming), Self.row(3, nowMs, .rejected), Self.row(4, nowMs, .blocked)])
        await eventually("stored") { world.link.acknowledged == [1] }
        await aMoment()
        #expect(world.notifier.posted.isEmpty)
        #expect(try await shown(world).count == 3, "blocked ones are not shown")
        // Several at once are one notification; the newest names come first, each once.
        pushCalls(world, 2, [Self.row(5, nowMs, .missed, "+15550001"), Self.row(6, nowMs + 1, .missed, "+15550002"), Self.row(7, nowMs + 2, .missed, "+15550001")])
        await eventually("one") { world.notifier.posted.count == 1 }
        #expect(world.notifier.posted[0].title == "3 missed calls" && world.notifier.posted[0].category == .missedCalls)
        #expect(world.notifier.posted[0].body.contains("+15550001") && world.notifier.posted[0].body.contains("+15550002"))
        // Withheld: nobody to call back.
        pushCalls(world, 3, [Self.row(8, nowMs + 3, .missed, "")])
        await eventually("withheld") { world.notifier.posted.count == 2 }
        #expect(world.notifier.posted[1].title == "Unknown" && world.notifier.posted[1].category == .missedCalls)
        // Without previews nobody is named.
        world.settings.showsPreviews = false
        pushCalls(world, 4, [Self.row(9, nowMs + 4, .missed, "+15550009")])
        await eventually("no preview") { world.notifier.posted.count == 3 }
        #expect(!"\(world.notifier.posted[2])".contains("5550009"))
        world.settings.notifiesMissedCalls = false
        pushCalls(world, 5, [Self.row(10, nowMs + 5, .missed)])
        await eventually("stored") { world.link.acknowledged.contains(5) }
        await aMoment()
        #expect(world.notifier.posted.count == 3)
        // The app is open, and was open after the call.
        world.settings = NotificationSettings()
        await world.controller.setForeground(true)
        pushCalls(world, 6, [Self.row(11, nowMs + 6, .missed)])
        await eventually("stored") { world.link.acknowledged.contains(6) }
        world.now += 60
        await world.controller.setForeground(false)
        pushCalls(world, 7, [Self.row(12, nowMs + 30_000, .missed)])
        await eventually("stored") { world.link.acknowledged.contains(7) }
        await aMoment()
        #expect(world.notifier.posted.count == 3)
    }

    @Test func theListTakesTheNewsAway() async throws {
        let world = world()
        let model = world.model()
        world.connect()
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        pushCalls(world, 1, [Self.row(1, nowMs, .missed), Self.row(2, nowMs + 1, .missed)])
        await eventually("badge") { model.missedCallCount == 2 && world.notifier.badge == 2 }
        // Calls is on the screen, but the app is not.
        model.callsAppeared()
        await aMoment()
        #expect(model.missedCallCount == 2)
        world.now += 10
        model.sceneChanged(isActive: true, isBackground: false)
        await eventually("seen") { model.missedCallCount == 0 && world.notifier.badge == 0 }
        #expect(world.notifier.clearedThreads.contains("calls"))
        // One that comes while it is looked at.
        pushCalls(world, 2, [Self.row(3, nowMs + 11_000, .missed)])
        await eventually("stored") { model.calls.first?.members.count == 3 }
        await eventually("seen too") { model.missedCallCount == 0 }
        model.callsDisappeared()
        pushCalls(world, 3, [Self.row(4, nowMs + 12_000, .missed)])
        await eventually("badge") { model.missedCallCount == 1 }
    }

    @Test func removedRowsStayAway() async throws {
        let world = world()
        let model = world.model()
        world.connect()
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        pushCalls(world, 1, [Self.row(1, nowMs, .incoming, "+15550100"), Self.row(2, nowMs + 1, .incoming, "+15550100"), Self.row(3, nowMs + 2, .outgoing, "+15550199")])
        await eventually("shown") { model.calls.count == 2 }
        model.deleteCall(try #require(model.calls.last))
        await eventually("gone") { model.calls.count == 1 }
        pushCalls(world, 2, [Self.row(1, nowMs, .incoming, "+15550100")])
        await eventually("acknowledged") { world.link.acknowledged.contains(2) }
        await aMoment()
        #expect(model.calls.count == 1)
    }

    @Test func permissionIsSaidOnce() async throws {
        var isDenied = true
        let world = world(calls: { _ in
            if isDenied { throw LinkError.remote(.permissionDenied) }
            return SBCallLogPage()
        }, contacts: { _ in throw LinkError.remote(.permissionDenied) })
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        let model = world.model(defaults: defaults)
        world.connect()
        await eventually("said") { model.showsAccessNotice(.calls) && model.showsAccessNotice(.contacts) }
        model.dismissAccessNotice(.calls)
        #expect(!model.showsAccessNotice(.calls) && model.showsAccessNotice(.contacts))
        // Still denied in the next session and the next launch: not said again.
        world.connect(.bluetooth)
        await eventually("asked") { world.link.callRequestsForLog.count == 2 }
        await aMoment()
        #expect(!model.showsAccessNotice(.calls) && model.callAccess == .denied)
        isDenied = false
        world.connect()
        await eventually("allowed") { model.callAccess == .allowed }
        #expect(!model.showsAccessNotice(.calls))
        isDenied = true
        world.connect(.bluetooth)
        await eventually("news") { model.showsAccessNotice(.calls) }
    }

    @Test func anOldPhoneIsNoProblem() async throws {
        let world = world(calls: { _ in throw LinkError.remote(.unsupported) }, contacts: { _ in throw LinkError.remote(.unsupported) })
        let model = world.model()
        world.connect()
        await eventually("asked") { world.link.callRequestsForLog.count == 1 && world.link.contactTokens.count == 1 }
        await aMoment()
        #expect(model.callAccess == .unknown && !model.showsAccessNotice(.calls) && !model.showsAccessNotice(.contacts))
    }

    // MARK: The list

    @Test func repeatsAreGrouped() {
        func call(_ n: Int, _ address: String, _ kind: CallLogKind, minutes: Int) -> CallSnapshot {
            CallSnapshot(id: UUID(), address: address, date: Date(timeIntervalSince1970: 1_800_000_000 - Double(minutes) * 60), duration: n, kind: kind, subscriptionID: 1)
        }
        let anna = Contact(id: "a", name: "Anna", phones: [])
        let calls = [
            call(1, "+15550100", .missed, minutes: 0), call(2, "0015550100", .missed, minutes: 1), call(3, "+15550100", .incoming, minutes: 2),
            call(4, "+15550100", .outgoing, minutes: 3), call(5, "+19990001111", .incoming, minutes: 4), call(6, "+19990002222", .incoming, minutes: 5),
            call(7, "", .incoming, minutes: 6), call(8, "", .incoming, minutes: 7), call(9, "+15550100", .missed, minutes: 8), call(10, "+15550100", .missed, minutes: 60 * 48),
        ]
        let records = CallRecord.grouped(calls, contact: { $0.hasPrefix("+1999") ? anna : nil }, sim: { $0 == 1 ? .one : nil })
        #expect(records.map(\.count) == [2, 2, 2, 1, 1, 1, 1])
        #expect(records.map(\.kind) == [.missed, .incoming, .incoming, .incoming, .incoming, .missed, .missed])
        // Two numbers of one person belong together, two withheld ones do not, and days do not mix.
        #expect(records[2].contact == anna && records[2].members.map(\.duration) == [5, 6] && records[3].canCall == false)
        #expect(records[0].id == calls[0].id && records[0].sim == .one)
    }

    // MARK: Contacts

    @Test func aFullSyncInPages() async throws {
        var asked: [String] = []
        let world = world(contacts: { token in
            asked.append(token)
            var page = SBContactsPage()
            switch token {
            case "": (page.contacts, page.hasMore_p, page.nextToken) = ([Self.contact("a", "Anna", [("0912 555 0132", "+989125550132")])], true, "t1")
            default: (page.contacts, page.hasMore_p, page.nextToken) = ([Self.contact("b", "Ben", [("+15550100", "+15550100")]), Self.contact("none", "No number", [])], false, "t2")
            }
            return page
        })
        let model = world.model()
        world.connect()
        await eventually("both") { model.contacts.map(\.name) == ["Anna", "Ben"] }
        #expect(asked == ["", "t1"])
        let progress = try await world.store().contactProgress()
        #expect(progress.token == "t2" && !progress.isFull && progress.finishedAt == world.now)
        // Names everywhere, in other notations too.
        #expect(model.contact(forNumber: "+98 912 555 0132")?.name == "Anna" && model.contact(forNumber: "09125550132")?.name == "Anna")
        #expect(model.contact(forNumber: "5550100") == nil, "seven digits match no nine")
        // The next session: nothing is due.
        world.connect(.bluetooth)
        await eventually("calls asked") { world.link.callRequestsForLog.count == 2 }
        await aMoment()
        #expect(asked.count == 2)
        // A day later.
        world.now += 24 * 3600
        world.connect()
        await eventually("asked for changes") { asked.last == "t2" && asked.count == 3 }
    }

    @Test func anInterruptedFullSyncGoesOnAndDropsWhatIsGone() async throws {
        var isBroken = true
        var generation = 1
        let world = world(contacts: { token in
            var page = SBContactsPage()
            if generation == 1 {
                page.contacts = [Self.contact("a", "Anna", [("1", "+15550001")]), Self.contact("old", "Old", [("2", "+15550002")])]
                page.nextToken = "g1"
                return page
            }
            if token == "g1" { throw LinkError.remote(.invalidArgument) }
            if token.isEmpty {
                (page.contacts, page.hasMore_p, page.nextToken) = ([Self.contact("a", "Anna 2", [("1", "+15550001")])], true, "g2-1")
                return page
            }
            if isBroken { throw LinkError.connectionLost }
            (page.contacts, page.nextToken) = ([Self.contact("c", "Cem", [("3", "+15550003")])], "g2-2")
            return page
        })
        let model = world.model()
        world.connect()
        await eventually("first") { model.contacts.count == 2 }
        // The token is not valid any more (the phone's index was made anew), and the sync breaks in the middle.
        generation = 2
        world.now += 25 * 3600
        world.connect()
        await eventually("broken") { world.link.contactTokens.suffix(3) == ["g1", "", "g2-1"] }
        await aMoment()
        #expect(Set(model.contacts.map(\.name)) == ["Anna 2", "Old"], "nobody is dropped before the end")
        isBroken = false
        world.connect()
        await eventually("goes on where it was") { model.contacts.map(\.name) == ["Anna 2", "Cem"] }
        #expect(world.link.contactTokens.last == "g2-1")
        #expect(try await world.store().contactProgress().token == "g2-2")
    }

    @Test func aPhoneThatRefusesEveryTokenIsNotAskedForEver() async throws {
        let world = world(contacts: { _ in throw LinkError.remote(.invalidArgument) })
        try await world.store().setContactProgress(ContactProgress(token: "x", generation: 1, isFull: false, finishedAt: nil, hasExtras: true))
        world.connect()
        await eventually("twice") { world.link.contactTokens == ["x", ""] }
        await aMoment()
        #expect(world.link.contactTokens.count == 2)
    }

    @Test func aPhoneThatNeverEndsIsLeft() async throws {
        let world = world(contacts: { _ in
            var page = SBContactsPage()
            (page.hasMore_p, page.nextToken) = (true, "same")
            return page
        })
        world.connect()
        await eventually("asked") { world.link.contactTokens.count == 2 }
        await aMoment()
        #expect(world.link.contactTokens == ["", "same"])
    }

    @Test func pushedChanges() async throws {
        let world = world(contacts: { _ in
            var page = SBContactsPage()
            (page.contacts, page.nextToken) = ([Self.contact("a", "Anna", [("1", "+15550001")]), Self.contact("b", "Ben", [("2", "+15550002")])], "t1")
            return page
        })
        let model = world.model()
        world.connect()
        await eventually("synced") { model.contacts.count == 2 }
        world.link.deliver(1) {
            $0.contactsPage.contacts = [Self.contact("a", "Anna K.", [("1", "+15550009")]), Self.contact("b", "", [], deleted: true)]
            $0.contactsPage.nextToken = "t2"
        }
        await eventually("changed") { model.contacts.map(\.name) == ["Anna K."] }
        #expect(world.link.acknowledged == [1])
        #expect(try await world.store().contactProgress().token == "t2")
        #expect(model.contact(forNumber: "+15550009")?.id == "a" && model.contact(forNumber: "+15550001") == nil)
    }

    /// Before the first sync a push cannot be used; the phone is told, and asked at the next session.
    @Test func aPushWithoutATokenIsRefused() async throws {
        let world = world(contacts: { _ in throw LinkError.connectionLost })
        world.connect()
        world.link.deliver(1) { $0.contactsPage.contacts = [Self.contact("a", "Anna", [("1", "+15550001")])] }
        await eventually("refused") { world.link.refused == [1: .unsupported] }
        #expect(try await world.store().contacts().isEmpty)
    }

    @Test func pictures() async throws {
        let jpeg = UIGraphicsImageRenderer(size: CGSize(width: 96, height: 96), format: { $0.scale = 1; return $0 }(UIGraphicsImageRendererFormat())).jpegData(withCompressionQuality: 0.4) { $0.fill(CGRect(x: 0, y: 0, width: 96, height: 96)) }
        let world = world(contacts: { _ in
            var page = SBContactsPage()
            page.contacts = [
                Self.contact("a", "Anna", [("1", "+15550001")], photo: jpeg), Self.contact("b", "Broken", [("2", "+15550002")], photo: Data("no picture".utf8)),
                Self.contact("c", "Large", [("3", "+15550003")], photo: Data(count: 9000)),
            ]
            page.nextToken = "t"
            return page
        })
        let model = world.model()
        world.connect()
        await eventually("synced") { model.contacts.count == 3 }
        #expect(model.contacts.map { $0.photoKey != nil } == [true, true, false])
        #expect(await model.photos.image("a")?.size.width == 96 && model.photos.cached("a") != nil)
        #expect(await model.photos.image("b") == nil)
        #expect(await model.photos.image("nobody") == nil)
        world.link.deliver(1) { $0.contactsPage.contacts = [Self.contact("a", "Anna", [("1", "+15550001")])] }
        await eventually("picture gone") { model.contacts.first.map { $0.photoKey == nil } == true && model.photos.cached("a") == nil }
        #expect(try await world.store().photo("a") == nil)
    }

    @Test(arguments: [
        ("+989125550132", "a"), ("09125550132", "a"), ("00989125550132", "a"), ("۰۹۱۲۵۵۵۰۱۳۲", "a"), ("12345", "short"), ("2345", nil), ("912345", nil),
        ("+15551234567", "twin1"), ("+4475550001", nil), ("MyBank", nil), ("", nil), ("*100#", nil), ("+491701234567", "g"), ("01701234567", "g"), ("5551234567", "twin1"),
    ] as [(String, String?)]) func matching(address: String, key: String?) {
        func contact(_ key: String, _ normalized: String) -> ContactSnapshot {
            ContactSnapshot(lookupKey: key, name: key, numbers: [ContactNumber(number: normalized, normalized: normalized, label: "")])
        }
        let matcher = ContactMatcher([
            contact("a", "+989125550132"), contact("short", "12345"), contact("twin2", "+15551234567"), contact("twin1", "+15551234567"),
            contact("x", "+447775550001"), contact("y", "+337775550001"), contact("g", "+491701234567"), contact("none", ""),
        ])
        // Two contacts with the very same number: by the last nine digits that is not exactly one.
        #expect(matcher.find(address) == (address == "5551234567" ? nil : key))
    }

    @Test func theNameIsInCallKitAndInTheNotification() async throws {
        let world = world(contacts: { _ in
            var page = SBContactsPage()
            (page.contacts, page.nextToken) = ([Self.contact("a", "Anna", [("+1 555 0100", "+15550100")])], "t")
            return page
        })
        let model = world.model()
        // It rings before the contacts are read: CallKit gets the number at once and the name a moment later.
        world.link.set(.searching)
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        #expect(world.system.names.isEmpty)
        world.connect(.bluetooth)
        await eventually("named") { world.system.names[world.system.ids[0]] == "Anna" }
        world.link.call(2, .ended, reason: .remote)
        await eventually("over") { world.system.shown.isEmpty }
        world.link.call(1, .ringing, "d")
        await eventually("named at once") { world.system.names[world.system.ids.last ?? UUID()] == "Anna" && world.system.ids.count == 2 }
        pushCalls(world, 5, [Self.row(1, nowMs, .missed, "+15550100")])
        await eventually("announced") { world.notifier.posted.last?.title == "Anna" }
        world.link.deliverSMS(6, id: 1, from: "+15550100", "hi")
        await eventually("text") { world.notifier.posted.last?.title == "Anna" && world.notifier.posted.count == 2 }
        await eventually("thread") { model.threads.first?.displayName == "Anna" }
    }

    // MARK: Unpairing, storage

    @Test(arguments: ["here", "by the phone"]) func unpairingForgetsThePeople(how: String) async throws {
        let world = world(contacts: { _ in
            var page = SBContactsPage()
            (page.contacts, page.nextToken) = ([Self.contact("a", "Anna", [("1", "+15550001")])], "t")
            return page
        })
        let model = world.model()
        world.connect()
        await eventually("synced") { model.contacts.count == 1 }
        pushCalls(world, 1, [Self.row(1, nowMs, .missed)])
        await eventually("calls") { model.calls.count == 1 }
        if how == "here" { #expect(await model.unpair()) } else { world.link.set(.unpaired) }
        await eventually("gone") { model.contacts.isEmpty && model.calls.isEmpty && model.missedCallCount == 0 }
        let store = await world.store()
        #expect(try await store.contacts().isEmpty)
        #expect(try await store.calls(limit: 10).isEmpty)
        #expect(try await store.contactProgress() == ContactProgress())
        // A new pairing begins at the beginning.
        world.connect()
        await eventually("full again") { world.link.contactTokens == ["", ""] && world.link.callRequestsForLog.last?.sinceDateMs == 0 }
    }

    /// The store of the version before, with messages in it, opens and keeps them.
    @Test func theOldStoreOpens() async throws {
        let url = URL.temporaryDirectory.appending(path: "\(UUID().uuidString).store")
        do {
            let old = try ModelContainer(
                for: StoredThread.self, StoredMessage.self, StoredValue.self, configurations: ModelConfiguration(url: url, cloudKitDatabase: .none)
            )
            let context = ModelContext(old)
            let thread = StoredThread(address: "+15550100")
            thread.hasMessages = true
            context.insert(thread)
            try context.save()
        }
        let store = try await MessageStore.open { try MessageStore.container(ModelConfiguration(url: url, cloudKitDatabase: .none)) }
        #expect(try await store.threads(limit: 10).map(\.address) == ["+15550100"])
        _ = try await store.addCalls([PhoneCall(id: 1, address: "1", dateMs: 5, kind: .missed)], newSince: .distantPast)
        #expect(try await store.newMissedCount() == 1)
    }

    @Test func aFailedWriteIsNotAcknowledged() async throws {
        struct Broken: Error {}
        let failing = Failing()
        let world = World(makeStore: {
            if await failing.isBroken { throw Broken() }
            return try await MessageStore.inMemory()
        })
        world.controller.launch()
        world.connect(.bluetooth)
        pushCalls(world, 1, [Self.row(1, nowMs, .missed)])
        await aMoment()
        #expect(world.link.acknowledged.isEmpty)
        await failing.repair()
        await eventually("stored later") { world.link.acknowledged == [1] }
    }

    private actor Failing {
        private(set) var isBroken = true
        func repair() { isBroken = false }
    }

    @Test func responses() {
        let call = UUID()
        func response(_ action: String, _ identifier: String) -> NotificationResponse? {
            NotificationResponse(action: action, thread: "calls", identifier: identifier, text: nil)
        }
        #expect(response(NotificationAction.callBack, "missed-\(call.uuidString)") == .callBack(call))
        #expect(response(NotificationAction.message, "missed-\(call.uuidString)") == .messageCaller(call))
        #expect(response("com.apple.UNNotificationDefaultActionIdentifier", "missed-calls") == .openCalls)
        #expect(response(NotificationAction.callBack, "missed-calls") == nil && response("com.apple.UNNotificationDismissActionIdentifier", "missed-calls") == nil)
    }

    @Test func aNotificationLeadsToTheCall() async throws {
        let world = world()
        let model = world.model()
        world.connect()
        model.finishOnboarding()
        await eventually("asked") { world.link.callRequestsForLog.count == 1 }
        pushCalls(world, 1, [Self.row(1, nowMs, .missed, "+15550142", sim: 1)])
        await eventually("stored") { model.calls.count == 1 }
        let id = try #require(model.calls.first?.id)
        await model.handle(.messageCaller(id))
        await eventually("conversation") { model.selectedTab == .messages && model.messagesPath.count == 1 }
        await model.handle(.openCalls)
        #expect(model.selectedTab == .calls)
        await model.handle(.callBack(id))
        await eventually("called") { world.link.placed.map(\.address) == ["+15550142"] }
        // Gone meanwhile: nothing happens.
        await model.handle(.callBack(UUID()))
        #expect(world.link.placed.count == 1)
    }

    @Test func searching() {
        let contact = Contact(name: "علی كريمي", phones: [PhoneNumber(label: .mobile, number: "0912 555 0132")])
        #expect(contact.matches("کریمی") && contact.matches("علی") && contact.matches("0912555") && contact.matches("۵۵۵") && !contact.matches("حسن"))
        #expect(Contact(name: "Zoë Müller", phones: []).matches("zoe mull") && !Contact(name: "A", phones: [PhoneNumber(label: .home, number: "55")]).matches("5"))
        let sorted = [Contact(name: "9 Lives", phones: []), Contact(name: "bob", phones: []), Contact(name: "Ann", phones: [])].sorted { Contact.order($0, $1) }
        #expect(sorted.map(\.name) == ["Ann", "bob", "9 Lives"])
    }
}
