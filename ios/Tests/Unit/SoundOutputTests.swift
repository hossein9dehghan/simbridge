import AVFAudio
import Foundation
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct SoundOutputTests {
    private typealias Port = SoundOutputs.Port
    private let microphone = Port(type: .builtInMic, uid: "mic", name: "iPhone Microphone")
    private let receiver = Port(type: .builtInReceiver, uid: "r", name: "Receiver")
    private let speaker = Port(type: .builtInSpeaker, uid: "s", name: "Speaker")
    private let airPods = Port(type: .bluetoothHFP, uid: "04:52:C7:00:00:01-tsco", name: "AirPods Pro")
    private let car = Port(type: .carAudio, uid: "car", name: "CarPlay")
    private let headphones = Port(type: .headphones, uid: "Wired Headphones", name: "Headphones")
    private let headset = Port(type: .headsetMic, uid: "Wired Microphone", name: "Headset Microphone")

    private func kinds(_ outputs: SoundOutputs) -> [SoundOutput.Kind] { outputs.all.map(\.kind) }

    // MARK: What is there

    @Test func aloneItIsASwitch() {
        let outputs = SoundOutputs(inputs: [microphone], outputs: [receiver], plugged: nil)
        #expect(!outputs.hasAccessory && kinds(outputs) == [.iPhone, .speaker] && outputs.current == .iPhone)
        #expect(SoundOutputs(inputs: [microphone], outputs: [speaker], plugged: nil).current == .speaker)
        #expect(SoundOutputs.none.current == nil && !SoundOutputs.none.hasAccessory)
    }

    @Test func everyAccessoryIsInTheMenuOnce() {
        let outputs = SoundOutputs(inputs: [microphone, airPods, car], outputs: [airPods], plugged: nil)
        #expect(kinds(outputs) == [.iPhone, .speaker, .bluetooth, .car] && outputs.hasAccessory)
        #expect(outputs.current?.name == "AirPods Pro" && outputs.current == outputs.all[2], "the mark in the menu is on it")
        let other = Port(type: .bluetoothHFP, uid: "11:22:33:00:00:02-tsco", name: "AirPods Pro")
        #expect(SoundOutputs(inputs: [airPods, other], outputs: [receiver], plugged: nil).all.count == 4, "two with the same name are two")
        // The way out has another id than the way in.
        let playing = Port(type: .bluetoothA2DP, uid: "04:52:C7:00:00:01-tacl", name: "AirPods Pro")
        let both = SoundOutputs(inputs: [microphone, airPods], outputs: [playing], plugged: nil)
        #expect(both.all.count == 3 && both.current == both.all[2])
    }

    @Test func whatIsPluggedInTakesThePlaceOfTheEarpiece() {
        let wired = SoundOutputs(inputs: [microphone, headset], outputs: [headphones], plugged: headphones)
        #expect(kinds(wired) == [.speaker, .wired] && wired.current?.kind == .wired)
        // The speaker is on: only what was seen before tells of the headphones.
        let loud = SoundOutputs(inputs: [microphone], outputs: [speaker], plugged: headphones)
        #expect(kinds(loud) == [.speaker, .wired] && loud.current == .speaker && loud.hasAccessory)
        let usb = Port(type: .usbAudio, uid: "usb,input", name: "USB"), out = Port(type: .usbAudio, uid: "usb,output", name: "USB")
        #expect(kinds(SoundOutputs(inputs: [microphone, usb], outputs: [out], plugged: nil)) == [.speaker, .usb])
    }

    @Test func onlyTheEarpieceIsAtTheEar() {
        func call(_ outputs: SoundOutputs, _ audio: CallAudioState = .active(isHeard: true), phase: ActiveCall.Phase = .connected, onPhone: Bool = false) -> Bool {
            ActiveCall(number: "1", phase: phase, audio: audio, outputs: outputs, isOnPhone: onPhone).isAtEar
        }
        let ear = SoundOutputs(inputs: [microphone], outputs: [receiver], plugged: nil)
        #expect(call(ear))
        #expect(!call(ear, .connecting) && !call(ear, phase: .held) && !call(ear, onPhone: true))
        for port in [speaker, airPods, car, headphones] { #expect(!call(SoundOutputs(inputs: [], outputs: [port], plugged: nil))) }
    }

    // MARK: In a call

    private func talking() async -> (World, AppModel, FakeSound) {
        let world = World(), sound = FakeSound(.wifi)
        world.link.openSound = { _ in sound }
        world.controller.launch()
        world.calls.isForeground = true
        world.connect()
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        world.system.answer(world.system.ids[0])
        world.link.call(2, .active)
        world.system.delegate?.audioActivated()
        await eventually("sound") { world.audio.state == .active(isHeard: true) }
        return (world, world.model(), sound)
    }

    @Test func theMenuSetsTheWayAndFollowsIt() async {
        let (world, model, sound) = await talking()
        #expect(model.activeCall?.outputs.hasAccessory == false)
        // An accessory comes and takes the call by itself.
        world.device.accessories = [airPods, car]
        world.device.play(with: airPods)
        #expect(model.activeCall?.outputs.current?.kind == .bluetooth && model.activeCall?.isAtEar == false)
        model.select(.speaker)
        #expect(model.activeCall?.isSpeaker == true && world.device.selected == [.speaker])
        model.select(.iPhone)
        #expect(model.activeCall?.outputs.current == .iPhone && model.activeCall?.isAtEar == true)
        let inCar = model.activeCall?.outputs.all.last
        #expect(inCar?.kind == .car)
        if let inCar { model.select(inCar) }
        #expect(model.activeCall?.outputs.current == inCar)
        // Control Center, CallKit, or the headset goes out of reach.
        world.device.play(with: speaker)
        #expect(model.activeCall?.isSpeaker == true)
        world.device.accessories = []
        world.device.play(with: receiver)
        #expect(model.activeCall?.outputs.hasAccessory == false && model.activeCall?.outputs.current == .iPhone)
        #expect(world.device.starts == 1 && world.device.running === sound, "the sound goes on through all of it")
        world.system.delegate?.audioDeactivated()
        model.select(.speaker)
        #expect(world.device.selected.last != .speaker && world.audio.outputs == .none, "not without the session")
    }

    // MARK: Standing still

    @Test func aUnitThatNeverRunsIsNotStartedOverAndOver() {
        var gate = RestartGate()
        let start = ContinuousClock.now
        var restarts: [Int] = []
        // It says so every two seconds, for five minutes.
        for second in stride(from: 2, through: 300, by: 2) where gate.mayRestart(start + .seconds(second)) { restarts.append(second) }
        #expect(restarts.count < 14, "\(restarts)")
        #expect(restarts.prefix(4) == [2, 4, 8, 16])
        #expect(zip(restarts, restarts.dropFirst()).allSatisfy { $1 - $0 >= 2 })
    }

    @Test func ourOwnStartDoesNotOpenTheGateAgain() {
        var gate = RestartGate()
        let start = ContinuousClock.now
        var restarts = 0
        // Every start moves the route, which makes the unit stand still.
        for second in stride(from: 2, through: 300, by: 2) where gate.mayRestart(start + .seconds(second)) {
            restarts += 1
            gate.routeChanged(start + .seconds(second), isOurs: true)
        }
        #expect(restarts < 14)
    }

    @Test func anotherAccessoryGetsAMomentAndThenAFreshStart() {
        var gate = RestartGate()
        let start = ContinuousClock.now
        for second in [2, 4, 8, 16] { _ = gate.mayRestart(start + .seconds(second)) }
        gate.routeChanged(start + .seconds(17), isOurs: false)
        let answers = [18, 20, 200, 202].map { gate.mayRestart(start + .seconds($0)) }
        #expect(answers[0] == false, "Bluetooth opens its voice link")
        #expect(answers[1])
        // It ran for long: the next time counts from the beginning.
        #expect(answers[2] && answers[3])
    }

    /// Bluetooth gives and takes sound in other pieces, and at first in none. The voice unit's own side stays at 16 kHz.
    @Test(arguments: [8_000, 16_000, 24_000, 48_000]) func theSoundGoesOnWithAnyHardware(rate: Int) {
        let sound = FakeSound()
        sound.play([Int16](repeating: 1000, count: PCM.samplesPerFrame))
        let pump = SoundPump(sound, rate: Double(PCM.sampleRate), isMuted: false), maker = FrameMaker(rate: Double(PCM.sampleRate))
        // 10 ms at the hardware's rate, or what Bluetooth has of it: 7.5 ms.
        let pieces = [PCM.sampleRate / 100, PCM.sampleRate * 3 / 400, rate <= 24_000 ? 128 : 93]
        var captured = [Float](repeating: 0.1, count: 4096), played = [Float](repeating: 0, count: 4096)
        var given = 0, silent = 0
        for step in 0..<600 {
            // The route changes twice: nothing for a while, then another size.
            if (200..<230).contains(step) || (400..<430).contains(step) {
                pump.step(maker)
                continue
            }
            let count = pieces[step / 201]
            pump.capture(&captured, count: count)
            pump.render(into: &played, count: count)
            given += count
            // The very first fetch comes before anything could be ready.
            if step > 0, played[0] == 0 { silent += 1 }
            pump.step(maker)
        }
        #expect(abs(sound.all - given / PCM.samplesPerFrame) <= 1, "no sound of the microphone is lost or made up")
        #expect(silent <= 3, "\(silent)")
    }
}
