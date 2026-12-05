import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// Hold, a second call and swapping (calls.md, "Two calls").
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct TwoCallsTests {
    private struct Scene {
        let world: World
        let first: UUID
        var second = UUID()
    }

    /// One call of this iPhone with sound, that can be put on hold.
    private func talking(hold: SBCallState.Hold = .ready) async -> Scene {
        let world = World()
        world.link.openSound = { _ in FakeSound(.wifi) }
        world.controller.launch()
        world.calls.isForeground = true
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.call(1, .ringing, "a", hold: .notNow)
        await eventually("rings") { world.system.ids.count == 1 }
        let id = world.system.ids[0]
        let action = world.system.answer(id)
        world.link.call(2, .active, "a", hold: hold)
        await eventually("answered") { action.result == true }
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        return Scene(world: world, first: id)
    }

    /// And a second one that rings.
    private func waiting(hold: SBCallState.Hold = .ready) async -> Scene {
        var scene = await talking(hold: hold)
        scene.world.link.call(1, .ringing, "b", number: "+15550199", hold: hold)
        await eventually("rings too") { scene.world.system.ids.count == 2 }
        scene.second = scene.world.system.ids[1]
        return scene
    }

    /// The first on hold, the second talks.
    private func two() async -> Scene {
        let scene = await waiting()
        let (world, first, second) = (scene.world, scene.first, scene.second)
        let away = world.system.hold(first, true), answer = world.system.answer(second)
        await eventually("asked") { world.link.callRequests.last == "answer b holding" }
        world.link.call(3, .holding, "a", hold: .ready)
        world.link.call(2, .active, "b", number: "+15550199", hold: .ready)
        await eventually("both") { away.result == true && answer.result == true }
        await eventually("its sound") { world.link.soundRequests == ["a", "b"] && world.audio.state == .active(isHeard: true) }
        return scene
    }

    private func call(_ world: World, _ id: String) -> CallCenter.Call? { world.calls.calls.first { $0.callID == id } }

    // MARK: One call

    @Test func holdAndBack() async {
        let scene = await talking(), world = scene.world, model = world.model()
        #expect(world.system.holdable == [scene.first] && model.activeCall?.canHold == true)
        model.setHeld(true)
        await eventually("asked") { world.link.callRequests.last == "hold a" }
        #expect(world.device.isMuted, "nothing is sent any more, before the phone answers")
        #expect(world.system.held.isEmpty && model.activeCall?.isSwitching == true, "the phone has not done it")
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("held") { world.system.held == [scene.first] }
        #expect(model.activeCall?.phase == .held && model.activeCall?.canHold == true)
        model.setHeld(false)
        await eventually("asked back") { world.link.callRequests.last == "back a" }
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("back") { world.system.held.isEmpty && !world.device.isMuted }
        #expect(world.link.callRequests == ["answer a", "hold a", "back a"])
    }

    @Test func heldOnThePhoneTheSystemIsTold() async {
        let scene = await talking(), world = scene.world
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("told") { world.system.held == [scene.first] }
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("and back") { world.system.held.isEmpty }
        #expect(world.link.callRequests == ["answer a"], "nothing is asked of the phone")
    }

    @Test func anOlderPhoneAndOneWithoutFullControl() async {
        let old = await talking(hold: .unspecified)
        #expect(old.world.system.holdable.isEmpty && old.world.model().activeCall?.hold == .unknown)
        let basic = await talking(hold: .notAvailable), model = basic.world.model()
        #expect(basic.world.system.holdable.isEmpty && model.activeCall?.canHold == false)
        model.setHeld(true)
        #expect(model.callProblem == .holdNotAvailable)
        #expect(basic.world.link.callRequests == ["answer a"])
    }

    @Test func whatThePhoneRefusesStaysAsItWas() async {
        for (code, problem) in [(SBError.Code.busy, CallCenter.Problem.busy), (.permissionDenied, .holdNotAvailable), (.unsupported, .holdFailed)] {
            let scene = await talking(), world = scene.world, model = world.model()
            world.link.answer = { _ in throw LinkError.remote(code) }
            let action = world.system.hold(scene.first, true)
            await eventually("refused") { action.result == false && model.callProblem == problem }
            #expect(!world.device.isMuted && world.system.held.isEmpty && call(world, "a")?.state == .active)
        }
    }

    @Test func withoutNewsItIsGivenUp() async {
        let scene = await talking(), world = scene.world, model = world.model()
        let action = world.system.hold(scene.first, true)
        await eventually("given up") { action.result == false && model.callProblem == .holdFailed }
        #expect(!world.device.isMuted)
    }

    @Test func thePhoneIsInTheMiddleOfAChange() async {
        let scene = await talking(), world = scene.world
        var tries = 0
        world.link.answer = { envelope in
            tries += 1
            if tries < 3 { throw LinkError.remote(.internal) }
            return FakeLink.accept(envelope)
        }
        let action = world.system.hold(scene.first, true)
        await eventually("tried again") { tries >= 3 }
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("done") { action.result == true }
    }

    // MARK: A second call

    @Test func holdAndAcceptFromCallKit() async {
        let scene = await two(), world = scene.world, model = world.model()
        #expect(world.link.callRequests == ["answer a", "answer b holding"], "one request for both")
        #expect(model.activeCall?.number == "+15550199" && model.heldCall?.number == "+15550100" && model.canSwapCalls)
        #expect(world.device.starts == 1, "the hardware goes on from one call to the other")
        #expect(!world.device.isMuted && world.system.held == [scene.first])
    }

    @Test func theSystemMayAnswerFirstAndHoldAfterwards() async {
        let scene = await waiting(), world = scene.world
        let answer = world.system.answer(scene.second), away = world.system.hold(scene.first, true)
        await eventually("asked") { world.link.callRequests.last == "answer b holding" }
        world.link.call(2, .active, "b", hold: .ready)
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("done") { answer.result == true && away.result == true }
        #expect(world.link.callRequests == ["answer a", "answer b holding"])
    }

    @Test func endAndAccept() async {
        let scene = await waiting(), world = scene.world
        world.system.hangUp(scene.first)
        let answer = world.system.answer(scene.second)
        await eventually("ends first") { world.link.callRequests.last == "end a" }
        await aMoment()
        #expect(!world.link.callRequests.contains { $0.hasPrefix("answer b") })
        world.link.call(3, .ended, "a", reason: .local)
        await eventually("then answers") { world.link.callRequests.last == "answer b" }
        world.link.call(2, .active, "b", hold: .ready)
        await eventually("answered") { answer.result == true }
    }

    @Test func theChoicesOfTheCallScreen() async {
        for holding in [true, false] {
            let scene = await waiting(), world = scene.world, model = world.model()
            #expect(model.waitingCall?.number == "+15550199" && model.waitingCall?.canAnswerHolding == true)
            model.answerWaiting(holding: holding)
            await eventually("asked") { world.link.callRequests.last == (holding ? "answer b holding" : "end a") }
            #expect(world.system.wishes == [holding ? [.held(scene.first, true), .answer(scene.second)] : [.end(scene.first), .answer(scene.second)]])
        }
        let scene = await waiting(), world = scene.world, model = world.model()
        model.endCall(scene.second)
        await eventually("declined") { world.link.callRequests.last == "reject b" }
        #expect(model.activeCall?.phase == .connected)
    }

    @Test func aNetworkWithoutHoldingOffersOnlyTheRest() async {
        let scene = await waiting(hold: .notNow), world = scene.world, model = world.model()
        #expect(model.waitingCall?.canAnswerHolding == false && world.system.holdable.isEmpty)
        let answer = world.system.answer(scene.second)
        await eventually("not possible") { answer.result == false }
        #expect(call(world, "a")?.isInCallKit == true && world.link.callRequests == ["answer a"])
    }

    @Test func whatThePhoneRefusesWhileAnsweringLeavesTheFirstAlone() async {
        let scene = await waiting(), world = scene.world, model = world.model()
        world.link.answer = { envelope in
            if case .answerCall = envelope.payload { throw LinkError.remote(.busy) }
            return FakeLink.accept(envelope)
        }
        let away = world.system.hold(scene.first, true), answer = world.system.answer(scene.second)
        await eventually("refused") { away.result == false && answer.result == false && model.callProblem == .busy }
        #expect(!world.device.isMuted && world.system.shown == [scene.first] && world.audio.state == .active(isHeard: true))
    }

    // MARK: Swapping

    @Test func swapFromTheScreen() async {
        let scene = await two(), world = scene.world, model = world.model()
        model.swapCalls()
        await eventually("one request") { world.link.callRequests.last == "back a" }
        #expect(world.device.isMuted, "silent for both until the phone has done it")
        #expect(world.system.wishes.last == [.held(scene.second, true), .held(scene.first, false)])
        world.link.call(3, .holding, "b", number: "+15550199", hold: .ready)
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("swapped") { world.system.held == [scene.second] && world.link.soundRequests == ["a", "b", "a"] && !world.device.isMuted }
        #expect(model.activeCall?.id == scene.first && model.heldCall?.id == scene.second && !model.isCallHidden)
        #expect(world.device.starts == 1)
        #expect(world.link.callRequests.filter { $0.hasPrefix("hold") || $0.hasPrefix("back") } == ["back a"])
    }

    @Test func swapFromCallKitInEitherOrder() async {
        for backFirst in [false, true] {
            let scene = await two(), world = scene.world
            let actions = backFirst ? [world.system.hold(scene.first, false), world.system.hold(scene.second, true)]
                : [world.system.hold(scene.second, true), world.system.hold(scene.first, false)]
            await eventually("one request") { world.link.callRequests.last == "back a" }
            world.link.call(3, .holding, "b", hold: .ready)
            world.link.call(4, .active, "a", hold: .ready)
            await eventually("done") { actions.allSatisfy { $0.result == true } }
            await aMoment()
            #expect(world.link.callRequests == ["answer a", "answer b holding", "back a"])
        }
    }

    @Test func swappedOnThePhone() async {
        let scene = await two(), world = scene.world, model = world.model()
        world.link.call(3, .holding, "b", number: "+15550199", hold: .ready)
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("told") { world.system.held == [scene.second] && model.activeCall?.id == scene.first }
        #expect(world.link.callRequests == ["answer a", "answer b holding"])
        await eventually("the sound follows") { world.link.soundRequests.last == "a" && !world.device.isMuted }
    }

    @Test func nothingIsSentToTheHeldCall() async {
        let world = World()
        var sounds: [FakeSound] = []
        let scene = await two(world: world) { sounds.append($0) }
        #expect(sounds.count == 2 && sounds[0].stops == 1 && sounds[1].stops == 0 && world.device.running === sounds[1])
        world.calls.playTones(scene.second, "7")
        await eventually("a tone to the one that talks") { world.link.callRequests.last == "tones b 7" }
        let model = world.model()
        model.playTone("8")
        await eventually("and from the screen") { world.link.callRequests.last == "tones b 8" }
        world.calls.setMuted(scene.second, true)
        await eventually("muted") { world.device.isMuted && model.activeCall?.isMuted == true }
        model.swapCalls()
        world.link.call(3, .holding, "b", hold: .ready)
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("the mute was of the other call") { model.activeCall?.id == scene.first && model.activeCall?.isMuted == false && !world.device.isMuted }
    }

    private func two(world: World, opened: @escaping (FakeSound) -> Void) async -> Scene {
        world.link.openSound = { _ in
            let sound = FakeSound(.wifi)
            opened(sound)
            return sound
        }
        world.controller.launch()
        world.calls.isForeground = true
        world.connect()
        world.link.call(1, .ringing, "a", hold: .notNow)
        await eventually("rings") { world.system.ids.count == 1 }
        world.system.answer(world.system.ids[0])
        world.link.call(2, .active, "a", hold: .ready)
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        world.link.call(1, .ringing, "b", number: "+15550199", hold: .ready)
        await eventually("rings too") { world.system.ids.count == 2 }
        world.system.hold(world.system.ids[0], true)
        world.system.answer(world.system.ids[1])
        world.link.call(3, .holding, "a", hold: .ready)
        world.link.call(2, .active, "b", number: "+15550199", hold: .ready)
        await eventually("its sound") { world.link.soundRequests == ["a", "b"] && world.audio.state == .active(isHeard: true) }
        return Scene(world: world, first: world.system.ids[0], second: world.system.ids[1])
    }

    // MARK: One of them ends

    @Test func theHeldOneStaysUntilAndroidOrTheUserTakesItBack() async {
        let scene = await two(), world = scene.world, model = world.model()
        world.link.call(3, .ended, "b", reason: .remote)
        await eventually("one left") { world.system.shown == [scene.first] }
        await aMoment()
        #expect(world.link.callRequests == ["answer a", "answer b holding"] && model.activeCall?.phase == .held, "never by itself")
        #expect(world.system.held == [scene.first])
        model.setHeld(false)
        await eventually("the user") { world.link.callRequests.last == "back a" }
    }

    @Test func androidTakesItBack() async {
        let scene = await two(), world = scene.world
        world.system.hangUp(scene.second)
        await eventually("ends") { world.link.callRequests.last == "end b" }
        world.link.call(3, .ended, "b", reason: .local)
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("back") { world.system.held.isEmpty && world.link.soundRequests.last == "a" }
        #expect(world.link.callRequests.last == "end b", "nobody asked for it")
    }

    @Test func aReconnectKnowsBoth() async {
        let scene = await two(), world = scene.world
        var held = FakeLink.callState(5, .holding, "a"), active = FakeLink.callState(5, .active, "b")
        held.hold = .ready
        active.hold = .ready
        world.link.snapshot(session: 2, [held, active])
        await aMoment()
        #expect(world.system.shown == [scene.first, scene.second] && world.system.held == [scene.first])
        world.link.snapshot(session: 3, [active])
        await eventually("one is over") { world.system.shown == [scene.second] }
    }

    @Test func eachCallGoesToTheAndroidPhoneByItself() async {
        let scene = await two(), world = scene.world, model = world.model()
        model.giveToPhone()
        await eventually("the one that talks") { world.link.callRequests.last == "move phone b" }
        await eventually("gone") { world.system.shown == [scene.first] }
        #expect(call(world, "b")?.isOnPhone == true && call(world, "a")?.state == .holding)
        #expect(model.activeCall?.id == scene.first)
    }

    @Test func aThirdCallIsThePhones() async {
        let scene = await two(), world = scene.world
        world.system.refuses = true
        world.link.call(1, .ringing, "c", number: "+15550111", hold: .notNow)
        await eventually("not shown") { call(world, "c")?.isInCallKit == false }
        #expect(world.system.shown == [scene.first, scene.second])
    }

    @Test func noOtherCallIsPlacedMeanwhile() async {
        let scene = await talking(), world = scene.world, model = world.model()
        #expect(await world.calls.place("+15550123", subscriptionID: 1) == false)
        #expect(model.callProblem == .busy && world.link.placed.isEmpty && world.system.shown == [scene.first])
    }

    // MARK: A call of this iPhone's own SIM

    @Test func iOSHoldsForItsOwnCallAndItIsTakenBackAfterwards() async {
        let scene = await talking(), world = scene.world
        world.system.delegate?.otherCallsChanged(true)
        let away = world.system.hold(scene.first, true)
        await eventually("asked") { world.link.callRequests.last == "hold a" }
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("held") { away.result == true }
        world.system.delegate?.otherCallsChanged(false)
        await eventually("back") { world.link.callRequests.last == "back a" }
        world.link.call(4, .active, "a", hold: .ready)
        await eventually("talks") { world.system.held.isEmpty }
    }

    @Test func whatTheUserPutOnHoldStaysThere() async {
        let scene = await talking(), world = scene.world, model = world.model()
        model.setHeld(true)
        await eventually("asked") { world.link.callRequests.last == "hold a" }
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("held") { world.system.held == [scene.first] }
        world.system.delegate?.otherCallsChanged(true)
        world.system.delegate?.otherCallsChanged(false)
        await aMoment()
        #expect(world.link.callRequests.last == "hold a")
    }

    @Test func iOSTakesItBackItself() async {
        let scene = await talking(), world = scene.world
        world.system.delegate?.otherCallsChanged(true)
        world.system.hold(scene.first, true)
        await eventually("asked") { world.link.callRequests.last == "hold a" }
        world.link.call(3, .holding, "a", hold: .ready)
        await eventually("held") { world.system.held == [scene.first] }
        world.system.delegate?.otherCallsChanged(false)
        world.system.hold(scene.first, false)
        await eventually("asked once") { world.link.callRequests.last == "back a" }
        world.link.call(4, .active, "a", hold: .ready)
        await aMoment()
        #expect(world.link.callRequests.filter { $0 == "back a" }.count == 1 && world.system.held.isEmpty)
    }

    // MARK: Nothing is left behind

    @Test func everyActionIsFinishedOnce() async {
        let scene = await two(), world = scene.world
        let actions = [world.system.hold(scene.second, true), world.system.hold(scene.first, false)]
        world.link.call(3, .ended, "b", reason: .remote)
        world.link.call(4, .ended, "a", reason: .remote)
        await eventually("no ghost") { world.system.shown.isEmpty }
        #expect(actions.allSatisfy { $0.finishes == 1 })
        #expect(world.audio.state == .none && world.runTime.expire == nil)
    }
}
