import AVFAudio
import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Synchronization
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct CallAudioTests {
    private struct Failure: Error {}

    /// Every sound that is asked for, and a connected phone.
    @MainActor
    private final class Sounds {
        var opened: [FakeSound] = []
        var last: FakeSound? { opened.last }
        var refuses = false
    }

    private func world(_ transport: Transport? = .wifi) async -> (World, Sounds) {
        let world = World(), sounds = Sounds()
        world.link.openSound = { [unowned world] _ in
            if sounds.refuses { throw LinkError.audioUnavailable }
            let sound = FakeSound(world.link.status.transport ?? .wifi)
            sounds.opened.append(sound)
            return sound
        }
        world.controller.launch()
        world.calls.isForeground = true
        if let transport {
            world.connect(transport)
            await eventually("connected") { world.controller.status.transport != nil }
        }
        return (world, sounds)
    }

    /// Rings, is answered here, and the phone says that it is active.
    private func answer(_ world: World) async -> UUID {
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        let id = world.system.ids[0]
        let action = world.system.answer(id)
        world.link.call(2, .active)
        await eventually("answered") { action.result == true }
        return id
    }

    private func talking() async -> (World, Sounds, UUID) {
        let (world, sounds) = await world()
        let id = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        return (world, sounds, id)
    }

    @Test func nothingBeforeTheCallIsActive() async {
        let (world, _) = await world()
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        await aMoment()
        #expect(world.link.soundRequests.isEmpty && !world.link.callActive && world.device.starts == 0)
        world.system.answer(world.system.ids[0])
        await eventually("Wi-Fi is prepared") { world.link.callActive }
        await aMoment()
        #expect(world.link.soundRequests.isEmpty && world.audio.state == .none, "the phone has not confirmed the answer")
        world.link.call(2, .active)
        await eventually("opened") { world.link.soundRequests == ["c"] }
        #expect(world.device.starts == 0 && world.audio.state == .connecting, "CallKit has not activated the session")
        world.system.delegate?.audioActivated()
        await eventually("runs") { world.audio.state == .active(isHeard: true) }
        #expect(world.device.events == ["prepared", "activated"] && world.device.running != nil && world.audio.route == .wifi)
    }

    @Test func theSessionMayComeFirst() async {
        let (world, sounds) = await world()
        sounds.refuses = true
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        await aMoment()
        #expect(world.device.starts == 0 && sounds.opened.isEmpty)
        sounds.refuses = false
        await eventually("runs") { world.device.running != nil && world.device.running === sounds.last }
    }

    @Test func theEndOfTheCallEndsEverything() async {
        let (world, sounds, _) = await talking()
        world.link.call(3, .ended, reason: .remote)
        await eventually("over") { sounds.last?.stops == 1 }
        #expect(world.device.running == nil && world.audio.state == .none && !world.audio.isRunning)
        await eventually("Wi-Fi is not kept") { !world.link.callActive }
        world.system.delegate?.audioDeactivated()
        #expect(world.device.events == ["prepared", "activated", "deactivated"])
        await aMoment()
        #expect(world.link.soundRequests.count == 1)
    }

    @Test func hangingUpHereStopsTheMicrophoneAtOnce() async {
        let (world, sounds, id) = await talking()
        world.system.hangUp(id)
        #expect(world.device.running == nil && !world.audio.isRunning)
        await eventually("stopped") { sounds.last?.stops == 1 }
    }

    @Test func terminationResetAndUnpairStopTheSound() async {
        for how in ["terminate", "reset", "unpair", "deactivate"] {
            let (world, sounds, _) = await talking()
            switch how {
            case "terminate": world.calls.terminate()
            case "reset": world.system.delegate?.systemDidReset()
            case "unpair": world.calls.reset()
            default: world.system.delegate?.audioDeactivated()
            }
            #expect(world.device.running == nil && !world.audio.isRunning, "\(how)")
            if how != "deactivate" { await eventually("stopped by \(how)") { sounds.last?.stops == 1 } }
        }
    }

    @Test func bluetoothCarriesTheSoundToo() async {
        let (world, sounds) = await world(.bluetooth)
        let model = world.model()
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        #expect(sounds.opened.count == 1 && world.audio.route == .bluetooth && model.activeCall?.soundRoute == .bluetooth)
        // Wi-Fi comes: v1 does not move what runs.
        world.connect(.wifi)
        await aMoment()
        #expect(sounds.opened.count == 1 && model.activeCall?.soundRoute == .bluetooth)
    }

    @Test func aPhoneWithoutSoundOverBluetoothIsSaidAndWifiHelpsLater() async {
        let (world, sounds) = await world(.bluetooth)
        sounds.refuses = true
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        #expect(world.audio.state == .connecting)
        await eventually("said") { world.audio.state == .unavailable(.bluetooth) }
        await eventually("Wi-Fi is not kept in the background for nothing") { !world.link.callActive }
        #expect(world.device.starts == 0, "no microphone without a place to send")
        sounds.refuses = false
        world.connect(.wifi)
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        #expect(world.link.callActive && world.audio.route == .wifi)
    }

    // MARK: A transport dies during the call (C-04, C-05)

    @Test(arguments: [Transport.wifi, .bluetooth]) func theOtherWayTakesOver(first: Transport) async {
        let (world, sounds) = await world(first)
        let model = world.model()
        let id = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("sound") { model.activeCall?.soundRoute == first }
        try? await Task.sleep(for: .milliseconds(80))
        let other: Transport = first == .wifi ? .bluetooth : .wifi
        sounds.last?.end()
        world.connect(other)
        await eventually("sound on the other way") { model.activeCall?.soundRoute == other && model.activeCall?.audio == .active(isHeard: true) }
        // The hardware never stopped, the call never noticed, and nobody pressed anything.
        #expect(world.device.starts == 1 && world.device.replaced == 1 && world.system.reasons.isEmpty)
        #expect(world.calls.calls.map(\.id) == [id] && !world.calls.isLinkLost)
        #expect((world.audio.lastGap ?? .seconds(9)) < .seconds(1))
        #expect(sounds.opened[0].stops == 0)
    }

    /// The order in which the pieces notice is not fixed: the state of the link may be older or newer than the end of the sound.
    @Test func theLinkChangesFirst() async {
        let (world, sounds, _) = await talking()
        try? await Task.sleep(for: .milliseconds(80))
        world.connect(.bluetooth)
        await aMoment()
        #expect(sounds.opened.count == 1, "its connection lives")
        sounds.last?.end()
        await eventually("again") { sounds.opened.count == 2 && world.audio.route == .bluetooth }
    }

    @Test func aMomentWithoutAnyConnection() async {
        let (world, sounds, _) = await talking()
        world.link.set(.searching)
        sounds.last?.end()
        await eventually("silent") { world.device.running == nil }
        #expect(world.audio.state == .connecting || world.audio.state == .unavailable(.noConnection))
        world.connect(.bluetooth)
        await eventually("again") { world.audio.state == .active(isHeard: true) && world.audio.route == .bluetooth }
        #expect(world.calls.calls.count == 1)
    }

    @Test func aShortGapKeepsTheHardwareAndALongOneEndsIt() async {
        let (world, sounds, _) = await talking()
        sounds.refuses = true
        sounds.last?.end()
        await eventually("gap") { world.audio.state == .connecting }
        #expect(world.device.isStarted && world.device.running == nil && world.audio.isRunning && world.audio.route == nil)
        await eventually("given up") { world.audio.state == .unavailable(.refused) }
        #expect(!world.device.isStarted && !world.audio.isRunning, "the microphone is off")
        sounds.refuses = false
        await eventually("again") { world.audio.state == .active(isHeard: true) }
        #expect(world.device.starts == 2)
    }

    /// A phone that ends every connection at once is not asked without a pause.
    @Test func soundThatNeverLastsIsNotHammered() async {
        let (world, sounds) = await world()
        world.link.openSound = { _ in
            let sound = FakeSound()
            sounds.opened.append(sound)
            sound.end()
            return sound
        }
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        try? await Task.sleep(for: .milliseconds(500))
        #expect((2...30).contains(sounds.opened.count))
    }

    @Test func mutedStaysMutedAcrossTheChange() async {
        let (world, sounds, id) = await talking()
        world.system.delegate?.performMute(id, true, FakeCallSystem.Action())
        await eventually("muted") { world.calls.calls.first?.isMuted == true }
        try? await Task.sleep(for: .milliseconds(80))
        sounds.last?.end()
        world.connect(.bluetooth)
        await eventually("again") { world.audio.route == .bluetooth }
        #expect(world.device.isMuted)
    }

    @Test func theSessionIsPreparedBeforeItIsActivated() async {
        let (world, _) = await world()
        #expect(await world.calls.place("+1 555 0100", subscriptionID: 2))
        #expect(world.device.events == ["prepared"])
        // A call that is only ringing, and one that is refused, touch nothing.
        let (other, _) = await self.world()
        other.link.call(1, .ringing)
        await eventually("rings") { other.system.ids.count == 1 }
        #expect(other.device.events.isEmpty)
        other.system.hangUp(other.system.ids[0])
        #expect(other.device.events.isEmpty)
    }

    @Test func aRefusalIsTriedAgain() async {
        let (world, sounds) = await world()
        sounds.refuses = true
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("said") { world.audio.state == .unavailable(.refused) }
        sounds.refuses = false
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
    }

    @Test func aBrokenConnectionIsOpenedAgain() async {
        let (world, sounds, _) = await talking()
        let first = sounds.last
        first?.end()
        await eventually("again") { world.device.running != nil && world.device.running !== first }
        #expect(world.audio.state == .active(isHeard: true) && sounds.opened.count == 2 && first?.stops == 0)
    }

    @Test func stoppedByThePhoneIsNotTakenBack() async {
        let (world, sounds, _) = await talking()
        sounds.last?.end(stopped: true)
        await eventually("said") { world.audio.state == .unavailable(.refused) }
        await aMoment()
        #expect(sounds.opened.count == 1 && world.device.running == nil)
        // The user comes back to the app and wants it here.
        world.calls.isForeground = false
        world.calls.isForeground = true
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
    }

    @Test func aHeldCallSendsNothingAndOpensNothing() async {
        let (world, sounds, _) = await talking()
        world.link.call(3, .holding)
        await eventually("silent") { world.device.isMuted }
        #expect(world.device.running === sounds.last && sounds.last?.stops == 0)
        sounds.last?.end()
        await aMoment()
        await aMoment()
        #expect(sounds.opened.count == 1)
        world.link.call(4, .active)
        await eventually("goes on") { sounds.opened.count == 2 && world.audio.state == .active(isHeard: true) }
        #expect(!world.device.isMuted)
    }

    @Test func aLostSessionStopsTheSound() async {
        let (world, sounds, _) = await talking()
        world.link.set(.searching)
        sounds.last?.end()
        await eventually("stopped") { world.device.running == nil }
        await eventually("said") { world.audio.state == .unavailable(.noConnection) }
        #expect(world.calls.isLinkLost)
    }

    @Test func anOutgoingCallHasSoundWhileDialing() async {
        let (world, sounds) = await world()
        #expect(await world.calls.place("+1 555 0100", subscriptionID: 2))
        world.system.delegate?.audioActivated()
        await eventually("placed") { world.link.placed.count == 1 }
        #expect(world.link.soundRequests.isEmpty)
        world.link.call(1, .dialing, incoming: false, client: world.system.ids[0].uuidString)
        await eventually("sound") { world.device.running != nil }
        // Answered: the same connection goes on.
        world.link.call(2, .active, incoming: false)
        await eventually("active") { world.calls.calls.first?.state == .active }
        await aMoment()
        #expect(sounds.opened.count == 1 && world.device.starts == 1)
    }

    @Test func aRefusedDialingCallIsTriedAgainWhenAnswered() async {
        let (world, sounds) = await world()
        sounds.refuses = true
        #expect(await world.calls.place("+1 555 0100", subscriptionID: 2))
        world.system.delegate?.audioActivated()
        await eventually("placed") { world.link.placed.count == 1 }
        world.link.call(1, .dialing, incoming: false, client: world.system.ids[0].uuidString)
        await eventually("said") { world.audio.state == .unavailable(.refused) }
        sounds.refuses = false
        world.link.call(2, .active, incoming: false)
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
    }

    @Test func muteIsConsistent() async {
        let (world, _, id) = await talking()
        let model = world.model()
        // Silent at once, also before the phone answers.
        var release: CheckedContinuation<Void, Never>?
        world.link.answer = { envelope in
            await withCheckedContinuation { release = $0 }
            return FakeLink.accept(envelope)
        }
        world.system.delegate?.performMute(id, true, FakeCallSystem.Action())
        #expect(world.device.isMuted)
        await eventually("asked") { release != nil }
        #expect(model.activeCall?.isMuted == false)
        release?.resume()
        await eventually("muted") { model.activeCall?.isMuted == true }
        #expect(world.device.isMuted)
        // Heard again only when the phone agreed.
        release = nil
        world.system.delegate?.performMute(id, false, FakeCallSystem.Action())
        await eventually("asked") { release != nil }
        #expect(world.device.isMuted)
        release?.resume()
        await eventually("not muted") { !world.device.isMuted }
        #expect(model.activeCall?.isMuted == false)
        // The phone refuses: not muted, and it says so everywhere.
        world.link.answer = { _ in throw LinkError.remote(.internal) }
        let action = FakeCallSystem.Action()
        world.system.delegate?.performMute(id, true, action)
        #expect(world.device.isMuted)
        await eventually("refused") { action.result == false && !world.device.isMuted }
        #expect(model.activeCall?.isMuted == false && model.callProblem == .controlFailed)
    }

    @Test func theMicrophoneIsAskedForAtTheFirstAnswer() async {
        let (world, _) = await world()
        world.device.microphone = .notAsked
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        await aMoment()
        #expect(world.device.questions == 0)
        world.system.answer(world.system.ids[0])
        await eventually("asked") { world.device.questions == 1 }
        world.link.call(2, .active)
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        #expect(world.device.usesMicrophone && world.device.questions == 1)
    }

    @Test func lockedIPhoneListensFirstAndAsksWhenOpened() async {
        let (world, _) = await world()
        world.calls.isForeground = false
        world.device.microphone = .notAsked
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("listens") { world.audio.state == .active(isHeard: false) }
        #expect(world.device.questions == 0 && !world.device.usesMicrophone)
        world.calls.isForeground = true
        await eventually("heard") { world.audio.state == .active(isHeard: true) }
        #expect(world.device.questions == 1 && world.device.usesMicrophone)
    }

    @Test func aRefusedMicrophoneIsSaid() async {
        let (world, _) = await world()
        world.device.microphone = .notAsked
        world.device.answer = .denied
        let model = world.model()
        _ = await answer(world)
        world.system.delegate?.audioActivated()
        await eventually("listens") { model.activeCall?.audio == .active(isHeard: false) && model.activeCall?.isMicrophoneDenied == true }
        #expect(!world.device.usesMicrophone)
    }

    @Test func speaker() async {
        let (world, _, _) = await talking()
        let model = world.model()
        model.setSpeaker(true)
        #expect(model.activeCall?.isSpeaker == true && world.device.isSpeaker)
        // A headset takes over: the button follows.
        world.device.route(speaker: false)
        #expect(model.activeCall?.isSpeaker == false)
        world.system.delegate?.audioDeactivated()
        model.setSpeaker(true)
        #expect(!world.device.isSpeaker, "not without the session")
    }

    @Test func routeChangesAndInterruptionsStartAgain() async {
        let (world, sounds, _) = await talking()
        world.device.onRestartNeeded()
        #expect(world.device.starts == 2 && world.device.running === sounds.last && sounds.opened.count == 1)
        // The device fails once, and works after the next change.
        world.device.startError = Failure()
        world.device.onRestartNeeded()
        #expect(world.audio.state == .unavailable(.device) && world.device.running == nil)
        world.device.startError = nil
        world.device.onRestartNeeded()
        #expect(world.audio.state == .active(isHeard: true))
        // After the call nothing starts any more.
        world.link.call(3, .ended)
        await eventually("over") { world.audio.state == .none }
        world.device.onRestartNeeded()
        #expect(world.device.running == nil)
    }

    @Test func endAndAcceptMovesTheSound() async {
        let (world, sounds, first) = await talking()
        world.link.call(1, .ringing, "d")
        await eventually("second") { world.system.ids.count == 2 }
        world.system.hangUp(first)
        world.system.answer(world.system.ids[1])
        world.link.call(3, .ended, "c", reason: .local)
        world.link.call(2, .active, "d")
        await eventually("moved") { world.link.soundRequests == ["c", "d"] && world.device.running === sounds.last && sounds.opened.count == 2 }
        #expect(sounds.opened[0].stops == 1)
    }

    @Test func answeredOnTheAndroidPhoneHasNoSoundHere() async {
        let (world, sounds) = await world()
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        world.link.call(2, .active)
        await eventually("elsewhere") { world.system.reasons == [.answeredElsewhere] }
        await aMoment()
        #expect(sounds.opened.isEmpty && world.audio.state == .none && !world.link.callActive)
    }

    @Test func runningSoundNeedsNoBackgroundTask() async {
        let (world, _, _) = await talking()
        world.calls.isForeground = false
        #expect(world.runTime.expire == nil)
        world.system.delegate?.audioDeactivated()
        #expect(world.runTime.expire != nil, "only Wi-Fi, and nothing keeps the app running")
    }

    // MARK: The way of the samples

    @Test func ringKeepsOrderAndLimits() {
        let ring = SampleRing(capacity: 8)
        #expect(ring.write([1, 2, 3, 4, 5], count: 5) == 5)
        var out = [Float](repeating: 0, count: 8)
        #expect(ring.read(into: &out, count: 3) == 3 && out.prefix(3) == [1, 2, 3])
        #expect(ring.write([6, 7, 8, 9, 10, 11, 12], count: 7) == 6 && ring.count == 8)
        #expect(ring.read(into: &out, count: 100) == 8 && out == [4, 5, 6, 7, 8, 9, 10, 11])
        #expect(ring.read(into: &out, count: 1) == 0 && ring.count == 0)
    }

    @Test(arguments: [8_000.0, 16_000, 24_000, 44_100, 48_000])
    func microphoneFramesKeepTheTone(rate: Double) throws {
        let ring = SampleRing(capacity: Int(rate))
        let maker = try #require(FrameMaker(rate: rate))
        let tone = (0..<Int(rate)).map { Float(0.5 * sin(Double($0) * 2 * .pi * 400 / rate)) }
        var frames: [[Int16]] = []
        // As the hardware gives it: uneven pieces.
        var offset = 0, step = 0
        while offset < tone.count {
            let count = min([128, 470, 512, 1024][step % 4], tone.count - offset)
            tone.withUnsafeBufferPointer { _ = ring.write($0.baseAddress! + offset, count: count) }
            offset += count
            step += 1
            frames += maker.add(from: ring)
        }
        #expect((48...50).contains(frames.count) && frames.allSatisfy { $0.count == PCM.samplesPerFrame })
        let middle = frames.dropFirst(5).flatMap { $0 }
        let crossings = zip(middle, middle.dropFirst()).count { $0 < 0 && $1 >= 0 }
        let seconds = Double(middle.count) / 16_000
        #expect(abs(Double(crossings) / seconds - 400) < 5)
        #expect((14_000...18_000).contains(Int(middle.max() ?? 0)))
        #expect(FrameMaker(rate: 0) == nil)
    }

    @Test func theOtherVoiceIsLouderAndNeverCut() {
        #expect(EarGain.raised(0) == 0 && abs(EarGain.raised(1_000) - 1_600 / 32_768) < 0.001)
        let steps = stride(from: -32_768, through: 32_767, by: 256).map { EarGain.raised(Int16($0)) }
        #expect(steps.allSatisfy { abs($0) < 1 } && zip(steps, steps.dropFirst()).allSatisfy { $0 < $1 })
    }

    @Test func theVoiceIsRaisedAndNeverCut() {
        var voice = VoiceGain()
        #expect(voice.raised([0, 1_000, -1_000]) == [0, 2_499, -2_499])
        // Close to the microphone: at -6 dBFS from the next frame on, and bent nowhere.
        let loud = (0..<320).map { Int16(32_000 * sin(Double($0) * 0.2)) }
        #expect(voice.raised(loud).allSatisfy { abs(Int($0)) <= 32_767 })
        let next = voice.raised(loud)
        #expect((15_500...16_500).contains(next.map { abs(Int($0)) }.max() ?? 0))
        #expect(zip(next, loud).allSatisfy { abs(Float($0) - Float($1) * voice.gain) < 2 })
        // Then it comes back, slowly.
        let quiet = loud.map { $0 / 40 }
        for _ in 0..<50 { _ = voice.raised(quiet) }
        #expect(voice.gain < 1)
        for _ in 0..<200 { _ = voice.raised(quiet) }
        #expect(voice.gain == VoiceGain.most)
    }

    @Test func hardwareThatStandsStillIsNoticed() {
        let stalls = Atomic(0)
        let pump = SoundPump(FakeSound(), rate: 16_000, isMuted: false) { stalls.wrappingAdd(1, ordering: .relaxed) }
        let start = ContinuousClock.now
        var samples = [Float](repeating: 0, count: 160)
        func runs(microphone: Bool, speaker: Bool) {
            if microphone { pump.capture(&samples, count: 160) }
            if speaker { pump.render(into: &samples, count: 160) }
        }
        for tick in 0..<50 {
            runs(microphone: true, speaker: true)
            pump.checkStall(now: start + .milliseconds(100 * tick))
        }
        #expect(stalls.load(ordering: .relaxed) == 0)
        // Only the microphone stops.
        for tick in 50..<95 {
            runs(microphone: false, speaker: true)
            pump.checkStall(now: start + .milliseconds(100 * tick))
        }
        #expect(stalls.load(ordering: .relaxed) == 2)
    }

    /// Another connection while the hardware runs.
    @Test func pumpChangesItsSound() throws {
        let first = FakeSound(), second = FakeSound(.bluetooth)
        first.play([Int16](repeating: 8_192, count: PCM.samplesPerFrame))
        second.play([Int16](repeating: 16_384, count: PCM.samplesPerFrame))
        let pump = SoundPump(first, rate: 16_000, isMuted: false)
        let maker = try #require(FrameMaker(rate: 16_000))
        let voice = [Float](repeating: 0.25, count: 320)
        var heard = [Float](repeating: 9, count: 320)
        func round() {
            pump.capture(voice, count: 320)
            pump.step(maker)
            pump.render(into: &heard, count: 320)
        }
        for _ in 0..<4 { round() }
        #expect(heard[0] == EarGain.raised(8_192))
        let before = first.all
        pump.use(nil)
        for _ in 0..<4 { round() }
        #expect(heard[0] == 0 && first.all == before && second.all == 0, "nothing is sent, and silence")
        pump.use(second)
        for _ in 0..<4 { round() }
        #expect(heard[0] == EarGain.raised(16_384) && first.all == before && second.all == 4, "what was said in between is gone")
    }

    @Test func pumpCarriesBothDirections() throws {
        let sound = FakeSound()
        sound.play([Int16](repeating: 16_384, count: PCM.samplesPerFrame))
        let pump = SoundPump(sound, rate: 16_000, isMuted: false)
        let maker = try #require(FrameMaker(rate: 16_000))
        pump.step(maker)
        #expect(sound.all == 0 && pump.toPlay.count == 0)
        let voice = [Float](repeating: 0.25, count: 640)
        pump.capture(voice, count: 640)
        var heard = [Float](repeating: 9, count: 160)
        pump.render(into: &heard, count: 160)
        #expect(heard.allSatisfy { $0 == 0 }, "nothing was ready")
        pump.step(maker)
        #expect(sound.sent.count == 2 && pump.toPlay.count >= 160)
        pump.render(into: &heard, count: 160)
        #expect(heard.allSatisfy { $0 == EarGain.raised(16_384) })
        pump.setMuted(true)
        pump.capture(voice, count: 640)
        pump.step(maker)
        #expect(sound.sent.count == 2 && sound.all == 4, "muted frames count as time and are not sent")
        pump.stop()
        pump.capture(voice, count: 640)
        pump.step(maker)
        #expect(sound.all == 4)
        // Little is fetched ahead: 20 ms at most above what the hardware takes at once.
        #expect(pump.toPlay.count < 160 + PCM.samplesPerFrame * 2)
    }
}
