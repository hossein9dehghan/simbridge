import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct AppModelTests {
    @Test func aNewInstallationIsEmptyAndInOnboarding() async {
        let world = World()
        let model = world.model()
        world.controller.launch(isFreshInstall: true)
        world.link.set(.unpaired)
        await eventually("loaded") { !model.isLoading }
        #expect(model.showsOnboarding)
        #expect(model.threads.isEmpty && model.calls.isEmpty && model.contacts.isEmpty && model.unreadCount == 0)
        #expect(model.device.sims.isEmpty && model.device.battery == nil && model.device.lastSync == nil)
        #expect(!AppFeatures.callAudio)
    }

    @Test func aPairedLaunchShowsTheAppAtOnce() async {
        let world = World()
        let model = world.model()
        #expect(model.showsOnboarding)
        world.controller.launch()
        world.link.set(.searching)
        await eventually("app shown") { !model.showsOnboarding }
        // Locked or stopped says nothing about the pairing.
        world.link.set(.locked)
        await aMoment()
        #expect(!model.showsOnboarding)
    }

    @Test func pairingKeepsTheOnboardingUntilTheUserGoesOn() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.link.set(.unpaired)
        world.link.whilePairing = { world.link.set(.connecting, isPairing: true) }
        try await model.pair(with: PairingCodes.valid)
        world.connect()
        await eventually("connected") { model.connection == .connected }
        #expect(model.showsOnboarding)
        model.finishOnboarding()
        #expect(!model.showsOnboarding)
    }

    @Test func whenThePhoneEndsThePairingOnboardingSaysSoAndTheMessagesStay() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x")
        await eventually("stored") { world.link.acknowledged == [1] }
        await eventually("app shown") { !model.showsOnboarding }
        world.link.set(.unpaired)
        await eventually("onboarding") { model.showsOnboarding }
        #expect(model.lostPairing)
        #expect(try await world.store().onlyThread() != nil)
    }

    @Test func unpairingHereGoesToOnboardingWithoutAWarning() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x")
        await eventually("stored") { world.link.acknowledged == [1] }
        await eventually("app shown") { !model.showsOnboarding }
        #expect(await model.unpair())
        await aMoment()
        #expect(model.showsOnboarding && !model.lostPairing)
        await eventually("empty") { model.threads.isEmpty && model.unreadCount == 0 }
        world.link.unpairError = LinkError.storage(-1)
        #expect(await model.unpair() == false)
    }

    // MARK: The choice of connection (C-01)

    @Test func theChoiceIsKeptAndAppliedAtOnce() async {
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        let world = World()
        let model = world.model(defaults: defaults)
        #expect(model.connectionMode == .automatic && ConnectionSetting.load(defaults) == .automatic)
        for mode in [ConnectionMode.wifiOnly, .bluetoothOnly, .automatic, .wifiOnly] {
            model.setConnectionMode(mode)
            model.setConnectionMode(mode)
            await eventually("told") { world.link.modes.last == mode }
            #expect(model.connectionMode == mode && ConnectionSetting.load(defaults) == mode)
        }
        #expect(world.link.modes == [.wifiOnly, .bluetoothOnly, .automatic, .wifiOnly])
        // The next launch.
        #expect(World().model(defaults: defaults).connectionMode == .wifiOnly)
        // A value from a later version, or a broken one.
        defaults.set("satellite", forKey: ConnectionSetting.key)
        #expect(World().model(defaults: defaults).connectionMode == .automatic)
        defaults.set(7, forKey: ConnectionSetting.key)
        #expect(World().model(defaults: defaults).connectionMode == .automatic)
    }

    @Test func wifiOnlyDoesNotTalkAboutBluetooth() {
        func state(_ mode: ConnectionMode, wifi: WifiAvailability = .ready, problem: WifiProblem? = nil, vain: Bool = true) -> ConnectionState {
            var status = LinkStatus()
            status.phase = .searching
            status.bluetooth = .poweredOff
            status.wifi = wifi
            status.wifiProblem = problem
            return AppModel.connection(status, mode: mode, isPairingBroken: false, searchedInVain: vain)
        }
        #expect(state(.automatic) == .bluetoothOff && state(.bluetoothOnly) == .bluetoothOff)
        #expect(state(.wifiOnly) == .disconnected && state(.wifiOnly, vain: false) == .connecting)
        #expect(state(.wifiOnly, wifi: .denied) == .wifiDenied && state(.wifiOnly, problem: .notOnWifi) == .notOnWifi)
        #expect(state(.wifiOnly, problem: .notFound) == .disconnected)
        #expect(state(.automatic, wifi: .denied, problem: .notOnWifi) == .bluetoothOff)
    }

    @Test func whatIsSaidAboutWifi() async {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected }
        #expect(model.shownWifiProblem == nil)
        for problem in WifiProblem.allCases {
            world.link.change { $0.wifiProblem = problem; $0.hasTunnel = true }
            await eventually("\(problem)") { model.wifiProblem == problem && model.isVPNOn }
            // Not being on a Wi-Fi is no fault while Bluetooth works.
            #expect(model.shownWifiProblem == (problem == .notOnWifi ? nil : problem))
        }
        #expect(WifiProblem.notFound.canBeVPN && WifiProblem.unreachable.canBeVPN && !WifiProblem.refused.canBeVPN && !WifiProblem.notOnWifi.canBeVPN)
        // The user does not want Wi-Fi, so nothing about it is a problem.
        model.setConnectionMode(.bluetoothOnly)
        #expect(model.shownWifiProblem == nil)
    }

    @Test func connectionStates() {
        func state(_ phase: LinkStatus.Phase, _ bluetooth: BluetoothAvailability = .ready, broken: Bool = false, vain: Bool = false) -> ConnectionState {
            var status = LinkStatus()
            status.phase = phase
            status.bluetooth = bluetooth
            return AppModel.connection(status, mode: .automatic, isPairingBroken: broken, searchedInVain: vain)
        }
        #expect(state(.connected(.wifi), .poweredOff) == .connected)
        #expect(state(.searching) == .connecting)
        #expect(state(.searching, vain: true) == .disconnected)
        #expect(state(.connecting) == .connecting)
        #expect(state(.searching, .poweredOff) == .bluetoothOff)
        #expect(state(.searching, .unauthorized) == .bluetoothDenied)
        #expect(state(.stopped, broken: true) == .pairingBroken)
    }

    @Test func searchingBecomesNotConnectedAfterAWhile() async {
        let world = World()
        let model = world.model(grace: .milliseconds(100))
        world.controller.launch()
        world.link.set(.searching)
        await eventually("not connected") { model.connection == .disconnected }
        model.reconnect()
        #expect(model.connection == .connecting)
        await eventually("asked the link") { world.link.calls.contains("retry") }
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected && model.transport == .bluetooth }
    }

    @Test func aBrokenPairingIsShownAndCanBeRemoved() async {
        let world = World()
        world.link.startError = LinkError.secureEnclave
        let model = world.model()
        world.controller.launch()
        await eventually("shown") { model.connection == .pairingBroken }
        world.link.startError = nil
        #expect(await model.unpair())
        await eventually("gone") { model.connection != .pairingBroken }
    }

    @Test func theListFollowsTheStore() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "first", dateMs: 1000)
        world.link.deliverSMS(2, id: 2, from: "MyBank", "second", dateMs: 2000)
        await eventually("two") { model.threads.count == 2 }
        #expect(model.threads.map(\.address) == ["MyBank", "+15550100"])
        #expect(model.unreadCount == 2)
        #expect(!model.threads[0].canReply && model.threads[1].canReply)
        model.togglePinned(model.threads[1])
        await eventually("pinned") { model.pinnedThreads.map(\.address) == ["+15550100"] }
        model.toggleRead(model.threads.first { $0.address == "MyBank" }!)
        await eventually("read") { model.unreadCount == 1 }
        model.delete(model.threads.first { $0.address == "MyBank" }!.id)
        await eventually("deleted") { model.threads.map(\.address) == ["+15550100"] }
        #expect(await model.search("first").count == 1)
    }

    @Test func theListIsLoadedInPages() async throws {
        let world = World()
        for index in 1...150 {
            _ = try await world.store().receive(phoneSMS(index, from: "+1555\(1_000_000 + index)", at: index * 1000, thread: index), reading: nil)
        }
        let model = world.model()
        world.controller.launch()
        await eventually("first page") { model.threads.count == AppModel.threadPage && model.hasMoreThreads }
        model.loadMoreThreads()
        await eventually("second page") { model.threads.count == 120 }
        model.loadMoreThreads()
        await eventually("all") { model.threads.count == 150 && !model.hasMoreThreads }
        #expect(model.unreadCount == 150)
    }

    @Test func theEndOfTheListIsNotLostWhileTheListIsRead() async throws {
        let world = World()
        for index in 1...150 {
            _ = try await world.store().receive(phoneSMS(index, from: "+1555\(1_000_000 + index)", at: index * 1000, thread: index), reading: nil)
        }
        let model = world.model()
        world.controller.launch()
        await eventually("first page") { model.threads.count == AppModel.threadPage && model.hasMoreThreads }
        // Reaching the end happens once, also while a text arrives.
        model.refresh()
        model.loadMoreThreads()
        model.loadMoreThreads()
        await eventually("second page") { model.threads.count == 120 }
        await aMoment()
        #expect(model.threads.count == 120, "one page at a time")
    }

    // MARK: Short gaps

    @Test func aShortGapIsNotShown() async {
        let world = World()
        let model = world.model(grace: .milliseconds(50), gap: .milliseconds(600))
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected }
        for phase in [LinkStatus.Phase.searching, .connecting] {
            world.link.set(phase)
            await eventually("known to the logic") { world.controller.status.transport == nil }
            await aMoment()
            #expect(model.connection == .connected && !model.needsConnectionNotice)
            world.connect(.bluetooth)
            await eventually("back") { world.controller.status.transport != nil }
        }
        // A gap that lasts is shown; each gap is counted from its own start.
        let start = ContinuousClock.now
        world.link.set(.searching)
        await eventually("shown") { model.needsConnectionNotice }
        #expect(ContinuousClock.now - start > .milliseconds(500))
        #expect(model.connection == .disconnected)
        world.connect(.wifi)
        await eventually("connected") { model.connection == .connected && !model.needsConnectionNotice }
    }

    @Test func whatTheUserHasToDoIsShownAtOnce() async {
        let world = World()
        let model = world.model(gap: .seconds(60))
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected }
        world.link.set(bluetooth: .poweredOff)
        world.link.set(.searching)
        await eventually("off") { model.connection == .bluetoothOff && model.needsConnectionNotice }
    }

    @Test func openingTheAppIsNotAnnouncedAsALoss() async {
        let world = World()
        let model = world.model(grace: .milliseconds(50), gap: .milliseconds(600))
        world.controller.launch()
        model.sceneChanged(isActive: true, isBackground: false)
        world.link.set(.searching)
        await eventually("searching in vain") { model.connection == .disconnected }
        #expect(!model.needsConnectionNotice)
        await eventually("shown") { model.needsConnectionNotice }
    }

    @Test func aTextWaitsForTheLinkOverAShortGap() async throws {
        var timing = World.fast
        timing.gap = .milliseconds(600)
        let world = World(timing: timing)
        world.controller.launch()
        let thread = try await world.store().openThread("+15550100")
        #expect(await world.controller.send("before any link", in: thread, subscriptionID: 0) == .notSent)
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        let sending = Task { await world.controller.send("in the gap", in: thread, subscriptionID: 0) }
        await aMoment()
        #expect(world.link.sent.count == 1)
        world.connect(.bluetooth)
        #expect(await sending.value == .accepted)
        #expect(world.link.sent.map(\.body).suffix(1) == ["in the gap"] && world.link.sent.count == 2)
        // It does not come back.
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        let start = ContinuousClock.now
        #expect(await world.controller.send("too long", in: thread, subscriptionID: 0) == .notSent)
        #expect(ContinuousClock.now - start > .milliseconds(400))
    }

    @Test func aSimThatIsGoneHasNoBadge() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x", subscription: 4)
        await eventually("stored") { model.threads.count == 1 }
        #expect(model.threads[0].sim == nil)
        world.link.tell {
            $0.simList.sims = [SBSim()]
            $0.simList.sims[0].subscriptionID = 4
            $0.simList.sims[0].carrierName = "Test"
        }
        await eventually("badge") { model.threads.first?.sim == .one && model.sim(.one)?.carrier == "Test" }
    }

    // MARK: Conversation

    private func longConversation(_ count: Int, _ world: World) async throws -> UUID {
        _ = try await world.store().addHistory((1...count).map { phoneSMS($0, "m\($0)", at: 1000 + $0) })
        return try #require(try await world.store().onlyThread()).id
    }

    @Test func aLongConversationIsNeverLoadedWhole() async throws {
        let world = World()
        let thread = try await longConversation(1000, world)
        let model = world.model()
        world.controller.launch()
        let conversation = ConversationModel(threadID: thread, app: model)
        conversation.refresh()
        await eventually("loaded") { conversation.isLoaded }
        #expect(conversation.messages.count == ConversationModel.pageSize && conversation.messages.last?.text == "m1000")

        var seen = Set(conversation.messages.map(\.text))
        var steps = 0
        while conversation.hasOlder, steps < 50 {
            let first = conversation.messages.first?.id
            guard await conversation.loadOlder() else { break }
            #expect(conversation.messages.contains { $0.id == first }, "the message in view stays")
            #expect(conversation.messages.count <= ConversationModel.maximum)
            seen.formUnion(conversation.messages.map(\.text))
            steps += 1
        }
        #expect(seen.count == 1000 && conversation.messages.first?.text == "m1")
        #expect(conversation.hasNewer)

        while conversation.hasNewer, steps < 100 {
            let last = conversation.messages.last?.id
            guard await conversation.loadNewer() else { break }
            #expect(conversation.messages.contains { $0.id == last })
            #expect(conversation.messages.count <= ConversationModel.limit)
            steps += 1
        }
        #expect(conversation.messages.last?.text == "m1000" && !conversation.hasNewer && conversation.hasOlder)
        // Nothing scrolls any more.
        conversation.trimOlder(keeping: conversation.messages.suffix(130).first?.id)
        #expect(conversation.messages.count == 130 && conversation.hasOlder)
        conversation.trimOlder()
        #expect(conversation.messages.count == ConversationModel.maximum)
        conversation.refresh()
        await aMoment()
        #expect(conversation.messages.count == ConversationModel.maximum && conversation.messages.last?.text == "m1000")
        let texts = conversation.messages.map(\.text)
        #expect(texts == (1001 - texts.count...1000).map { "m\($0)" }, "no gaps")
    }

    @Test func aRefreshDoesNotTakeBackWhatWasScrolledTo() async throws {
        let world = World()
        let thread = try await longConversation(300, world)
        let model = world.model()
        world.controller.launch()
        let conversation = ConversationModel(threadID: thread, app: model)
        model.conversationAppeared(conversation)
        conversation.refresh()
        await eventually("loaded") { conversation.isLoaded }
        for count in [80, 120] {
            // A status or a text arrives while an older page is read.
            conversation.refresh()
            async let loaded = conversation.loadOlder()
            conversation.refresh()
            #expect(await loaded)
            await aMoment()
            #expect(conversation.messages.count == count)
        }
    }

    @Test func aNewMessageShowsWhenTheEndIsInView() async throws {
        let world = World()
        let thread = try await longConversation(300, world)
        let model = world.model()
        world.controller.launch()
        let conversation = ConversationModel(threadID: thread, app: model)
        model.conversationAppeared(conversation)
        conversation.refresh()
        await eventually("loaded") { conversation.isLoaded }
        for _ in 0..<2 { _ = await conversation.loadOlder() }
        #expect(conversation.messages.count == 120 && !conversation.hasNewer)
        world.link.deliverSMS(1, id: 5000, from: "+15550100", "new", dateMs: 9000)
        await eventually("shown") { conversation.messages.last?.text == "new" }
        #expect(conversation.messages.count == 120, "the window does not grow")

        // Scrolled back: it does not jump, and it is there after scrolling down.
        _ = await conversation.loadOlder()
        #expect(conversation.hasNewer)
        let first = conversation.messages.first?.id
        world.link.deliverSMS(2, id: 5001, from: "+15550100", "newer", dateMs: 9001)
        await eventually("stored") { world.link.acknowledged == [1, 2] }
        await aMoment()
        #expect(conversation.messages.first?.id == first && conversation.hasNewer)
        await conversation.showLatest()
        #expect(conversation.messages.last?.text == "newer")
    }

    @Test func olderMessagesComeFromThePhoneWhenThisIPhoneHasNoMore() async throws {
        let world = World()
        _ = try await world.store().addHistory([phoneSMS(50, "m50", at: 1050)])
        let thread = try #require(try await world.store().onlyThread()).id
        world.link.answer = { envelope in
            guard case .smsHistoryRequest(let request) = envelope.payload else { return FakeLink.accept(envelope) }
            var reply = SBEnvelope()
            guard request.threadID == 7 else {
                reply.smsHistoryPage = SBSmsHistoryPage()
                return reply
            }
            let before = request.beforeDateMs == 0 ? 2000 : Int(request.beforeDateMs)
            let ids = Array((1...50).filter { 1000 + $0 < before }.suffix(16))
            reply.smsHistoryPage.messages = ids.reversed().map { FakeLink.sms(Int64($0), "+15550100", "m\($0)", UInt64(1000 + $0)) }
            reply.smsHistoryPage.hasMore_p = (ids.first ?? 1) > 1
            return reply
        }
        let model = world.model()
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        let conversation = ConversationModel(threadID: thread, app: model)
        model.conversationAppeared(conversation)
        conversation.refresh()
        await eventually("loaded") { conversation.isLoaded }
        for _ in 0..<10 where conversation.hasOlder { _ = await conversation.loadOlder() }
        await eventually("all") { conversation.messages.map(\.text) == (1...50).map { "m\($0)" } }
        #expect(!conversation.hasOlder)
    }

    @Test func statusesAndFailuresShowInTheConversation() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect()
        await eventually("connected") { model.connection == .connected }
        let thread = try await world.store().openThread("+15550100")
        let conversation = ConversationModel(threadID: thread, app: model)
        model.conversationAppeared(conversation)
        conversation.refresh()
        await eventually("loaded") { conversation.isLoaded }
        model.send("hi", in: thread, sim: .one)
        await eventually("sending") { conversation.messages.map(\.status) == [.sending] && world.link.sent.count == 1 }
        #expect(world.link.sent[0].subscriptionID == 0, "no SIM list: the phone chooses")
        world.link.deliverStatus(1, world.link.sent[0].clientMessageID, .failed)
        await eventually("failed") { conversation.messages.map(\.status) == [.failed] }
        model.retry(conversation.messages[0].id)
        await eventually("again") { world.link.sent.count == 2 }
        world.link.deliverStatus(2, world.link.sent[1].clientMessageID, .delivered)
        await eventually("delivered") { conversation.messages.map(\.status) == [.delivered] }
    }

    @Test func theOpenConversationIsReadOnlyWhileTheAppIsActive() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        let thread = try await world.store().openThread("+15550100")
        let conversation = ConversationModel(threadID: thread, app: model)
        model.conversationAppeared(conversation)
        model.sceneChanged(isActive: true, isBackground: false)
        await eventually("foreground") { world.controller.isForeground }
        world.link.deliverSMS(1, id: 1, from: "+15550100", "a", dateMs: 1)
        await eventually("stored") { world.link.acknowledged == [1] }
        #expect(try await world.store().unreadCount() == 0)
        #expect(model.isReading(thread.uuidString) && !model.isReading(UUID().uuidString))

        model.sceneChanged(isActive: false, isBackground: true)
        await eventually("background") { !world.controller.isForeground }
        world.link.deliverSMS(2, id: 2, from: "+15550100", "b", dateMs: 2)
        await eventually("stored") { world.link.acknowledged == [1, 2] }
        #expect(try await world.store().unreadCount() == 1)
        #expect(!model.isReading(thread.uuidString))

        model.sceneChanged(isActive: true, isBackground: false)
        await eventually("read") { (try? await world.store().unreadCount()) == 0 }
        #expect(world.notifier.cleared.contains(thread))
        model.conversationDisappeared(conversation)
        #expect(!model.isReading(thread.uuidString))
    }

    @Test func aTapOnANotificationOpensItsConversation() async throws {
        let world = World()
        let model = world.model()
        let thread = UUID()
        await model.handle(.open(thread))
        #expect(model.messagesPath.isEmpty, "not in onboarding")
        world.controller.launch()
        world.link.set(.searching)
        await eventually("app shown") { !model.showsOnboarding }
        model.selectedTab = .settings
        await model.handle(.open(thread))
        #expect(model.messagesPath == [thread] && model.selectedTab == .messages)
    }
}
