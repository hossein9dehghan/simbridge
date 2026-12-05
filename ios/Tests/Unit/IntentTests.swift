import AppIntents
import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// N-23 and N-26: what shortcuts may ask, and what a Focus holds back.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct IntentTests {
    private let world = World()

    private func start(connected: Bool = true) async -> (AppModel, SecondLine) {
        let model = world.model()
        world.controller.launch()
        world.link.set(.searching)
        if connected { world.connect() }
        await eventually("ready") { !model.isLoading && !model.showsOnboarding && (!connected || world.controller.status.transport != nil) }
        return (model, SecondLine(model: model, timing: .init(connect: .milliseconds(200), load: .milliseconds(200), poll: .milliseconds(10))))
    }

    @Test func searchesWhatIsHere() async throws {
        let (_, line) = await start(connected: false)
        _ = try await world.store().addHistory([
            phoneSMS(1, "The code is 4711", from: "+989121110001", at: 1_700_000_001_000, thread: 1),
            phoneSMS(2, "کد شما ۴۷۱۱ است", from: "MyBank", at: 1_700_000_002_000, thread: 2),
            phoneSMS(3, "4711 again", from: "+989121110001", at: 1_700_000_003_000, thread: 1, isOutgoing: true, status: .sent),
            phoneSMS(4, "nothing", from: "+989121110001", at: 1_700_000_004_000, thread: 1),
        ])
        let found = try await line.search(" 4711 ")
        #expect(found.map(\.text) == ["4711 again", "کد شما ۴۷۱۱ است", "The code is 4711"], "newest first, digits of both kinds")
        #expect(found[0].isOutgoing && found[1].person == "MyBank")
        #expect(try await line.search("4711", limit: 1).count == 1)
        #expect(try await line.search("no such thing").isEmpty)
        await #expect(throws: SecondLineError.emptySearch) { try await line.search("  ") }
        let latest = try await line.latest(with: RecipientEntity(id: "+989121110001"), limit: 2)
        #expect(latest.map(\.text) == ["nothing", "4711 again"])
        #expect(try await line.latest(with: RecipientEntity(id: "+989125550000"), limit: 2).isEmpty)
        #expect(try await world.store().threads(limit: 9).allSatisfy { $0.unreadCount == 0 })
        #expect(world.link.requests.isEmpty, "nothing is asked of the phone")
    }

    @Test func blockedSendersAreNotFound() async throws {
        let store = await world.store()
        _ = try await store.addHistory([phoneSMS(1, "win money", from: "Spam", thread: 1), phoneSMS(2, "win", from: "+989121110001", thread: 2)])
        let spam = try #require(try await store.findThread("Spam"))
        #expect(try await store.messages(containing: "win", limit: 10, notIn: [spam]).map(\.message.text) == ["win"])
    }

    @Test func theConnection() async throws {
        let (_, line) = await start(connected: false)
        #expect(try await line.connection() == .init(isConnected: false))
        world.connect(.bluetooth)
        world.link.tell { $0.deviceStatus.batteryPercent = 61 }
        await eventually("told") { world.controller.phone.battery == 61 }
        #expect(try await line.connection() == .init(isConnected: true, isWifi: false, battery: 61))
        world.connect(.wifi)
        await eventually("Wi-Fi") { world.controller.status.transport == .wifi }
        #expect(try await line.connection().isWifi)
    }

    @Test func rings() async throws {
        let (_, line) = await start()
        var actions: [SBRingDevice.Action] = []
        world.link.answer = { envelope in
            guard case .ringDevice(let ring) = envelope.payload else { return FakeLink.accept(envelope) }
            actions.append(ring.action)
            var reply = SBEnvelope()
            reply.ringState.ringing = ring.action == .start
            return reply
        }
        try await line.ring()
        try await line.stopRinging()
        #expect(actions == [.start, .stop])
        world.link.answer = { if case .ringDevice = $0.payload { throw LinkError.remote(.unsupported) } else { return FakeLink.accept($0) } }
        await #expect(throws: SecondLineError.needsUpdate) { try await line.ring() }
        world.link.answer = { if case .ringDevice = $0.payload { throw LinkError.remote(.busy) } else { return FakeLink.accept($0) } }
        await #expect(throws: SecondLineError.notRinging) { try await line.ring() }
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        await #expect(throws: SecondLineError.notConnected) { try await line.ring() }
    }

    @Test func switchesSharing() async throws {
        let (_, line) = await start()
        var state = SBSharingState.State.starting
        var actions: [SBSharingRequest.Action] = []
        world.link.answer = { envelope in
            guard case .sharingRequest(let request) = envelope.payload else { return FakeLink.accept(envelope) }
            actions.append(request.action)
            var reply = SBEnvelope()
            reply.sharingState.state = state
            reply.sharingState.passphrase = "never said"
            return reply
        }
        #expect(try await line.setSharing(true).phase == .starting)
        state = .off
        #expect(try await line.setSharing(false).phase == .off)
        #expect(actions == [.on, .off])
        state = .needsServer
        await #expect(throws: SecondLineError.noSharing) { try await line.setSharing(true) }
        world.link.answer = { if case .sharingRequest = $0.payload { throw LinkError.remote(.busy) } else { return FakeLink.accept($0) } }
        await #expect(throws: SecondLineError.tooOften) { try await line.setSharing(true) }
    }

    /// A phone with a light.
    private final class Light {
        var value: Int32 = 0
        var allowed = true
        var refused = SBControlItem.Reason.unspecified
        var wishes = 0

        func state(isWorking: Bool) -> SBControlState {
            var state = SBControlState()
            state.allowed = allowed
            var item = SBControlItem()
            item.control = .flashlight
            item.known = true
            item.value = value
            item.working = isWorking
            state.items = allowed ? [item] : []
            state.refused = refused
            return state
        }
    }

    @Test func changesASetting() async throws {
        let (model, line) = await start()
        let light = Light()
        world.link.answer = { [world] envelope in
            guard case .controlRequest(let request) = envelope.payload else { return FakeLink.accept(envelope) }
            let begins = request.action == .set && light.allowed && light.refused == .unspecified
            var reply = SBEnvelope()
            reply.controlState = light.state(isWorking: begins)
            guard begins else { return reply }
            light.wishes += 1
            Task {
                try? await Task.sleep(for: .milliseconds(20))
                light.value = request.value
                world.link.tell { [done = light.state(isWorking: false)] in $0.controlState = done }
            }
            return reply
        }
        try await line.change(.flashlight, 1)
        #expect(light.value == 1 && light.wishes == 1 && model.controls.isOn(.flashlight))
        for (reason, error) in [(SBControlItem.Reason.needsHelper, SecondLineError.noHelper), (.inACall, .notInCall), (.notAllowed, .notChanged)] {
            light.refused = reason
            await #expect(throws: error) { try await line.change(.flashlight, 0) }
        }
        light.refused = .unspecified
        light.allowed = false
        await #expect(throws: SecondLineError.controlsOff) { try await line.change(.flashlight, 0) }
        world.link.answer = { if case .controlRequest = $0.payload { throw LinkError.remote(.unsupported) } else { return FakeLink.accept($0) } }
        await #expect(throws: SecondLineError.needsUpdate) { try await line.change(.flashlight, 0) }
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        await #expect(throws: SecondLineError.notConnected) { try await line.change(.flashlight, 0) }
        #expect(light.wishes == 1)
    }

    /// What is private needs an unlocked iPhone, what rings or costs too.
    @Test func lockedIphones() {
        #expect(SearchMessagesIntent.authenticationPolicy == .requiresAuthentication && LatestMessagesIntent.authenticationPolicy == .requiresAuthentication)
        #expect(AirplaneModeIntent.authenticationPolicy == .requiresAuthentication && MobileDataIntent.authenticationPolicy == .requiresAuthentication)
        #expect(DoNotDisturbIntent.authenticationPolicy == .requiresAuthentication && FlashlightIntent.authenticationPolicy == .requiresAuthentication)
        #expect(RingPhoneIntent.authenticationPolicy == .requiresAuthentication && SharingIntent.authenticationPolicy == .requiresAuthentication)
    }

    // MARK: Focus

    @Test func theFilterAndItsEnd() async throws {
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        #expect(FocusRules(defaults) == FocusRules())
        let filter = LineFocusFilter()
        filter.sims = [.two]
        filter.mirrored = false
        filter.rules.save(defaults)
        #expect(FocusRules(defaults).sims == [.two] && !FocusRules(defaults).allowsMirrored)
        #expect(NotificationSettings(defaults).focus == filter.rules)
        // iOS performs it with the defaults when the Focus ends.
        LineFocusFilter().rules.save(defaults)
        #expect(FocusRules(defaults) == FocusRules())
        filter.sims = [.one, .two]
        filter.mirrored = true
        #expect(filter.rules == FocusRules(), "both is no filter")
        var rules = FocusRules()
        rules.sims = [.two]
        #expect(rules.allows(.two) && !rules.allows(.one) && rules.allows(nil), "a SIM that is not known is never held back")
    }

    private func sims() {
        world.link.tell {
            $0.simList.sims = [1, 2].map { id in
                var sim = SBSim()
                sim.subscriptionID = .init(id)
                sim.slotIndex = .init(id - 1)
                return sim
            }
        }
    }

    @Test func textsOfTheOtherSimAreListedQuietly() async throws {
        world.settings.focus.sims = [.two]
        world.controller.launch()
        world.connect()
        sims()
        await eventually("SIMs") { world.controller.phone.sims.count == 2 }
        world.link.deliverSMS(1, id: 1, from: "+15550100", "The code is 482913", subscription: 1)
        world.link.deliverSMS(2, id: 2, from: "+15550101", "y", subscription: 2)
        world.link.deliverSMS(3, id: 3, from: "+15550102", "z", subscription: 9)
        await eventually("stored") { world.link.acknowledged == [1, 2, 3] }
        #expect(world.notifier.posted.map(\.isPassive) == [true, false, false], "nothing is lost, and an unknown SIM is not held back")
        #expect(world.notifier.posted.map(\.isSilent) == [true, false, false])
    }

    @Test func missedCallsOfTheOtherSim() async throws {
        world.settings.focus.sims = [.two]
        world.controller.launch()
        world.connect()
        sims()
        await eventually("SIMs") { world.controller.phone.sims.count == 2 }
        func call(_ id: Int64, _ subscription: Int32) {
            world.link.deliver(UInt64(id)) {
                var entry = SBCallLogEntry()
                entry.id = id
                entry.address = "+1555010\(id)"
                entry.dateMs = UInt64(world.now.timeIntervalSince1970 * 1000) + UInt64(id) * 1000
                entry.type = .missed
                entry.subscriptionID = subscription
                $0.callLogPage.entries = [entry]
            }
        }
        await eventually("first sync") { !world.link.callRequestsForLog.isEmpty }
        call(1, 1)
        await eventually("one") { world.notifier.posted.count == 1 }
        call(2, 2)
        await eventually("two") { world.notifier.posted.count == 2 }
        #expect(world.notifier.posted.map(\.isPassive) == [true, false])
    }
}
