import Foundation
import SimBridgeProtocol
import Synchronization
import Testing
@testable import SimBridge

/// A connection that carries nothing.
nonisolated final class FakeSound: CallSound {
    private struct State {
        var isEnded = false
        var stops = 0
        var frames: [(samples: [Int16], isMuted: Bool)] = []
        var next: [Int16] = [Int16](repeating: 0, count: PCM.samplesPerFrame)
        var wasStopped = false
        var waiting: [CheckedContinuation<Bool, Never>] = []
    }
    private let state = Mutex(State())
    let route: Transport

    init(_ route: Transport = .wifi) { self.route = route }

    var stops: Int { state.withLock { $0.stops } }
    var sent: [[Int16]] { state.withLock { $0.frames.filter { !$0.isMuted }.map(\.samples) } }
    var all: Int { state.withLock { $0.frames.count } }
    func play(_ samples: [Int16]) { state.withLock { $0.next = samples } }

    func send(_ samples: [Int16], isMuted: Bool) { state.withLock { $0.frames.append((samples, isMuted)) } }
    func playout() -> [Int16] { state.withLock { $0.next } }
    func ended() async -> Bool {
        await withCheckedContinuation { continuation in
            let ended = state.withLock { state -> Bool? in
                guard state.isEnded else {
                    state.waiting.append(continuation)
                    return nil
                }
                return state.wasStopped
            }
            if let ended { continuation.resume(returning: ended) }
        }
    }
    func stop() async {
        state.withLock { $0.stops += 1 }
        end()
    }
    /// The phone or the network ends it.
    func end(stopped: Bool = false) {
        let waiting = state.withLock { state in
            state.isEnded = true
            state.wasStopped = stopped
            defer { state.waiting = [] }
            return state.waiting
        }
        waiting.forEach { $0.resume(returning: stopped) }
    }
}

@MainActor
final class FakeAudioDevice: AudioDevice {
    var onRestartNeeded: () -> Void = {}
    var onRouteChanged: () -> Void = {}
    private(set) var running: FakeSound?
    private(set) var usesMicrophone = false
    private(set) var isMuted = false
    private(set) var starts = 0
    /// The hardware runs, with or without a connection.
    private(set) var isStarted = false
    private(set) var replaced = 0
    private(set) var events: [String] = []
    var isSpeaker: Bool { outputs.current == .speaker }
    private(set) var questions = 0
    var microphone = MicrophoneAccess.allowed
    var answer = MicrophoneAccess.allowed
    var startError: (any Error)?

    func prepareSession() throws { events.append("prepared") }
    func sessionActivated() throws { events.append("activated") }
    func sessionDeactivated() { events.append("deactivated") }
    func start(_ sound: any CallSound, usesMicrophone: Bool) throws {
        if let startError { throw startError }
        starts += 1
        isStarted = true
        running = sound as? FakeSound
        self.usesMicrophone = usesMicrophone
    }
    func replace(_ sound: (any CallSound)?) {
        guard isStarted else { return }
        if let sound = sound as? FakeSound, sound !== running { replaced += 1 }
        running = sound as? FakeSound
    }
    func stop() {
        isStarted = false
        running = nil
    }
    func setMuted(_ isMuted: Bool) { self.isMuted = isMuted }
    /// What is connected, and what the system plays with.
    var accessories: [SoundOutputs.Port] = []
    var isPlugged: SoundOutputs.Port?
    private var playing = SoundOutputs.Port(type: .builtInReceiver, uid: "r", name: "Receiver")
    static let speaker = SoundOutputs.Port(type: .builtInSpeaker, uid: "s", name: "Speaker")
    static let receiver = SoundOutputs.Port(type: .builtInReceiver, uid: "r", name: "Receiver")
    private(set) var selected: [SoundOutput] = []
    var outputs: SoundOutputs {
        SoundOutputs(inputs: [.init(type: .builtInMic, uid: "m", name: "Microphone")] + accessories, outputs: [playing], plugged: isPlugged)
    }
    func select(_ output: SoundOutput) throws {
        selected.append(output)
        switch output.kind {
        case .speaker: playing = Self.speaker
        case .iPhone: playing = Self.receiver
        default: playing = accessories.first { $0.uid == output.id } ?? playing
        }
    }
    /// Control Center, CallKit or the accessory itself.
    func play(with port: SoundOutputs.Port) {
        playing = port
        onRouteChanged()
    }
    func requestMicrophone() async -> MicrophoneAccess {
        questions += 1
        microphone = answer
        return answer
    }
    /// A headset is connected while the speaker was on.
    func route(speaker: Bool) {
        play(with: speaker ? Self.speaker : Self.receiver)
    }
}
