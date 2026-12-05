import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// The iPhone's contacts under the test's control.
nonisolated final class FakeBook: ContactBook, @unchecked Sendable {
    private let lock = NSLock()
    private var _access = BookAccess.full
    private var _contacts: [BookContact] = []
    private var _added: [NewContact] = []
    private var _extended: [String: [ContactNumber]] = [:]
    private var _asked = 0
    private var _reads = 0
    private var _fails = false
    private var _answer = BookAccess.full
    let changes: AsyncStream<Void>
    private let changed: AsyncStream<Void>.Continuation

    init(_ contacts: [BookContact] = [], access: BookAccess = .full) {
        (changes, changed) = AsyncStream.makeStream()
        _contacts = contacts
        _access = access
    }

    private func locked<T>(_ body: () -> T) -> T { lock.withLock(body) }
    var added: [NewContact] { locked { _added } }
    var extended: [String: [ContactNumber]] { locked { _extended } }
    var asked: Int { locked { _asked } }
    var reads: Int { locked { _reads } }
    func set(_ access: BookAccess) { locked { _access = access } }
    func answer(_ access: BookAccess) { locked { _answer = access } }
    func set(fails: Bool) { locked { _fails = fails } }
    func set(_ contacts: [BookContact]) {
        locked { _contacts = contacts }
        changed.yield()
    }

    func access() -> BookAccess { locked { _access } }
    func request() async -> BookAccess {
        locked {
            _asked += 1
            _access = _answer
            return _access
        }
    }
    func all() async throws -> [BookContact] {
        try lock.withLock {
            _reads += 1
            if _fails { throw CocoaError(.fileReadNoPermission) }
            return _contacts
        }
    }
    func photo(_ id: String) async -> Data? { nil }
    func add(_ contact: NewContact) async throws {
        try lock.withLock {
            if _fails { throw CocoaError(.fileWriteNoPermission) }
            _added.append(contact)
        }
    }
    func add(_ numbers: [ContactNumber], to id: String) async throws { locked { _extended[id, default: []] += numbers } }
}

private func book(_ id: String, _ name: String, _ numbers: String..., photo: Bool = false) -> BookContact {
    BookContact(id: id, name: name, numbers: numbers.map { ContactNumber(number: $0, normalized: ContactMatcher.plain($0), label: "mobile") }, hasPhoto: photo)
}

private func phone(_ key: String, _ name: String, _ numbers: String...) -> ContactSnapshot {
    ContactSnapshot(lookupKey: key, name: name, numbers: numbers.map { ContactNumber(number: $0, normalized: ContactMatcher.plain($0), label: "home") })
}

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct MergeTests {
    private func directory(_ iPhone: [BookContact], _ android: [ContactSnapshot], photos: Set<String> = []) -> ContactDirectory {
        let directory = ContactDirectory()
        directory.load(android, photos: photos)
        directory.load(book: iPhone)
        return directory
    }

    @Test func onePersonOnBothPhonesIsOneRowWithBothNames() throws {
        let all = directory([book("i", "Maya Chen", "(415) 555-0132")], [phone("a", "Maya Design", "+14155550132", "+14155550177")], photos: ["a"])
        let maya = try #require(all.contacts.first)
        #expect(all.contacts.count == 1)
        #expect(maya.name == "Maya Chen" && maya.otherName == "Maya Design")
        #expect(maya.places == [.iPhone, .android] && maya.id == "a" && maya.bookID == "i")
        #expect(maya.phones.map(\.number) == ["(415) 555-0132", "+14155550177"], "the iPhone's notation, each number once")
        #expect(maya.phones.map(\.label) == [.mobile, .home])
        #expect(maya.photoKey == "a", "the Android picture when the iPhone has none")
        #expect(all.contact(forNumber: "+1 415 555 0177")?.name == "Maya Chen")
        #expect(all.contact(forNumber: "0014155550132") != nil)
        #expect(all.contact("iphone:i")?.id == "a", "known under both ids")
        #expect(maya.matches("design") && maya.matches("chen"))
    }

    @Test func theSameNameIsNotShownTwice() {
        let all = directory([book("i", "علي  کريمي", "+989125550132")], [phone("a", "علی  کریمی", "09125550132")])
        #expect(all.contacts.count == 1 && all.contacts[0].otherName == nil)
    }

    @Test func withoutACommonNumberTheyAreTwo() {
        let all = directory([book("i", "Maya", "+14155550132")], [phone("a", "Maya", "+14155550199")])
        #expect(all.contacts.count == 2)
        #expect(all.contacts.allSatisfy { $0.places.count == 1 })
        #expect(Set(all.contacts.map(\.id)) == ["a", "iphone:i"])
    }

    @Test func aSharedLandlineDoesNotMakeOnePersonOfAFamily() {
        // Both have a number of their own and no word of their names in common.
        let two = directory([book("i", "Reza", "+982155500146", "+989350000001")], [phone("a", "Mom", "+982155500146", "+989120000002")])
        #expect(two.contacts.count == 2)
        // Two of the iPhone share the number of one on Android: only one of them can be that person.
        let three = directory(
            [book("1", "Reza", "+982155500146"), book("2", "Mom", "+982155500146", "+989120000002")], [phone("a", "Mother", "+982155500146", "+989120000002")]
        )
        #expect(three.contacts.count == 2)
        #expect(three.contacts.first { $0.places.count == 2 }?.name == "Mom", "more numbers in common")
    }

    @Test func nineDigitsCountOnlyWhenNobodyElseHasThem() {
        let one = directory([book("i", "Sara", "09195550198")], [phone("a", "سارا", "+989195550198")])
        #expect(one.contacts.count == 1)
        let two = directory([book("i", "Sara", "09195550198")], [phone("a", "سارا", "+989195550198"), phone("b", "Other", "+449195550198")])
        #expect(two.contacts.count == 3)
        // Short codes only when they are equal.
        #expect(directory([book("i", "Bank", "123")], [phone("a", "Info", "0123")]).contacts.count == 2)
        #expect(directory([book("i", "Bank", "123")], [phone("a", "Info", "123")]).contacts.count == 1)
    }

    @Test func theIPhonesNameWinsForANumberOnBoth() {
        // Not one person (each has another number), yet the number is on both.
        let all = directory([book("i", "Reza", "+982155500146", "+989350000001")], [phone("a", "Mom", "+982155500146", "+989120000002")])
        #expect(all.contact(forNumber: "+982155500146")?.name == "Reza")
        #expect(all.contact(forNumber: "+989120000002")?.name == "Mom")
    }

    @Test func duplicatesOfOnePhoneStay() {
        let all = directory([book("1", "Ann", "+15550100"), book("2", "Ann", "+15550100")], [phone("a", "Ann", "+15550100"), phone("b", "Ann", "+15550100")])
        #expect(all.contacts.count == 2, "paired one to one")
    }

    @Test func manyContacts() {
        let start = ContinuousClock.now
        let all = directory(
            (0..<3000).map { book("i\($0)", "Person \($0)", "+1415\(5_550_000 + $0)") }, (0..<3000).map { phone("a\($0)", "P \($0)", "415\(5_550_000 + $0)") }
        )
        #expect(all.contacts.count == 3000)
        #expect(ContinuousClock.now - start < .seconds(8), "also on a busy Mac")
    }

    @Test func searchIgnoresKeyboardsMarksAndHalfSpaces() {
        #expect(SearchText.contains("می‌رسد", "میرسد"))
        #expect(SearchText.contains("می‌رسد", "مي رسد"))
        #expect(SearchText.contains("كتابِ آبی", "کتاب ابي"))
        #expect(SearchText.contains("کُـتاب", "کتاب"))
        #expect(SearchText.contains("رمز ۱۲۳۴", "1234") && SearchText.contains("code 1234", "٢٣"))
        #expect(SearchText.contains("Zoë", "zoe") && !SearchText.contains("a b", "ab"))
        #expect(SearchText.contains("مسؤول", "مسوول") && SearchText.contains("خانهٔ", "خانه"))
    }
}

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct ContactBookTests {
    private func model(_ world: World, _ book: FakeBook) -> AppModel {
        AppModel(controller: world.controller, calls: world.calls, notifier: world.notifier, book: book, defaults: UserDefaults(suiteName: UUID().uuidString)!)
    }

    @Test func readWithoutAskingAndReadAgainWhenSomethingChanges() async {
        let world = World(), contacts = FakeBook([book("i", "Maya", "+14155550132")])
        let model = model(world, contacts)
        await eventually("read") { model.contacts.map(\.name) == ["Maya"] }
        #expect(contacts.asked == 0)
        contacts.set([book("i", "Maya Chen", "+14155550132"), book("j", "Ben", "+14155550133")])
        await eventually("changed") { model.contacts.map(\.name) == ["Ben", "Maya Chen"] }
        #expect(world.link.requests.isEmpty, "nothing of them is sent")
    }

    @Test func notAskedAtLaunchButWhenTheUserWantsIt() async {
        let world = World(), contacts = FakeBook([book("i", "Maya", "+14155550132")], access: .notAsked)
        contacts.answer(.limited)
        let model = model(world, contacts)
        await aMoment()
        #expect(contacts.asked == 0 && contacts.reads == 0 && model.contacts.isEmpty && model.showsBookOffer)
        await model.askForBook()
        await eventually("read") { model.contacts.count == 1 && model.bookAccess == .limited }
        #expect(!model.showsBookOffer && contacts.asked == 1)
        // Taken away in Settings.
        contacts.set(.denied)
        contacts.set([])
        await eventually("gone") { model.contacts.isEmpty && model.bookAccess == .denied }
    }

    @Test func theOfferCanBeRefused() async {
        let model = model(World(), FakeBook(access: .notAsked))
        model.dismissBookOffer()
        #expect(!model.showsBookOffer)
    }

    @Test func aLockedIPhoneKeepsWhatWasRead() async {
        let contacts = FakeBook([book("i", "Maya", "+14155550132")])
        let model = model(World(), contacts)
        await eventually("read") { model.contacts.count == 1 }
        contacts.set(fails: true)
        contacts.set([])
        await aMoment()
        #expect(model.contacts.count == 1)
    }

    @Test func namesEverywhereComeFromTheMergedDirectory() async {
        let world = World(), contacts = FakeBook([book("i", "Maya", "+15550100")])
        let model = model(world, contacts)
        world.controller.launch()
        await eventually("read") { !model.contacts.isEmpty }
        world.connect()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "hello")
        await eventually("thread") { model.threads.first?.displayName == "Maya" }
        await eventually("notified") { world.notifier.posted.contains { $0.title == "Maya" } }
        #expect(world.calls.contactName("+15550100") == "Maya")
        #expect(world.controller.directory.contact(forNumber: "15550100")?.name == "Maya")
    }

    // MARK: Adding

    private static let contact = NewContact(givenName: "Zed", familyName: "New", numbers: [ContactNumber(number: "+1 555 987 6543", normalized: "", label: "work")])

    private func saved(_ key: String = "k") -> SBEnvelope {
        var reply = SBEnvelope()
        reply.contactSaved.lookupKey = key
        return reply
    }

    private func wishes(_ link: FakeLink) -> [SBSaveContact] {
        link.requests.compactMap { if case .saveContact(let save) = $0.payload { save } else { nil } }
    }

    @Test func toTheIPhoneOnly() async {
        let world = World(), contacts = FakeBook()
        let model = model(world, contacts)
        #expect(await model.add(Self.contact, to: [.iPhone]) == nil)
        #expect(contacts.added == [Self.contact])
        #expect(model.drafts.isEmpty && wishes(world.link).isEmpty)
    }

    @Test func toBothPhonesAndTheCopyArrives() async throws {
        let world = World(), contacts = FakeBook()
        let model = model(world, contacts)
        world.link.answer = { [saved] in if case .saveContact = $0.payload { saved("k") } else { FakeLink.accept($0) } }
        world.controller.launch()
        world.connect()
        // The first sync drops what is not in it.
        await eventually("connected and synced") { model.connection == .connected && model.contactAccess == .allowed }
        #expect(await model.add(Self.contact, to: [.iPhone, .android]) == nil)
        await eventually("saved") { model.drafts.first?.state == .saved }
        let wish = try #require(wishes(world.link).first)
        #expect(wish.displayName == "Zed New" && wish.lookupKey.isEmpty && wish.numbers.map(\.number) == ["+1 555 987 6543"] && wish.numbers[0].label == "work")
        #expect(!wish.clientID.isEmpty && wish.clientID.count <= 64 && wish.clientID.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-") })
        #expect(contacts.added.count == 1)
        // The phone sends it like any other change.
        let store = await world.store()
        try? await store.applyContacts(
            [PhoneContact(lookupKey: "k", name: "Zed New", numbers: [ContactNumber(number: "+1 555 987 6543", normalized: "+15559876543", label: "work")])],
            progress: ContactProgress(), dropsOthers: false
        )
        world.controller.sync.onContacts()
        await eventually("no longer on the way") { model.drafts.isEmpty && model.contacts.map(\.name) == ["Zed New"] }
    }

    @Test func offlineItIsKeptAndSentOnceWithTheSameID() async throws {
        let world = World()
        let model = model(world, FakeBook())
        world.controller.launch()
        #expect(await model.add(Self.contact, to: [.android]) == nil)
        await eventually("waits") { model.drafts.map(\.state) == [.waiting] && model.sendingDraft == nil }
        let id = try #require(model.drafts.first?.id)
        // Kept in the store, for the next launch.
        let data = try #require(try await world.store().value("contactDrafts"))
        #expect(try JSONDecoder().decode([ContactDraft].self, from: data).map(\.id) == [id])
        // The answer gets lost with its session: the same id again.
        var attempts = 0
        world.link.answer = { [saved] in
            guard case .saveContact = $0.payload else { return FakeLink.accept($0) }
            attempts += 1
            if attempts == 1 { throw LinkError.connectionLost }
            return saved("k")
        }
        world.connect()
        await eventually("first attempt") { attempts == 1 }
        world.link.set(.searching)
        world.connect()
        await eventually("second attempt") { attempts == 2 }
        #expect(Set(wishes(world.link).map(\.clientID)) == [id])
        await eventually("saved") { model.drafts.first?.state == .saved }
    }

    @Test(arguments: [
        (SBError.Code.permissionDenied, ContactDraft.State.needsPermission), (.unsupported, .needsUpdate), (.invalidArgument, .refused), (.notFound, .gone),
    ])
    func whatThePhoneAnswersIsSaidAndNothingIsLost(_ code: SBError.Code, _ state: ContactDraft.State) async throws {
        let world = World()
        let model = model(world, FakeBook())
        var attempts = 0
        world.link.answer = {
            guard case .saveContact = $0.payload else { return FakeLink.accept($0) }
            attempts += 1
            throw LinkError.remote(code)
        }
        world.controller.launch()
        world.connect()
        await eventually("what a new session does is done") { !world.link.historyRequests.isEmpty }
        _ = await model.add(Self.contact, to: [.android])
        await eventually("said") { model.drafts.first?.state == state }
        #expect(attempts == 1)
        await aMoment()
        #expect(attempts == 1, "not again by itself on this session")
        // The user's touch, with the same id.
        model.retryDraft(try #require(model.drafts.first).id)
        await eventually("again") { attempts == 2 }
        #expect(Set(wishes(world.link).map(\.clientID)).count == 1)
        model.discardDraft(try #require(model.drafts.first).id)
        await eventually("discarded") { model.drafts.isEmpty }
        await eventually("from the store") { (try? await world.store().value("contactDrafts")).flatMap { $0 } == Data("[]".utf8) }
    }

    @Test func oneAtATimeInTheirOrder() async {
        let world = World()
        let model = model(world, FakeBook())
        world.controller.launch()
        for name in ["A", "B", "C"] { _ = await model.add(NewContact(givenName: name, numbers: Self.contact.numbers), to: [.android]) }
        var running = 0, most = 0
        world.link.answer = { [saved] in
            guard case .saveContact = $0.payload else { return FakeLink.accept($0) }
            running += 1
            most = max(most, running)
            try? await Task.sleep(for: .milliseconds(30))
            running -= 1
            return saved("k")
        }
        world.connect()
        await eventually("all") { model.drafts.count == 3 && model.drafts.allSatisfy { $0.state == .saved } }
        #expect(most == 1)
        #expect(wishes(world.link).map(\.displayName) == ["A", "B", "C"])
    }

    @Test func withoutAPairingOnlyTheUserSendsIt() async throws {
        let world = World()
        let model = model(world, FakeBook())
        world.controller.launch()
        _ = await model.add(Self.contact, to: [.android])
        world.link.set(.unpaired)
        await eventually("held") { model.drafts.first?.state == .held }
        world.link.answer = { [saved] in if case .saveContact = $0.payload { saved("k") } else { FakeLink.accept($0) } }
        world.connect()
        await aMoment()
        #expect(wishes(world.link).isEmpty && model.drafts.first?.state == .held)
        model.retryDraft(try #require(model.drafts.first).id)
        await eventually("sent") { model.drafts.first?.state == .saved }
    }

    @Test func oneMoreNumberForSomebodyWhoIsKnown() async throws {
        let world = World(), contacts = FakeBook([book("i", "Maya", "+15550100")])
        let model = model(world, contacts)
        world.link.answer = { [saved] in
            switch $0.payload {
            case .saveContact: return saved("a")
            case .contactsSyncRequest:
                var contact = SBContact(), number = SBPhoneNumber(), reply = SBEnvelope()
                number.number = "+15550100"
                number.normalized = "+15550100"
                contact.lookupKey = "a"
                contact.displayName = "Maya D"
                contact.numbers = [number]
                reply.contactsPage.contacts = [contact]
                reply.contactsPage.nextToken = "t"
                return reply
            default: return FakeLink.accept($0)
            }
        }
        world.controller.launch()
        world.connect()
        await eventually("merged") { model.connection == .connected && model.contacts.first?.places.count == 2 }
        let maya = try #require(world.controller.directory.contacts.first)
        #expect(maya.places.count == 2)
        #expect(await model.add(ContactNumber(number: "+1 555 0199", normalized: "", label: "home"), to: maya, in: maya.places) == nil)
        await eventually("sent") { wishes(world.link).count == 1 }
        let wish = try #require(wishes(world.link).first)
        #expect(wish.lookupKey == "a" && wish.displayName.isEmpty && wish.numbers.map(\.number) == ["+1 555 0199"])
        #expect(contacts.extended["i"]?.map(\.number) == ["+1 555 0199"])
    }

    @Test func aRefusedIPhoneSaysSoAndSendsNothing() async {
        let world = World(), contacts = FakeBook(access: .notAsked)
        contacts.answer(.denied)
        let model = model(world, contacts)
        #expect(await model.add(Self.contact, to: [.iPhone, .android]) == .bookDenied)
        #expect(model.drafts.isEmpty && contacts.added.isEmpty)
        contacts.set(.full)
        contacts.set(fails: true)
        #expect(await model.add(Self.contact, to: [.iPhone]) == .bookFailed)
    }

    @Test func aPersianNameIsWhole() {
        let name = NewContact(givenName: "مریم", familyName: "احمدی", numbers: []).displayName
        #expect(name.contains("مریم") && name.contains("احمدی"))
    }
}
