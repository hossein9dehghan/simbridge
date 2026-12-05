import Foundation
import Intents
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct CallCenterTests {
    /// A connected phone and a running app.
    private func connected(_ transport: Transport = .bluetooth) async -> World {
        let world = World()
        world.controller.launch()
        world.connect(transport)
        await eventually("connected") { world.controller.status.transport != nil }
        return world
    }

    /// A world with one incoming call that rings in CallKit.
    private func ringing(_ transport: Transport = .bluetooth) async -> (World, UUID) {
        let world = await connected(transport)
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        return (world, world.system.ids[0])
    }

    private func active() async -> (World, UUID) {
        let (world, id) = await ringing()
        let action = world.system.answer(id)
        world.link.call(2, .active)
        await eventually("answered") { action.result == true }
        return (world, id)
    }

    private func dialing() async -> (World, UUID) {
        let world = await connected()
        #expect(await world.calls.place("+1 555 0100", subscriptionID: 2))
        await eventually("placed") { world.link.placed.count == 1 }
        let id = world.system.ids[0]
        world.link.call(1, .dialing, incoming: false, client: id.uuidString)
        await eventually("dialing") { world.system.events.contains(.connecting) }
        return (world, id)
    }

    private func fail(_ world: World, _ error: any Error) { world.link.answer = { _ in throw error } }

    // MARK: Incoming

    @Test func aCallRingsBeforeTheStoreIsOpenAndOnceFromTwoSessions() async {
        let world = World(makeStore: {
            try await Task.sleep(for: .seconds(1000))
            return try await MessageStore.inMemory()
        })
        world.controller.launch()
        // Also before any status: iOS started the app for Bluetooth.
        world.link.call(1, .ringing, session: 1)
        world.link.call(1, .ringing, session: 2)
        await eventually("rings") { !world.system.ids.isEmpty }
        await aMoment()
        #expect(world.controller.store == nil)
        #expect(world.system.events == [.incoming("+15550100")])
    }

    @Test func fromTheStreamToCallKitNothingSlowIsInBetween() async {
        let world = await connected()
        var slowest = Duration.zero
        for index in 1...50 {
            let before = ContinuousClock.now
            world.link.call(1, .ringing, "c\(index)")
            await eventually("rings") { world.system.ids.count == index }
            if let at = world.system.reportedAt { slowest = max(slowest, at - before) }
            world.link.call(2, .ended, "c\(index)")
        }
        print("TIMING slowest of 50 from stream to CallKit: \(slowest)")
        #expect(slowest < .milliseconds(500))
        await eventually("no ghost") { world.system.shown.isEmpty }
    }

    @Test func aWithheldNumberIsUnknownAndALaterNumberIsAdded() async {
        let world = await connected()
        let model = world.model()
        world.link.call(1, .ringing, number: "")
        await eventually("rings") { world.system.events == [.incoming(nil)] }
        world.link.call(2, .ringing, number: "+15550100")
        await eventually("number") { world.system.events == [.incoming(nil), .update("+15550100")] }
        world.link.call(1, .active, "d", number: "")
        await eventually("listed") { model.phoneCalls.count == 1 }
        #expect(model.phoneCalls[0].displayName == String(localized: "Unknown"))
    }

    @Test func answering() async {
        let (world, id) = await ringing()
        let model = world.model()
        let action = world.system.answer(id)
        await eventually("asked") { world.link.callRequests == ["answer c"] }
        await aMoment()
        #expect(action.result == nil, "Ack is not active yet")
        world.link.call(2, .active)
        await eventually("answered") { action.result == true }
        #expect(model.activeCall?.phase == .connected)
        #expect(world.system.shown == [id])
        world.link.call(3, .ended, reason: .remote)
        await eventually("over") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.remoteEnded])
        #expect(action.finishes == 1 && world.calls.calls.isEmpty && model.activeCall == nil)
    }

    @Test func rejecting() async {
        let (world, id) = await ringing()
        let action = world.system.hangUp(id)
        #expect(action.result == true, "at once")
        await eventually("asked") { world.link.callRequests == ["reject c"] }
        world.link.call(2, .ended, reason: .rejected)
        await eventually("gone") { world.calls.calls.isEmpty }
        #expect(world.system.shown.isEmpty && world.link.callRequests.count == 1)
    }

    @Test func hangingUp() async {
        let (world, id) = await active()
        world.system.hangUp(id)
        await eventually("asked") { world.link.callRequests == ["answer c", "end c"] }
        world.link.call(3, .ended, reason: .local)
        await eventually("gone") { world.calls.calls.isEmpty }
    }

    @Test(arguments: [
        (SBCallState.EndReason.missed, CallEndReason.unanswered), (.remote, .unanswered), (.local, .declinedElsewhere),
        (.rejected, .declinedElsewhere), (.answeredElsewhere, .answeredElsewhere), (.failed, .failed), (.unspecified, .unanswered),
    ])
    func aRingingCallEnds(_ reason: SBCallState.EndReason, _ expected: CallEndReason) async {
        let (world, _) = await ringing()
        world.link.call(2, .ended, reason: reason)
        await eventually("over") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [expected])
    }

    @Test func answeredOnTheAndroidPhone() async {
        let (world, _) = await ringing()
        let model = world.model()
        world.link.call(2, .active)
        await eventually("ringing ended") { world.system.reasons == [.answeredElsewhere] }
        #expect(model.phoneCalls.map(\.phase) == [.connected] && model.activeCall == nil)
        model.endCall(model.phoneCalls[0].id)
        await eventually("asked") { world.link.callRequests == ["end c"] }
        #expect(model.phoneCalls.map(\.phase) == [.ending])
        world.link.call(3, .ended)
        await eventually("gone") { model.phoneCalls.isEmpty }
    }

    @Test func callsThatBeganOnTheAndroidPhoneAreListedOnly() async {
        let world = await connected()
        let model = world.model()
        world.link.call(1, .dialing, incoming: false)
        await eventually("listed") { model.phoneCalls.map(\.phase) == [.dialing] }
        #expect(world.system.events.isEmpty)
    }

    @Test func doNotDisturb() async {
        let world = await connected()
        let model = world.model()
        world.system.refuses = true
        world.link.call(1, .ringing)
        await eventually("listed") { model.phoneCalls.map(\.phase) == [.ringing] }
        world.link.call(2, .active)
        world.link.call(3, .ended)
        await eventually("gone") { world.calls.calls.isEmpty }
        #expect(world.system.reasons.isEmpty)
    }

    // MARK: Ghosts

    @Test func repeatsAndOldStatesChangeNothing() async {
        let (world, id) = await active()
        let before = world.system.events
        world.link.call(1, .ringing, session: 2)
        world.link.call(2, .active, session: 2)
        world.link.call(1, .ended)
        await aMoment()
        #expect(world.system.events == before && world.system.shown == [id])
        world.link.call(9, .ended)
        world.link.call(3, .ringing, session: 2)
        world.link.call(10, .ringing, session: 2)
        await aMoment()
        #expect(world.system.shown.isEmpty && world.system.ids == [id])
    }

    @Test func theEndOvertakesTheRinging() async {
        let world = await connected()
        world.link.call(3, .ended, session: 2)
        world.link.call(1, .ringing, session: 1)
        world.link.call(2, .active, session: 1)
        await aMoment()
        #expect(world.system.events.isEmpty && world.calls.calls.isEmpty)
    }

    @Test func aSnapshotEndsWhatIsOver() async {
        let (world, _) = await ringing()
        world.link.call(1, .ringing, "kept")
        await eventually("two") { world.system.shown.count == 2 }
        world.link.snapshot(session: 2, [FakeLink.callState(1, .ringing, "kept")])
        await eventually("one left") { world.system.shown.count == 1 }
        #expect(world.calls.calls.map(\.callID) == ["kept"])
        world.link.snapshot(session: 3)
        await eventually("no ghost") { world.system.shown.isEmpty }
    }

    @Test func aSnapshotRings() async {
        let world = await connected()
        world.link.snapshot(session: 1, [FakeLink.callState(4, .ringing), FakeLink.callState(1, .active, "d")])
        await eventually("rings") { world.system.shown.count == 1 }
        #expect(world.calls.calls.count == 2)
    }

    @Test func whileAnsweringTheCallerHangsUp() async {
        let (world, id) = await ringing()
        let action = world.system.answer(id)
        world.link.call(2, .ended, reason: .missed)
        await eventually("over") { world.system.shown.isEmpty }
        #expect(action.result == false && action.finishes == 1)
        await aMoment()
        #expect(world.calls.calls.isEmpty)
    }

    @Test func anAnswerThatThePhoneRefuses() async {
        let (world, id) = await ringing()
        var problem: CallCenter.Problem?
        world.calls.onProblem = { problem = $0 }
        fail(world, LinkError.remote(.permissionDenied))
        let action = world.system.answer(id)
        await eventually("failed") { action.result == false }
        #expect(world.system.shown.isEmpty && problem == .notAllowed)
        #expect(world.calls.calls.map(\.isInCallKit) == [false], "it still rings there")
    }

    @Test func anAnswerToACallThatIsGone() async {
        let (world, id) = await ringing()
        fail(world, LinkError.remote(.notFound))
        let action = world.system.answer(id)
        await eventually("over") { world.system.shown.isEmpty && world.calls.calls.isEmpty }
        #expect(action.result == false)
    }

    @Test func anAnswerWithoutAnActiveCallTimesOut() async {
        let (world, id) = await ringing()
        let action = world.system.answer(id)
        await eventually("timed out") { action.result == false }
        #expect(world.system.shown.isEmpty && action.finishes == 1)
        // Late: it is listed, not brought back.
        world.link.call(2, .active)
        await eventually("listed") { world.calls.calls.map(\.state) == [.active] }
        #expect(world.system.shown.isEmpty && world.system.ids.count == 1)
    }

    @Test func anActionForACallNobodyKnows() async {
        let world = await connected()
        let id = UUID()
        #expect(world.system.answer(id).result == false)
        #expect(world.system.hangUp(id).result == true)
        #expect(world.calls.calls.isEmpty)
    }

    @Test func answeringTwice() async {
        let (world, id) = await ringing()
        let first = world.system.answer(id), second = world.system.answer(id)
        world.link.call(2, .active)
        await eventually("answered") { second.result == true }
        #expect(first.finishes == 1 && second.finishes == 1)
        #expect(world.system.answer(id).result == true)
        #expect(world.system.shown == [id])
    }

    @Test func hangingUpWhileTheAnswerIsOnItsWay() async {
        let (world, id) = await ringing()
        let action = world.system.answer(id)
        world.system.hangUp(id)
        #expect(action.finishes == 1)
        await eventually("rejected") { world.link.callRequests == ["answer c", "reject c"] }
        // The phone had answered already.
        world.link.call(2, .active)
        await eventually("ended") { world.link.callRequests.last == "end c" }
        #expect(world.system.shown.isEmpty)
    }

    @Test func aFailedHangUpIsOfferedAgain() async {
        let (world, id) = await active()
        let model = world.model()
        fail(world, LinkError.remote(.invalidArgument))
        world.system.hangUp(id)
        await eventually("said") { model.phoneCalls.first?.endFailed == true }
        #expect(model.callProblem == .controlFailed && world.system.shown.isEmpty)
        world.link.answer = FakeLink.accept
        model.endCall(id)
        await eventually("again") { world.link.callRequests.filter { $0 == "end c" }.count == 2 }
    }

    @Test func callKitDoesNotKnowTheCallThatIsEnded() async {
        let (world, id) = await active()
        world.system.endError = CocoaError(.featureUnsupported)
        world.calls.end(id)
        await eventually("asked") { world.link.callRequests.last == "end c" }
        #expect(world.system.shown.isEmpty)
    }

    @Test func theSystemResets() async {
        let (world, id) = await ringing()
        let model = world.model()
        let action = world.system.answer(id)
        world.calls.systemDidReset()
        #expect(action.finishes == 1)
        #expect(world.calls.calls.allSatisfy { !$0.isInCallKit })
        world.link.call(2, .active)
        await eventually("listed") { model.phoneCalls.count == 1 }
    }

    @Test func aRingingCallWithoutNewsIsNotBelievedForEver() async {
        var timing = World.fastCalls
        timing.ringing = .milliseconds(200)
        let world = World(callTiming: timing)
        world.controller.launch()
        world.connect()
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.shown.count == 1 }
        await eventually("no ghost") { world.system.shown.isEmpty && world.calls.calls.isEmpty }
    }

    @Test func unpairingEndsEverything() async throws {
        let (world, id) = await ringing()
        let action = world.system.answer(id)
        try await world.controller.unpair()
        #expect(world.system.shown.isEmpty && world.calls.calls.isEmpty && action.finishes == 1)
    }

    @Test func thePhoneUnpairs() async {
        let (world, _) = await active()
        world.link.set(.unpaired)
        await eventually("no ghost") { world.system.shown.isEmpty && world.calls.calls.isEmpty }
    }

    // MARK: Lost link

    @Test func aRingingCallIsEndedAfterTheGraceAndRingsAgainIfItStillDoes() async {
        let (world, _) = await ringing()
        world.link.set(.searching)
        await eventually("ended") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.unanswered] && world.calls.calls.isEmpty)
        world.connect()
        world.link.snapshot(session: 2, [FakeLink.callState(1, .ringing)])
        await eventually("rings again") { world.system.shown.count == 1 }
    }

    @Test func aShortBreakChangesNothing() async {
        let (world, id) = await active()
        let model = world.model()
        world.link.set(.searching)
        await eventually("says so") { model.activeCall?.isLinkLost == true }
        try? await Task.sleep(for: .milliseconds(250))
        #expect(world.system.shown == [id], "an active call stays longer than a ringing one")
        world.connect()
        world.link.snapshot(session: 2, [FakeLink.callState(2, .active)])
        await eventually("back") { model.activeCall?.isLinkLost == false }
        try? await Task.sleep(for: .milliseconds(600))
        #expect(world.system.shown == [id])
    }

    @Test func anActiveCallIsGivenUpHereAndListedWhenThePhoneIsBack() async {
        let (world, _) = await active()
        let model = world.model()
        world.link.set(.searching)
        await eventually("given up") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.failed])
        #expect(world.link.callRequests == ["answer c"], "losing the link never hangs up")
        world.connect()
        world.link.snapshot(session: 2, [FakeLink.callState(2, .active)])
        await eventually("listed") { model.phoneCalls.count == 1 }
        #expect(world.system.shown.isEmpty)
    }

    @Test func theCallEndedWhileTheLinkWasLost() async {
        let (world, _) = await active()
        world.link.set(.searching)
        world.connect()
        world.link.snapshot(session: 2)
        await eventually("no ghost") { world.system.shown.isEmpty && world.calls.calls.isEmpty }
    }

    @Test func anAnswerDuringABreakIsRepeated() async {
        let (world, id) = await ringing()
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        let action = world.system.answer(id)
        world.connect()
        world.link.snapshot(session: 2, [FakeLink.callState(1, .ringing)])
        await eventually("asked again") { world.link.callRequests.count == 2 }
        world.link.call(2, .active, session: 2)
        await eventually("answered") { action.result == true }
        #expect(world.system.shown == [id])
    }

    @Test func aHangUpDuringABreakIsRepeatedButNotForEver() async {
        let (world, id) = await active()
        world.link.set(.searching)
        await eventually("lost") { world.controller.status.transport == nil }
        world.system.hangUp(id)
        #expect(world.system.shown.isEmpty)
        world.connect()
        world.link.snapshot(session: 2, [FakeLink.callState(2, .active)])
        await eventually("asked again") { world.link.callRequests.filter { $0 == "end c" }.count == 2 }

        world.link.set(.searching)
        await eventually("forgotten") { world.calls.calls.isEmpty }
        world.connect()
        world.link.snapshot(session: 3, [FakeLink.callState(2, .active)])
        await eventually("listed") { world.calls.calls.count == 1 }
        await aMoment()
        #expect(world.link.callRequests.filter { $0 == "end c" }.count == 2, "somebody may be talking by now")
    }

    @Test func theAppIsAboutToBeSuspendedWithoutAConnection() async {
        let (world, _) = await active()
        #expect(world.runTime.expire == nil, "Bluetooth wakes the app")
        world.link.set(.searching)
        await eventually("holds") { world.runTime.expire != nil }
        world.runTime.expire?()
        #expect(world.system.shown.isEmpty)
    }

    @Test func wifiDoesNotWakeTheApp() async {
        let (world, _) = await ringing(.wifi)
        await world.controller.setForeground(true)
        #expect(world.runTime.expire == nil)
        await world.controller.setForeground(false)
        #expect(world.runTime.expire != nil)
        world.runTime.expire?()
        #expect(world.system.shown.isEmpty)
    }

    @Test func timeIsHeldOnlyWhileItIsNeeded() async {
        let (world, id) = await ringing()
        world.system.answer(id)
        #expect(world.runTime.expire != nil)
        world.link.call(2, .active)
        await eventually("released") { world.runTime.expire == nil }
    }

    // MARK: Placing

    @Test func placing() async {
        let (world, id) = await dialing()
        let model = world.model()
        #expect(world.system.events == [.start("+1 555 0100"), .connecting])
        #expect(world.link.placed.map(\.clientCallID) == [id.uuidString] && world.link.placed[0].subscriptionID == 2)
        world.link.call(2, .active, incoming: false, client: id.uuidString)
        await eventually("connected") { world.system.events.last == .connected }
        #expect(model.activeCall?.phase == .connected)
        model.setMuted(true)
        await eventually("muted") { model.activeCall?.isMuted == true }
        model.playTone("5")
        await eventually("tone") { world.link.callRequests.suffix(2) == ["mute true", "tones c 5"] }
        world.link.call(3, .holding, incoming: false)
        await eventually("held") { model.activeCall?.phase == .held }
        world.link.call(4, .active, incoming: false)
        model.endCall(id)
        await eventually("asked") { world.link.callRequests.last == "end c" }
        world.link.call(5, .ended, incoming: false)
        await eventually("gone") { world.calls.calls.isEmpty && model.activeCall == nil }
        #expect(world.system.shown.isEmpty)
        #expect(world.system.events.filter { $0 == .connected }.count == 1)
    }

    @Test func aMuteThatThePhoneRefusesIsNotShown() async {
        let (world, _) = await active()
        let model = world.model()
        fail(world, LinkError.remote(.unsupported))
        model.setMuted(true)
        await eventually("said") { model.callProblem == .controlFailed }
        #expect(model.activeCall?.isMuted == false)
    }

    @Test func theStateMayComeBeforeTheAck() async {
        let world = await connected()
        world.link.answer = { envelope in
            if case .placeCall(let place) = envelope.payload {
                world.link.call(1, .dialing, incoming: false, client: place.clientCallID.lowercased())
                await aMoment()
            }
            return FakeLink.accept(envelope)
        }
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("dialing") { world.system.events.contains(.connecting) }
        try? await Task.sleep(for: .milliseconds(600))
        #expect(world.system.shown.count == 1 && world.calls.calls.count == 1)
    }

    @Test func noCallStateAfterTheAck() async {
        let world = await connected()
        let model = world.model()
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("failed") { world.system.reasons == [.failed] }
        #expect(model.callProblem == .notConfirmed && world.calls.calls.isEmpty)
        // It began after all: listed, not hidden.
        world.link.call(1, .dialing, incoming: false, client: world.system.ids[0].uuidString)
        await eventually("listed") { model.phoneCalls.count == 1 }
        #expect(world.system.shown.isEmpty)
    }

    @Test(arguments: [(SBError.Code.permissionDenied, CallCenter.Problem.notAllowed), (.invalidArgument, .refused), (.busy, .busy), (.internal, .refused)])
    func thePhoneRefuses(_ code: SBError.Code, _ expected: CallCenter.Problem) async {
        let world = await connected()
        let model = world.model()
        fail(world, LinkError.remote(code))
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("failed") { world.system.reasons == [.failed] }
        #expect(model.callProblem == expected && (code == .internal || world.link.placed.count == 1))
    }

    @Test func aLostAckIsAskedForAgainWithTheSameId() async {
        let world = await connected()
        world.link.answer = { _ in
            if world.link.placed.count == 1 { throw LinkError.connectionLost }
            return FakeLink.accept(SBEnvelope())
        }
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("again") { world.link.placed.count == 2 }
        #expect(Set(world.link.placed.map(\.clientCallID)).count == 1)
        world.link.call(1, .dialing, incoming: false, client: world.link.placed[0].clientCallID)
        await eventually("dialing") { world.system.events.contains(.connecting) }
    }

    @Test func thePhoneNeverAnswers() async {
        let world = await connected()
        fail(world, LinkError.timedOut)
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("failed") { world.system.reasons == [.failed] }
        #expect(world.calls.calls.isEmpty)
    }

    @Test func withoutAConnectionItWaitsALittle() async {
        let world = World()
        world.controller.launch()
        world.link.set(.searching)
        let model = world.model()
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("failed") { world.system.reasons == [.failed] }
        #expect(model.callProblem == .notConnected && world.link.placed.isEmpty)

        await world.calls.place("5550100", subscriptionID: 0)
        world.connect()
        await eventually("placed") { world.link.placed.count == 1 }
    }

    @Test func hungUpBeforeItWasSent() async {
        let world = World()
        world.controller.launch()
        world.link.set(.searching)
        await world.calls.place("5550100", subscriptionID: 0)
        world.calls.end(world.system.ids[0])
        await eventually("gone") { world.calls.calls.isEmpty }
        world.connect()
        await aMoment()
        #expect(world.link.placed.isEmpty && world.system.shown.isEmpty)
    }

    @Test func hungUpBeforeThePhoneToldItsId() async {
        let world = await connected()
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("placed") { world.link.placed.count == 1 }
        let id = world.system.ids[0]
        world.system.hangUp(id)
        #expect(world.system.shown.isEmpty)
        world.link.call(1, .dialing, incoming: false, client: id.uuidString)
        await eventually("ended") { world.link.callRequests.last == "end c" }
        world.link.call(2, .ended, incoming: false)
        await eventually("gone") { world.calls.calls.isEmpty }
    }

    @Test func hungUpDuringABreakIsNotSentAgain() async {
        let world = await connected()
        world.link.answer = { _ in throw LinkError.connectionLost }
        await world.calls.place("5550100", subscriptionID: 0)
        await eventually("tried") { !world.link.placed.isEmpty }
        world.system.hangUp(world.system.ids[0])
        let count = world.link.placed.count
        await aMoment()
        #expect(world.link.placed.count <= count + 1)
        await eventually("gone") { world.calls.calls.isEmpty }
    }

    @Test func callKitRefusesTheCall() async {
        let world = await connected()
        let model = world.model()
        world.system.startError = CocoaError(.featureUnsupported)
        #expect(await !world.calls.place("5550100", subscriptionID: 0))
        #expect(model.callProblem == .system && world.calls.calls.isEmpty && world.link.placed.isEmpty)
    }

    @Test(arguments: ["112", "911", "1 1 2", "\u{06F1}\u{06F1}\u{06F2}", "999"])
    func emergencyNumbersAreRefused(_ number: String) async {
        let world = await connected()
        let model = world.model()
        #expect(await !world.calls.place(number, subscriptionID: 0))
        #expect(model.callProblem == .emergency && world.system.events.isEmpty)
        // Also when the system asks directly.
        let action = FakeCallSystem.Action()
        world.calls.performStart(UUID(), number: number, action)
        #expect(action.result == false && world.calls.calls.isEmpty)
        await aMoment()
        #expect(world.link.placed.isEmpty)
    }

    @Test func regionalEmergencyNumbers() {
        #expect(EmergencyNumbers.contains("115", region: "IR") && EmergencyNumbers.contains("125", region: "IR"))
        #expect(!EmergencyNumbers.contains("115", region: "US") && !EmergencyNumbers.contains("118", region: "IR"))
        for number in ["+15550112", "1120", "0911", "*112#", "#31#112", "", "5550100"] { #expect(!EmergencyNumbers.contains(number, region: "IR")) }
    }

    @Test(arguments: ["*100#", "#31#112", "**21*5550100#"])
    func serviceCodesAreRefused(_ code: String) async {
        let world = await connected()
        let model = world.model()
        #expect(await !world.calls.place(code, subscriptionID: 0))
        #expect(model.callProblem == .serviceCode && world.system.events.isEmpty)
    }

    @Test func androidInTheMiddleOfAChange() async {
        let (world, id) = await ringing()
        world.link.answer = { _ in
            if world.link.callRequests.count == 1 { throw LinkError.remote(.internal) }
            return FakeLink.accept(SBEnvelope())
        }
        let action = world.system.answer(id)
        await eventually("again") { world.link.callRequests == ["answer c", "answer c"] }
        world.link.call(2, .active)
        await eventually("answered") { action.result == true }
        world.link.answer = { _ in
            if world.link.callRequests.count == 3 { throw LinkError.remote(.internal) }
            return FakeLink.accept(SBEnvelope())
        }
        world.system.hangUp(id)
        await eventually("again") { world.link.callRequests.suffix(2) == ["end c", "end c"] }
    }

    @Test func aRejectThatComesTooLateBecomesAnEnd() async {
        let (world, id) = await ringing()
        world.link.answer = { envelope in
            if case .rejectCall = envelope.payload { throw LinkError.remote(.invalidArgument) }
            return FakeLink.accept(envelope)
        }
        world.system.hangUp(id)
        await eventually("ended") { world.link.callRequests == ["reject c", "end c"] }
        #expect(world.calls.calls.map(\.endFailed) == [false])
    }

    @Test func anOutgoingCallMayStayDialing() async {
        let (world, id) = await dialing()
        try? await Task.sleep(for: .seconds(1))
        #expect(world.system.shown == [id])
        world.link.call(2, .ended, incoming: false, reason: .remote)
        await eventually("over") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.remoteEnded])
    }

    @Test(arguments: ["", "5550100,12", "5550100;1", "MyBank", "abc", "---"])
    func whatIsNoNumber(_ text: String) async {
        let world = await connected()
        #expect(await !world.calls.place(text, subscriptionID: 0))
        #expect(world.system.events.isEmpty)
    }

    @Test func recents() {
        func intent(_ value: String?) -> INStartCallIntent {
            let handle = INPersonHandle(value: value, type: .phoneNumber)
            let person = INPerson(personHandle: handle, nameComponents: nil, displayName: nil, image: nil, contactIdentifier: nil, customIdentifier: nil)
            return INStartCallIntent(callRecordFilter: nil, callRecordToCallBack: nil, audioRoute: .unknown, destinationType: .normal, contacts: [person], callCapability: .audioCall)
        }
        #expect(StartCall.number(in: intent("+15550100")) == "+15550100")
        #expect(StartCall.number(in: intent(nil)) == nil && StartCall.number(in: intent("Unknown")) == nil)
    }

    // MARK: Two calls

    @Test func aSecondCallIsShownAndCanBeRejected() async {
        let (world, first) = await active()
        world.link.call(1, .ringing, "d")
        await eventually("shown") { world.system.ids.count == 2 }
        world.system.hangUp(world.system.ids[1])
        await eventually("rejected") { world.link.callRequests.last == "reject d" }
        world.link.call(2, .ended, "d")
        await eventually("gone") { world.calls.calls.count == 1 }
        #expect(world.system.shown == [first])
    }

    @Test func aSecondCallIsNotAnsweredWhileAnotherIsActive() async {
        let (world, first) = await active()
        world.link.call(1, .ringing, "d")
        await eventually("shown") { world.system.ids.count == 2 }
        let action = world.system.answer(world.system.ids[1])
        #expect(action.result == false && world.system.shown == [first])
        await aMoment()
        #expect(!world.link.callRequests.contains("answer d"))
    }

    @Test func endAndAccept() async {
        let (world, first) = await active()
        world.link.call(1, .ringing, "d")
        await eventually("shown") { world.system.ids.count == 2 }
        // CallKit asks for both in one transaction.
        world.system.hangUp(first)
        let action = world.system.answer(world.system.ids[1])
        await eventually("ends the first") { world.link.callRequests.last == "end c" }
        await aMoment()
        #expect(!world.link.callRequests.contains("answer d"), "not while the first is active on the phone")
        world.link.call(3, .ended)
        await eventually("answers") { world.link.callRequests.last == "answer d" }
        world.link.call(2, .active, "d")
        await eventually("answered") { action.result == true }
        #expect(world.system.shown == [world.system.ids[1]])
    }
}
