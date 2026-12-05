import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct ControlsTests {
    private static let fast = PhoneControls.Timing(word: .milliseconds(150), proof: .milliseconds(60))

    private func item(_ control: SBControlItem.Control, _ value: Int32, _ change: (inout SBControlItem) -> Void = { _ in }) -> SBControlItem {
        var item = SBControlItem()
        item.control = control
        item.known = true
        item.value = value
        change(&item)
        return item
    }

    private func state(_ items: [SBControlItem] = [], allowed: Bool = true, refused: SBControlItem.Reason = .unspecified) -> SBControlState {
        var state = SBControlState()
        state.allowed = allowed
        state.items = items
        state.refused = refused
        return state
    }

    private func reply(_ state: SBControlState) -> SBEnvelope {
        var envelope = SBEnvelope()
        envelope.controlState = state
        return envelope
    }

    private func sent(_ link: FakeLink) -> [SBControlRequest] {
        link.requests.compactMap { if case .controlRequest(let request) = $0.payload { request } else { nil } }
    }

    private func start(_ items: [SBControlItem], _ timing: PhoneControls.Timing = PhoneControls.Timing()) async -> (FakeLink, PhoneControls) {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let controls = PhoneControls(link: link, timing: timing)
        link.answer = { [self] _ in reply(state(items)) }
        await controls.ask()
        return (link, controls)
    }

    @Test func whatWasAskedForIsShownUntilThePhoneHasReadIt() async {
        let (link, controls) = await start([item(.flashlight, 0)])
        #expect(controls.access == .allowed && controls.value(.flashlight) == 0)
        link.answer = { [self] _ in reply(state([item(.flashlight, 0) { $0.working = true }])) }
        await controls.set(.flashlight, 1)
        #expect(controls.isOn(.flashlight) && controls.isBusy(.flashlight), "optimistic")
        controls.receive(state([item(.flashlight, 1)]), session: 1)
        #expect(controls.isOn(.flashlight) && !controls.isBusy(.flashlight))
        #expect(controls.items[.flashlight]?.value == 1 && controls.problems.isEmpty)
        #expect(sent(link).map(\.action) == [.get, .set])
    }

    @Test func itIsPutBackWhenItDidNotWork() async {
        let (link, controls) = await start([item(.mobileData, 1)])
        link.answer = { [self] _ in reply(state([item(.mobileData, 1) { $0.working = true }])) }
        await controls.set(.mobileData, 0)
        #expect(!controls.isOn(.mobileData))
        controls.receive(state([item(.mobileData, 1) { $0.failed = .failed }]), session: 1)
        #expect(controls.isOn(.mobileData) && controls.problems[.mobileData] == .reason(.failed))
        link.answer = { [self] _ in reply(state([item(.mobileData, 1)], refused: .inACall)) }
        await controls.set(.mobileData, 0)
        #expect(controls.isOn(.mobileData) && controls.problems[.mobileData] == .reason(.inACall))
        for (error, problem) in [(LinkError.remote(.busy), PhoneRequestProblem.busy), (.notConnected, .notConnected), (.connectionLost, .noAnswer)] {
            link.answer = { _ in throw error }
            await controls.set(.mobileData, 0)
            #expect(controls.isOn(.mobileData) && controls.problems[.mobileData] == .request(problem))
        }
        link.answer = { [self] _ in reply(state([item(.mobileData, 1) { $0.working = true }])) }
        await controls.set(.mobileData, 0)
        #expect(controls.problems.isEmpty, "the new one counts")
    }

    @Test func aStateOfBeforeSaysNothingAboutAWish() async {
        let (link, controls) = await start([item(.location, 1)])
        link.answer = { [self] _ in
            controls.receive(state([item(.location, 1)]), session: 1) // on its way when the wish was sent
            #expect(controls.value(.location) == 0)
            return reply(state([item(.location, 1) { $0.working = true }]))
        }
        await controls.set(.location, 0)
        #expect(controls.value(.location) == 0)
        controls.receive(state([item(.location, 0)]), session: 1)
        controls.receive(state([item(.location, 1)]), session: 0)
        #expect(controls.value(.location) == 0, "an older session says nothing any more")
    }

    @Test func noWordForTooLong() async {
        let (link, controls) = await start([item(.wifi, 1)], Self.fast)
        link.answer = { [self] in
            let isSet = if case .controlRequest(let request) = $0.payload { request.action == .set } else { false }
            return reply(state([item(.wifi, 1) { $0.working = isSet }]))
        }
        await controls.set(.wifi, 0)
        #expect(!controls.isOn(.wifi))
        await eventually("read again") { controls.isOn(.wifi) && controls.problems[.wifi] == .request(.noAnswer) }
        await aMoment()
        #expect(sent(link).filter { $0.action == .set }.count == 1, "never repeated")
    }

    @Test func switchedOffThereIsNoError() async {
        let (link, controls) = await start([item(.flashlight, 0)])
        controls.receive(state(allowed: false), session: 1)
        #expect(controls.access == .switchedOff && controls.items.isEmpty && controls.problem == nil)
        link.answer = { [self] _ in reply(state(allowed: false)) }
        await controls.set(.flashlight, 1)
        #expect(!controls.isOn(.flashlight) && controls.problems.isEmpty && !controls.needsUpdate)
    }

    @Test func anOldPhoneDoesNotHaveIt() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let controls = PhoneControls(link: link)
        link.answer = { _ in throw LinkError.remote(.unsupported) }
        await controls.ask()
        #expect(controls.needsUpdate)
        link.answer = { [self] _ in reply(state()) }
        await controls.ask()
        #expect(!controls.needsUpdate, "it was updated")
    }

    @Test func whatThisVersionDoesNotKnow() async {
        let (_, controls) = await start([
            item(.UNRECOGNIZED(99), 1), item(.unspecified, 1), item(.wifi, 1) { $0.reason = .UNRECOGNIZED(77) }, item(.dataSim, 0) { $0.reason = .notOnThisPhone },
            item(.restart, 0) { $0.known = false },
        ])
        #expect(Set(controls.items.keys) == [.wifi, .dataSim, .restart])
        #expect(controls.obstacle(.wifi) == .other && controls.has(.wifi))
        #expect(!controls.has(.dataSim) && !controls.has(.flashlight) && controls.obstacle(.flashlight) == .notOnThisPhone)
        #expect(controls.value(.restart) == nil)
        for control in PhoneControls.Control.allCases { #expect(PhoneControls.Control(control.message) == control) }
    }

    @Test func thePhoneHearsFromHereUntilItIsSure() async {
        let (link, controls) = await start([], Self.fast)
        var left = 3
        link.answer = { [self] _ in
            left -= 1
            return reply(state([item(.airplaneMode, 1) { $0.undoInS = left > 0 ? 50 : 0 }]))
        }
        controls.receive(state([item(.airplaneMode, 1) { $0.undoInS = 60 }]), session: 1)
        controls.receive(state([item(.airplaneMode, 1) { $0.undoInS = 59 }]), session: 1)
        await eventually("sure") { controls.items[.airplaneMode]?.undoIn == nil }
        await aMoment()
        #expect(sent(link).count == 4, "once at the start, then one after the other")
        controls.receive(state([item(.airplaneMode, 0) { $0.failed = .undone }]), session: 1)
        #expect(!controls.isOn(.airplaneMode) && controls.problems[.airplaneMode] == .reason(.undone))
    }

    @Test func networkModes() async {
        let (link, controls) = await start([
            item(.networkMode1, 5) { $0.options = [5, 4, 3, 2] }, item(.networkMode2, 0) { $0.reason = .notOnThisPhone },
        ])
        #expect(controls.items[.networkMode(.one)]?.options == [5, 4, 3, 2] && controls.value(.networkMode1) == 5)
        #expect(!controls.has(.networkMode2))
        link.answer = { [self] _ in reply(state([item(.networkMode1, 5) { $0.working = true }])) }
        await controls.set(.networkMode1, 3)
        #expect(controls.value(.networkMode1) == 3 && sent(link).last?.value == 3)
        controls.receive(state([item(.networkMode1, 3) { $0.options = [5, 4, 3, 2] }]), session: 1)
        #expect(controls.value(.networkMode1) == 3 && !controls.isBusy(.networkMode1))
        controls.receive(state([item(.networkMode1, 5) { $0.failed = .noService }]), session: 1)
        #expect(controls.value(.networkMode1) == 5 && controls.problems[.networkMode1] == .reason(.noService))
        #expect(ControlWords.network(5, newest: 5) != nil && ControlWords.network(9, newest: 9) == nil && ControlWords.network(0, newest: 5) == nil)
        #expect(["NR", "LTE", "HSPA", "EDGE", "IWLAN"].map(ControlWords.present) == ["5G", "4G", "3G", "2G", "IWLAN"])
    }

    @Test func withoutALinkTheNextSessionAsks() async {
        let (link, controls) = await start([], Self.fast)
        link.answer = { _ in throw LinkError.notConnected }
        controls.receive(state([item(.wifi, 0) { $0.undoInS = 60 }]), session: 1)
        await eventually("tried") { sent(link).count == 2 }
        await aMoment()
        #expect(sent(link).count == 2)
        link.answer = { [self] _ in reply(state([item(.wifi, 0) { $0.undoInS = 40 }])) }
        controls.connected()
        await eventually("goes on") { sent(link).count >= 4 }
        controls.reset()
    }

    @Test func aRestartIsAskedForOnceAndOverWithTheNextSession() async {
        let (link, controls) = await start([item(.restart, 0) { $0.known = false }])
        link.answer = { [self] _ in reply(state([item(.restart, 0) { $0.working = true }])) }
        await controls.set(.restart, 1)
        #expect(controls.isBusy(.restart))
        let ids = sent(link).filter { $0.control == .restart }.map(\.clientID)
        #expect(ids.count == 1 && ids[0].wholeMatch(of: /[A-Za-z0-9_-]{1,64}/) != nil)
        link.answer = { [self] _ in reply(state([item(.restart, 0)])) }
        controls.connected()
        await eventually("back") { !controls.isBusy(.restart) }
        #expect(controls.problems.isEmpty)
        link.answer = { _ in throw LinkError.connectionLost }
        await controls.set(.restart, 1)
        #expect(controls.isBusy(.restart) && controls.problems.isEmpty, "it may have restarted before it answered")
        #expect(Set(sent(link).filter { $0.control == .restart }.map(\.clientID)).count == 2, "a new touch is a new one")
        controls.reset()
    }

    @Test func askedOnEveryNewSessionAndForgottenWithThePairing() async {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.link.answer = { [self] in
            guard case .controlRequest = $0.payload else { return FakeLink.accept($0) }
            return reply(state([item(.airplaneMode, 1)]))
        }
        world.connect(.bluetooth)
        await eventually("asked") { model.controls.items[.airplaneMode]?.value == 1 && model.connection.isUsable }
        #expect(AirplaneNotice.isShown(model))
        world.link.tell { [off = state([item(.airplaneMode, 0)])] in $0.controlState = off }
        await eventually("told") { model.controls.items[.airplaneMode]?.value == 0 }
        #expect(!AirplaneNotice.isShown(model))
        world.link.set(.unpaired)
        await eventually("forgotten") { model.controls.access == .unknown && model.controls.items.isEmpty }
    }
}
