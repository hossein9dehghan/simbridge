#if DEBUG
import Foundation
import SimBridgeProtocol

/// Instead of the hardware, for the simulator: sends a tone, and knows whether sound comes back. Nothing is played or
/// recorded. Debug builds only.
final class ToneAudioDevice: AudioDevice {
    var onRestartNeeded: () -> Void = {}
    var onRouteChanged: () -> Void = {}
    private(set) var outputs = SoundOutputs(inputs: [], outputs: [.init(type: ThisDevice.hasEarpiece ? .builtInReceiver : .builtInSpeaker, uid: "", name: "")], plugged: nil, hasEarpiece: ThisDevice.hasEarpiece)
    var microphone: MicrophoneAccess { .allowed }
    private var runner: Runner?
    private var isMuted = false
    private static var lastHeard = 0

    /// Frames with sound that came back since the last start, for the test's eyes.
    static var heard: Int { current?.heard ?? lastHeard }
    private static weak var current: Runner?

    func prepareSession() throws {}
    func replace(_ sound: (any CallSound)?) { runner?.use(sound) }
    func sessionActivated() throws {}
    func sessionDeactivated() { stop() }
    func select(_ output: SoundOutput) throws {
        outputs = SoundOutputs(inputs: [], outputs: [.init(type: output == .speaker ? .builtInSpeaker : .builtInReceiver, uid: "", name: "")], plugged: nil, hasEarpiece: ThisDevice.hasEarpiece)
    }
    func requestMicrophone() async -> MicrophoneAccess { .allowed }
    func setMuted(_ isMuted: Bool) {
        self.isMuted = isMuted
        runner?.setMuted(isMuted)
    }

    func start(_ sound: any CallSound, usesMicrophone: Bool) throws {
        stop()
        let runner = Runner(sound, isMuted: isMuted)
        self.runner = runner
        Self.current = runner
        runner.start()
    }

    func stop() {
        Self.lastHeard = runner?.heard ?? Self.lastHeard
        runner?.stop()
        runner = nil
    }

    private nonisolated final class Runner: @unchecked Sendable {
        private var sound: (any CallSound)?
        private let lock = NSLock()
        private var isStopped = false
        private var isMuted: Bool
        private var count = 0

        init(_ sound: any CallSound, isMuted: Bool) {
            self.sound = sound
            self.isMuted = isMuted
        }

        var heard: Int { lock.withLock { count } }
        func setMuted(_ muted: Bool) { lock.withLock { isMuted = muted } }
        func use(_ new: (any CallSound)?) { lock.withLock { sound = new } }
        func stop() { lock.withLock { isStopped = true } }

        func start() {
            let tone = (0..<PCM.samplesPerFrame).map { Int16(8000 * sin(Double($0) * 2 * .pi * 800 / 16_000)) }
            Thread.detachNewThread { [self] in
                var due = Date()
                while !lock.withLock({ isStopped }) {
                    let sound = lock.withLock { self.sound }
                    sound?.send(tone, isMuted: lock.withLock { isMuted })
                    if let sound, sound.playout().contains(where: { abs(Int($0)) > 1000 }) { lock.withLock { count += 1 } }
                    due += 0.02
                    Thread.sleep(until: due)
                }
            }
        }
    }
}
#endif
