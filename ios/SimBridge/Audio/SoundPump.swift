import AVFAudio
import SimBridgeProtocol
import Synchronization

/// Turns what the microphone gives, at any rate, into 20 ms frames of 16 kHz PCM. Used on one thread.
nonisolated final class FrameMaker {
    private let converter: AVAudioConverter
    private let input: AVAudioPCMBuffer
    private let output: AVAudioPCMBuffer
    private var pending: [Int16] = []

    static let inputCapacity = 4096

    /// Nil for a rate that cannot be converted, such as 0 while the hardware is away.
    init?(rate: Double) {
        guard rate >= 8000, let source = AVAudioFormat(standardFormatWithSampleRate: rate, channels: 1),
              let target = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: Double(PCM.sampleRate), channels: 1, interleaved: true),
              let converter = AVAudioConverter(from: source, to: target),
              let input = AVAudioPCMBuffer(pcmFormat: source, frameCapacity: AVAudioFrameCount(Self.inputCapacity)),
              let output = AVAudioPCMBuffer(pcmFormat: target, frameCapacity: AVAudioFrameCount(Double(Self.inputCapacity) * 16_000 / rate) + 64)
        else { return nil }
        // Small steps: no samples may be kept back.
        converter.primeMethod = .none
        self.converter = converter
        self.input = input
        self.output = output
    }

    /// The frames that are complete with these samples.
    func add(from ring: SampleRing) -> [[Int16]] {
        var frames: [[Int16]] = []
        while let channel = input.floatChannelData?[0] {
            let count = ring.read(into: channel, count: Self.inputCapacity)
            guard count > 0 else { break }
            input.frameLength = AVAudioFrameCount(count)
            convert()
        }
        while pending.count >= PCM.samplesPerFrame {
            frames.append(Array(pending.prefix(PCM.samplesPerFrame)))
            pending.removeFirst(PCM.samplesPerFrame)
        }
        return frames
    }

    private func convert() {
        // The block runs inside `convert` on this thread.
        nonisolated(unsafe) var isGiven = false
        nonisolated(unsafe) let input = input
        output.frameLength = 0
        var error: NSError?
        converter.convert(to: output, error: &error) { _, status in
            if isGiven {
                status.pointee = .noDataNow
                return nil
            }
            isGiven = true
            status.pointee = .haveData
            return input
        }
        guard error == nil, let samples = output.int16ChannelData?[0] else { return }
        pending.append(contentsOf: UnsafeBufferPointer(start: samples, count: Int(output.frameLength)))
    }
}

/// Makes the voice as loud as the phone line needs it. Speech from the voice unit peaks at about -14 dBFS (measured in calls on
/// 2026-11-24) and was faint at the other end; close to the microphone it reaches full scale, and 8 dB more made it crackle there
/// (2026-11-25). So the gain gives way at once to what is loud, comes back slowly, and only its first moment is bent.
nonisolated struct VoiceGain {
    static let most: Float = 2.5 // 8 dB
    /// Where loud speech is brought to: -6 dBFS.
    private static let target: Float = 0.5
    /// About 4 dB in a second.
    private static let rise: Float = 1.01
    /// Samples in which it gives way.
    private static let ramp = 40
    /// Up to here nothing but the gain happens.
    private static let knee: Float = 0.6

    private(set) var gain = most

    mutating func raised(_ frame: [Int16]) -> [Int16] {
        let peak = frame.reduce(Float(0)) { max($0, abs(Float($1))) } / 32_768
        let wanted = min(Self.most, peak > 0 ? Self.target / peak : Self.most)
        let from = gain
        gain = wanted < from ? wanted : min(wanted, from * Self.rise)
        let to = gain
        return frame.enumerated().map { index, sample in
            let loud = Float(sample) / 32_768 * (index < Self.ramp ? from + (to - from) * Float(index) / Float(Self.ramp) : to)
            let size = abs(loud)
            guard size > Self.knee else { return Int16(loud * 32_767) }
            let bent = Self.knee + (1 - Self.knee) * tanh((size - Self.knee) / (1 - Self.knee))
            return Int16((loud < 0 ? -bent : bent) * 32_767)
        }
    }
}

/// The other party's voice comes with its peaks at about -6 dBFS and was faint in the earpiece (2026-11-25): 4 dB more. What is loud is bent
/// for it, never cut; the echo cancellation hears it as it is played.
nonisolated enum EarGain {
    private static let gain: Float = 1.6
    private static let knee: Float = 0.6

    static func raised(_ sample: Int16) -> Float {
        let loud = Float(sample) / 32_768 * gain
        let size = abs(loud)
        guard size > knee else { return loud }
        let bent = knee + (1 - knee) * tanh((size - knee) / (1 - knee))
        return loud < 0 ? -bent : bent
    }
}

/// Between the sound hardware's thread and the call: its own thread converts, sends and fetches what comes next.
/// The hardware's thread only copies samples and signals.
nonisolated final class SoundPump: @unchecked Sendable {
    /// Samples of the microphone at its own rate; nil when it is not used.
    let captured: SampleRing?
    /// Samples for the speaker at 16 kHz.
    let toPlay = SampleRing(capacity: PCM.sampleRate)

    private let sound: Mutex<(any CallSound)?>
    /// Own thread.
    private var voice = VoiceGain()
    private let rate: Double
    private let wake = DispatchSemaphore(value: 0)
    private let isStopped = Atomic<Bool>(false)
    private let isMuted: Atomic<Bool>
    /// What the hardware asks for at once, so that two fetches never are too few.
    private let request = Atomic<Int>(0)

    /// Samples the hardware gave or took.
    private let microphoneRan = Atomic<Int>(0)
    private let speakerRan = Atomic<Int>(0)
    private var watch = (microphone: 0, speaker: 0, microphoneSince: ContinuousClock.now, speakerSince: ContinuousClock.now)
    private let onStall: @Sendable () -> Void

    /// - Parameters:
    ///   - rate: Of the microphone; nil without one.
    ///   - onStall: The microphone or the speaker has stood still for ``stallTime``; again after each more of it.
    init(_ sound: any CallSound, rate: Double?, isMuted: Bool, onStall: @escaping @Sendable () -> Void = {}) {
        self.onStall = onStall
        self.sound = Mutex(sound)
        self.rate = rate ?? 0
        self.isMuted = Atomic(isMuted)
        captured = rate.map { SampleRing(capacity: Int($0)) }
    }

    func start() {
        let thread = Thread { [self] in run() }
        thread.name = "dev.simbridge.sound"
        thread.qualityOfService = .userInteractive
        thread.start()
    }

    func stop() {
        isStopped.store(true, ordering: .releasing)
        wake.signal()
    }

    func setMuted(_ muted: Bool) { isMuted.store(muted, ordering: .releasing) }

    /// From now on this one. Never taken on the hardware's thread.
    func use(_ new: (any CallSound)?) { sound.withLock { $0 = new } }

    // MARK: The hardware's thread

    func capture(_ samples: UnsafePointer<Float>, count: Int) {
        captured?.write(samples, count: count)
        microphoneRan.wrappingAdd(count, ordering: .relaxed)
        wake.signal()
    }

    /// Fills `destination`; silence where nothing is ready.
    func render(into destination: UnsafeMutablePointer<Float>, count: Int) {
        speakerRan.wrappingAdd(count, ordering: .relaxed)
        if request.load(ordering: .relaxed) < count { request.store(count, ordering: .relaxed) }
        let ready = toPlay.read(into: destination, count: count)
        for index in ready..<max(ready, count) { destination[index] = 0 }
        wake.signal()
    }

    // MARK: Own thread

    #if DEBUG
    private var meter = (since: ContinuousClock.now, frames: 0, muted: 0, loudest: 0, played: 0)

    private func measure() {
        let now = ContinuousClock.now
        guard now - meter.since >= .seconds(5) else { return }
        SoundLog.note("5 s: microphone frames \(meter.frames) muted \(meter.muted) peak \(meter.loudest), speaker frames \(meter.played), connected \(sound.withLock { $0 != nil })")
        meter = (now, 0, 0, 0, 0)
    }
    #endif

    private func run() {
        let maker = captured == nil ? nil : FrameMaker(rate: rate)
        while !isStopped.load(ordering: .acquiring) {
            step(maker)
            checkStall(now: .now)
            #if DEBUG
            measure()
            #endif
            _ = wake.wait(timeout: .now() + .milliseconds(100))
        }
    }

    static let stallTime: Duration = .seconds(2)

    /// Public for tests. An engine can look as if it ran and give nothing, and nothing says so.
    func checkStall(now: ContinuousClock.Instant) {
        let microphone = microphoneRan.load(ordering: .relaxed), speaker = speakerRan.load(ordering: .relaxed)
        if captured == nil || microphone != watch.microphone { (watch.microphone, watch.microphoneSince) = (microphone, now) }
        if speaker != watch.speaker { (watch.speaker, watch.speakerSince) = (speaker, now) }
        guard now - watch.microphoneSince >= Self.stallTime || now - watch.speakerSince >= Self.stallTime else { return }
        (watch.microphoneSince, watch.speakerSince) = (now, now)
        onStall()
    }

    /// Public for tests.
    func step(_ maker: FrameMaker?) {
        let sound = sound.withLock { $0 }
        if let captured, let maker {
            for frame in maker.add(from: captured) {
                guard !isStopped.load(ordering: .acquiring) else { return }
                #if DEBUG
                meter.frames += 1
                if isMuted.load(ordering: .relaxed) { meter.muted += 1 }
                meter.loudest = max(meter.loudest, frame.reduce(0) { max($0, abs(Int($1))) })
                #endif
                sound?.send(voice.raised(frame), isMuted: isMuted.load(ordering: .acquiring))
            }
        }
        // Nothing before the speaker runs, and then only as much as it takes at once, and one frame.
        let asked = request.load(ordering: .relaxed)
        guard asked > 0 else { return }
        while toPlay.count < asked + PCM.samplesPerFrame / 2 {
            #if DEBUG
            meter.played += 1
            #endif
            let samples = (sound?.playout() ?? PCMConcealer.silence).map(EarGain.raised)
            guard samples.withUnsafeBufferPointer({ toPlay.write($0.baseAddress!, count: $0.count) }) == samples.count else { return }
        }
    }
}
