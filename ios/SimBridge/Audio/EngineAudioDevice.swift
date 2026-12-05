import AVFAudio
import SimBridgeProtocol

/// The microphone and the speaker of this iPhone, with the echo cancellation of the voice chat mode.
///
/// The audio session belongs to CallKit: it is configured when a call is answered or placed, and never activated here.
final class EngineAudioDevice: AudioDevice {
    var onRestartNeeded: () -> Void = {}
    var onRouteChanged: () -> Void = {}

    private let session = AVAudioSession.sharedInstance()
    private var unit: VoiceUnit?
    private var pump: SoundPump?
    private var isMuted = false
    private var isInterrupted = false
    private var observers: [any NSObjectProtocol] = []
    private var restart: Task<Void, Never>?
    private var gate = RestartGate()
    /// What is heard through a plug; the speaker hides it.
    private var plugged: SoundOutputs.Port?

    init() {
        observe(AVAudioSession.interruptionNotification) { device, note in
            guard let type = note[AVAudioSessionInterruptionTypeKey].flatMap(AVAudioSession.InterruptionType.init) else { return }
            device.interrupted(type == .began)
        }
        observe(AVAudioSession.routeChangeNotification) { device, note in
            device.routeChanged(note[AVAudioSessionRouteChangeReasonKey].flatMap(AVAudioSession.RouteChangeReason.init))
        }
        observe(AVAudioSession.mediaServicesWereResetNotification) { device, _ in
            device.stop()
            try? device.sessionActivated()
            device.restartSoon()
        }
    }

    private func observe(_ name: Notification.Name, _ body: @escaping @MainActor @Sendable (EngineAudioDevice, [String: UInt]) -> Void) {
        // The notifications come on any thread; only numbers are taken from them.
        observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: nil) { [weak self] note in
            let numbers = (note.userInfo ?? [:]).reduce(into: [String: UInt]()) { result, entry in
                if let key = entry.key as? String, let value = entry.value as? UInt { result[key] = value }
            }
            Task { @MainActor in if let self { body(self, numbers) } }
        })
    }

    // MARK: Session

    func prepareSession() throws {
        // Voice chat: echo cancellation, and the earpiece until the user wants the speaker.
        if session.category != .playAndRecord || session.mode != .voiceChat || session.categoryOptions != [.allowBluetoothHFP] {
            try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothHFP])
        }
        // Only wishes; the engine converts whatever the hardware does.
        try? session.setPreferredSampleRate(48_000)
        try? session.setPreferredIOBufferDuration(0.01)
    }

    func sessionActivated() throws {
        // The end of an interruption is not always told.
        if isInterrupted, unit != nil { restartSoon() }
        isInterrupted = false
        // Again: the system may have reset it, or another app's call came in between.
        try prepareSession()
    }

    func sessionDeactivated() {
        stop()
        // The next call begins where iOS wants it.
        try? session.setPreferredInput(nil)
        plugged = nil
    }

    var outputs: SoundOutputs {
        let outputs = session.currentRoute.outputs.map(Self.port)
        if let plug = outputs.first(where: SoundOutputs.isPlug) { plugged = plug }
        return SoundOutputs(inputs: (session.availableInputs ?? []).map(Self.port), outputs: outputs, plugged: plugged, hasEarpiece: ThisDevice.hasEarpiece)
    }

    private static func port(_ port: AVAudioSessionPortDescription) -> SoundOutputs.Port { .init(type: port.portType, uid: port.uid, name: port.portName) }

    func select(_ output: SoundOutput) throws {
        let inputs = session.availableInputs ?? []
        switch output.kind {
        case .speaker:
            try session.overrideOutputAudioPort(.speaker)
        case .iPhone:
            try session.setPreferredInput(inputs.first { $0.portType == .builtInMic })
            try session.overrideOutputAudioPort(.none)
        default:
            // The way out follows the way in. Headphones without a microphone are where the sound goes anyway.
            try session.setPreferredInput(inputs.first { SoundOutputs.accessory(Self.port($0))?.id == output.id })
            try session.overrideOutputAudioPort(.none)
        }
    }

    private func routeChanged(_ reason: AVAudioSession.RouteChangeReason?) {
        if reason == .oldDeviceUnavailable { plugged = nil }
        // The voice unit goes on by itself, at its own rate, whatever the new hardware has (8, 16 or 24 kHz over Bluetooth).
        gate.routeChanged(.now, isOurs: ![.newDeviceAvailable, .oldDeviceUnavailable, .override].contains(reason))
        #if DEBUG
        SoundLog.note("route \(reason.map { String($0.rawValue) } ?? "-"), out \(session.currentRoute.outputs.map(\.portType.rawValue)), hardware \(Int(session.sampleRate)) Hz")
        #endif
        onRouteChanged()
    }

    var microphone: MicrophoneAccess {
        switch AVAudioApplication.shared.recordPermission {
        case .granted: .allowed
        case .denied: .denied
        default: .notAsked
        }
    }

    func requestMicrophone() async -> MicrophoneAccess {
        // Not the async variant: the answer comes on any thread.
        await withCheckedContinuation { continuation in
            AVAudioApplication.requestRecordPermission { @Sendable allowed in continuation.resume(returning: allowed ? .allowed : .denied) }
        }
    }

    private func interrupted(_ began: Bool) {
        isInterrupted = began
        #if DEBUG
        SoundLog.note("interrupted \(began)")
        #endif
        if began {
            // CallKit deactivates the session too; nothing may be sent meanwhile.
            pump?.setMuted(true)
            unit?.stop()
        } else {
            restartSoon()
        }
    }

    /// Several notifications come together.
    private func restartSoon() {
        restart?.cancel()
        restart = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(100))
            guard !Task.isCancelled, let self, !isInterrupted else { return }
            onRestartNeeded()
        }
    }

    // MARK: Sound

    func setMuted(_ muted: Bool) {
        #if DEBUG
        if isMuted != muted { SoundLog.note("muted \(muted)") }
        #endif
        isMuted = muted
        if !isInterrupted { pump?.setMuted(muted) }
    }

    func start(_ sound: any CallSound, usesMicrophone: Bool) throws {
        stop()
        let pump = SoundPump(sound, rate: usesMicrophone ? Double(PCM.sampleRate) : nil, isMuted: isMuted) { [weak self] in
            Task { @MainActor in
                #if DEBUG
                SoundLog.note("the hardware stands still")
                #endif
                guard let self, self.gate.mayRestart(.now) else { return }
                self.restartSoon()
            }
        }
        let unit = try VoiceUnit(pump, usesMicrophone: usesMicrophone)
        try startPatiently(unit)
        pump.start()
        #if DEBUG
        let route = session.currentRoute
        SoundLog.note("""
        unit started, microphone \(usesMicrophone), hardware \(Int(session.sampleRate)) Hz, \
        in \(route.inputs.map(\.portType.rawValue)) out \(route.outputs.map(\.portType.rawValue)), io \(Int(session.ioBufferDuration * 1000)) ms, \
        latency in \(Int(session.inputLatency * 1000)) out \(Int(session.outputLatency * 1000)) ms, gain \(session.inputGain), volume \(session.outputVolume)
        """)
        #endif
        self.unit = unit
        self.pump = pump
    }

    /// The voice unit may refuse for a moment, for example while another app lets go of the microphone.
    private func startPatiently(_ unit: VoiceUnit) throws {
        for attempt in 1... {
            do {
                return try unit.start()
            } catch {
                #if DEBUG
                SoundLog.note("unit refused at \(error.step): \(error.status)")
                #endif
                unit.stop()
                if attempt == 4 { throw error }
                Thread.sleep(forTimeInterval: 0.05)
            }
        }
    }

    func replace(_ sound: (any CallSound)?) { pump?.use(sound) }

    func stop() {
        restart?.cancel()
        pump?.stop()
        pump = nil
        unit?.stop()
        unit = nil
    }
}
