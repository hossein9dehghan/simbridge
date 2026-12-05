import Foundation
import Intents
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct SecondLineTests {
    private let world = World()

    private func start(connected: Bool = true) async -> (AppModel, SecondLine) {
        let model = world.model()
        world.controller.launch()
        world.link.set(.searching)
        if connected { world.connect() }
        await eventually("ready") { !model.isLoading && !model.showsOnboarding && (!connected || world.controller.status.transport != nil) }
        return (model, SecondLine(model: model, timing: .init(connect: .milliseconds(200), load: .milliseconds(200), poll: .milliseconds(10))))
    }

    private func recipient(_ number: String = "+15550100") -> RecipientEntity { RecipientEntity(id: number, name: nil) }

    @Test func sendsThroughThePhone() async throws {
        let (_, line) = await start()
        try await line.send("  Hello \n", to: recipient(), sim: nil)
        #expect(world.link.sent.map(\.body) == ["Hello"] && world.link.sent.map(\.address) == ["+15550100"])
        #expect(world.link.sent.first?.subscriptionID == 0)
    }

    @Test func answersWithTheSimOfTheConversationOrTheChosenOne() async throws {
        let (_, line) = await start()
        world.link.tell {
            $0.simList.sims = [1, 2].map { id in
                var sim = SBSim()
                sim.subscriptionID = .init(id)
                sim.slotIndex = .init(id - 1)
                return sim
            }
        }
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x", subscription: 2)
        await eventually("stored") { world.link.acknowledged == [1] && world.controller.phone.sims.count == 2 }
        try await line.send("a", to: recipient(), sim: nil)
        try await line.send("b", to: recipient(), sim: .one)
        #expect(world.link.sent.map(\.subscriptionID) == [2, 1])
    }

    @Test func withoutAConnectionNothingIsSentStoredOrLeftForLater() async throws {
        let (_, line) = await start(connected: false)
        await #expect(throws: SecondLineError.notConnected) { try await line.send("Hello", to: recipient(), sim: nil) }
        #expect(world.link.sent.isEmpty)
        #expect(try await world.store().onlyThread() == nil)
        #expect(world.notifier.posted.isEmpty)
    }

    @Test func waitsForTheConnectionOfAnAppThatWasStartedForIt() async throws {
        let (_, line) = await start(connected: false)
        async let sent: Void = line.send("Hello", to: recipient(), sim: nil)
        try? await Task.sleep(for: .milliseconds(50))
        world.connect()
        try await sent
        #expect(world.link.sent.count == 1)
    }

    @Test func saysWhatCannotWork() async {
        let (_, line) = await start()
        #expect(throws: SecondLineError.cannotReply) { try line.check(recipient("MyBank"), sim: nil) }
        await #expect(throws: SecondLineError.emptyMessage) { try await line.send(" ", to: recipient(), sim: nil) }
        #expect(throws: SecondLineError.emergency) { try line.call(recipient("112"), sim: nil) }
        #expect(throws: SecondLineError.cannotCall) { try line.call(recipient("*100#"), sim: nil) }
        world.link.answer = { _ in throw LinkError.remote(.internal) }
        await #expect(throws: SecondLineError.notSent) { try await line.send("a", to: recipient(), sim: nil) }
        world.link.answer = { _ in throw LinkError.timedOut }
        await #expect(throws: SecondLineError.notConfirmed) { try await line.send("b", to: recipient(), sim: nil) }
        // The controller still waits for the confirmation; the world has to outlive that.
        await eventually("reported") { world.notifier.posted.count == 2 }
        world.link.set(.unpaired)
        await eventually("unpaired") { world.controller.status.isPaired == false }
        #expect(throws: SecondLineError.notPaired) { try line.call(recipient(), sim: nil) }
        #expect(world.system.shown.isEmpty)
    }

    @Test func callsThroughCallKit() async throws {
        let (_, line) = await start()
        try line.call(recipient(), sim: nil)
        await eventually("placed") { world.link.placed.map(\.address) == ["+15550100"] }
        #expect(world.system.shown.count == 1)
    }

    @Test func findsNumbersAndOffersOnlyPeopleWithNames() async {
        let (model, line) = await start()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x")
        world.link.deliverSMS(2, id: 2, from: "MyBank", "x", dateMs: 1_800_000_001_000)
        await eventually("listed") { model.threads.count == 2 }
        #expect(line.suggested().isEmpty)
        #expect(line.recipients(matching: "۰۹۱۲ ۵۵۵ ۰۱۳۲").map(\.id) == ["0912 555 0132"])
        #expect(line.recipients(matching: "MyBank").isEmpty && line.recipients(matching: "").isEmpty)
        #expect(line.recipients(matching: "5550100").map(\.id) == ["5550100"])
        #expect(line.recipient("+15550100").spoken == BidiText.isolatedLTR("+15550100"))
    }

    @Test func recentsNeverShowACallWithoutAPhone() async {
        let model = world.model()
        world.controller.launch()
        world.link.set(.unpaired)
        await eventually("unpaired") { world.controller.status.isPaired == false }
        model.callFromRecents(number: "+15550100")
        await aMoment()
        #expect(model.callProblem == .notConnected && world.system.shown.isEmpty && model.activeCall == nil)
    }

    @Test func recentsCallBack() async {
        let (model, _) = await start()
        model.callFromRecents(number: "+15550100")
        await eventually("placed") { world.link.placed.map(\.address) == ["+15550100"] }
        await eventually("shown") { model.activeCall != nil }
        model.callFromRecents(number: "+15550111")
        #expect(model.callProblem == .busy)
        #expect(world.link.placed.count == 1)
    }

    @Test func withheldEntriesOfRecentsSaySo() async {
        let (model, _) = await start()
        model.callFromRecents(number: nil)
        #expect(model.callProblem == .invalidNumber)
    }

    @Test func aWidgetOpensOnlyAConversationThatIsStillThere() async {
        let (model, _) = await start()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x")
        await eventually("listed") { model.threads.count == 1 }
        let id = model.threads[0].id
        model.selectedTab = .settings
        model.open(GlanceLink.thread(UUID()).url)
        await eventually("messages") { model.selectedTab == .messages }
        #expect(model.messagesPath.isEmpty)
        model.open(GlanceLink.thread(id).url)
        await eventually("opened") { model.messagesPath == [id] }
        model.open(GlanceLink.calls.url)
        #expect(model.selectedTab == .calls)
    }

    /// Siri and Shortcuts read both languages from these tables.
    @Test func everySentenceHasItsTranslation() throws {
        let persian = try #require(Bundle.main.path(forResource: "fa", ofType: "lproj").flatMap { Bundle(path: $0) })
        for (table, keys) in [
            ("Intents", ["Send Message on Second Line", "Call on Second Line", "Who is it for?", "Person", "Send “%@” to %@ on the second line?"]),
            ("Glance", ["Connected", "Not connected", "Ringing on the Android phone", "Second line"]),
        ] {
            for key in keys { #expect(persian.localizedString(forKey: key, value: "missing", table: table) != "missing", "\(key)") }
        }
    }
}
