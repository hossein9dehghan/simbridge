import Foundation
import SimBridgeLink

/// The sound of one call. `AudioChannel` is the real one; tests use a fake. The three sound functions never wait and are
/// called on the sound thread.
nonisolated protocol CallSound: AnyObject, Sendable {
    /// 20 ms of the microphone. While muted too: the time counts.
    func send(_ samples: [Int16], isMuted: Bool)
    /// The next 20 ms of the other side.
    func playout() -> [Int16]
    /// Where it goes now. It may move by itself, without an end.
    var route: Transport { get }
    /// Returns when it is over, whoever ended it. True when the phone stopped it: it must not be opened again by itself.
    @discardableResult
    func ended() async -> Bool
    func stop() async
}

nonisolated extension AudioChannel: CallSound {
    var route: Transport { transport == .tcp ? .wifi : .bluetooth }
}

/// The microphone and the speaker of this iPhone. `EngineAudioDevice` is the real one.
protocol AudioDevice: AnyObject {
    /// The hardware changed in a way that needs a new start, or an interruption is over.
    var onRestartNeeded: () -> Void { get set }
    /// The sound goes somewhere else now.
    var onRouteChanged: () -> Void { get set }
    /// A call is answered or placed: what the session will be is set, and CallKit activates it later. Before that CallKit may
    /// activate a session that cannot record, above all on a locked iPhone.
    func prepareSession() throws
    /// CallKit activated the audio session.
    func sessionActivated() throws
    func sessionDeactivated()
    /// Runs until `stop`. Starting again replaces what runs.
    func start(_ sound: any CallSound, usesMicrophone: Bool) throws
    /// Goes on with another connection, or without one for a moment: silence, and nothing is sent.
    func replace(_ sound: (any CallSound)?)
    func stop()
    /// Frames are not sent from the moment this returns.
    func setMuted(_ isMuted: Bool)
    /// Where the call can be heard, and where it is.
    var outputs: SoundOutputs { get }
    func select(_ output: SoundOutput) throws
    var microphone: MicrophoneAccess { get }
    func requestMicrophone() async -> MicrophoneAccess
}

nonisolated enum MicrophoneAccess: Sendable, Equatable { case notAsked, allowed, denied }

/// What the call screen says about the sound of this iPhone.
nonisolated enum CallAudioState: Sendable, Hashable {
    /// Why there is none. The Android phone is then the place to speak and listen.
    enum Problem: Sendable, Hashable {
        /// The phone did not agree over Bluetooth, or that broke again and again.
        case bluetooth
        /// No connection to the phone at all.
        case noConnection
        /// The same over Wi-Fi.
        case refused
        /// This iPhone could not start its sound.
        case device
    }

    /// No call that is on this iPhone.
    case none
    case connecting
    /// `isHeard`: the microphone is allowed, so the other side hears something.
    case active(isHeard: Bool)
    case unavailable(Problem)
}

/// Opens the sound of the call that is on this iPhone, joins it with the microphone and the speaker, and ends it with the
/// call. Never records, stores or logs sound.
///
/// Two things must come together, in any order: the connection to the phone, and the audio session, which only CallKit
/// activates.
final class CallAudio {
    struct Timing: Sendable {
        /// How long the connection is tried before the screen says that there is no sound.
        var giveUp: Duration = .seconds(15)
        /// Between two attempts that failed.
        var retry: Duration = .seconds(1)
        /// Between two attempts after giving up.
        var slowRetry: Duration = .seconds(10)
        /// Sound that broke after at least this long is opened again at once.
        var steady: Duration = .seconds(1)
    }

    /// The call whose sound belongs here.
    struct Wanted: Equatable {
        var id: UUID
        var callID: String
        /// False: dialing, as far as the phone knows.
        var isAnswered: Bool
        /// The phone holds it: no sound flows, and none can be opened.
        var isHeld = false
        var isMuted: Bool
        var isSilent: Bool { isMuted || isHeld }
    }

    private let link: any LinkService
    private let device: any AudioDevice
    private let timing: Timing

    private(set) var state = CallAudioState.none {
        didSet {
            guard oldValue != state else { return }
            #if DEBUG
            SoundLog.note("state \(state)")
            #endif
            onChange()
        }
    }
    /// As the system says: also what was chosen in Control Center, in CallKit, or by the accessory itself.
    private(set) var outputs = SoundOutputs.none { didSet { if oldValue != outputs { onChange() } } }
    var isSpeaker: Bool { outputs.current == .speaker }
    private(set) var microphone = MicrophoneAccess.notAsked { didSet { if oldValue != microphone { onChange() } } }
    var onChange: () -> Void = {}
    /// The sound hardware runs, so iOS keeps the app running in the background.
    private(set) var isRunning = false
    /// Where the sound goes while it does.
    var route: Transport? { isRunning ? sound?.route : nil }
    /// The same, how good it is, and why it is there.
    private(set) var way: SoundWay? { didSet { if oldValue != way { onChange() } } }
    /// The last time without a connection in a call that had one.
    private(set) var lastGap: Duration?

    var isForeground = false {
        didSet {
            guard oldValue != isForeground, isForeground else { return }
            askForMicrophone()
            tryNow()
        }
    }

    private var wanted: Wanted?
    /// A call is being answered or placed: the Wi-Fi connection and the microphone are prepared.
    private var isPreparing = false
    private var transport: Transport?
    private var isSessionActive = false
    private var sound: (any CallSound)?
    private var brokeAt: ContinuousClock.Instant?
    private var isMicrophoneUsed = false
    private var deviceFailed = false
    private var opening: Task<Void, Never>?
    private var isConnectingNow = false
    private var gaveUp: CallAudioState.Problem?
    private var isAsking = false
    private var keepsWifi = false
    private var linkTask: Task<Void, Never>?

    init(link: any LinkService, device: any AudioDevice, timing: Timing = Timing()) {
        self.link = link
        self.device = device
        self.timing = timing
        microphone = device.microphone
        device.onRestartNeeded = { [weak self] in self?.restart() }
        device.onRouteChanged = { [weak self] in self?.routeChanged() }
    }

    // MARK: - What happens

    /// The call that is here now, if any.
    func update(_ new: Wanted?, isPreparing: Bool) {
        self.isPreparing = isPreparing
        let old = wanted
        wanted = new
        if new?.callID != old?.callID {
            // From one call to the other the hardware goes on, silent.
            if new != nil, old != nil { leaveSound() } else { end() }
            if new != nil { begin() }
        } else if let new, let old, (new.isAnswered && !old.isAnswered) || (old.isHeld && !new.isHeld) {
            tryNow()
        }
        if let new { device.setMuted(new.isSilent) }
        if new != nil || isPreparing { askForMicrophone() }
        refresh()
    }

    func linkChanged(_ new: Transport?) {
        guard new != transport else { return }
        transport = new
        if new != nil { tryNow() }
        refresh()
    }

    /// Where the link carries the sound.
    func wayChanged(_ new: SoundWay?) { way = new }

    /// A call is being answered or placed, and CallKit will activate the session next.
    func prepareSession() { try? device.prepareSession() }

    /// CallKit gave the audio session to this app.
    func sessionActivated() {
        isSessionActive = true
        deviceFailed = false
        do { try device.sessionActivated() } catch { deviceFailed = true }
        #if DEBUG
        SoundLog.note("session active, failed \(deviceFailed), microphone \(microphone), sound \(sound != nil)")
        #endif
        outputs = device.outputs
        refresh()
    }

    func sessionDeactivated() {
        isSessionActive = false
        #if DEBUG
        SoundLog.note("session inactive")
        #endif
        stopDevice()
        device.sessionDeactivated()
        outputs = .none
        refresh()
    }

    /// The app ends: at once, without waiting for anything.
    func terminate() {
        wanted = nil
        isPreparing = false
        end()
        refresh()
    }

    func select(_ output: SoundOutput) {
        guard isSessionActive else { return }
        try? device.select(output)
        // The rest comes with the system's news: an accessory takes a moment.
        outputs = device.outputs
    }

    func setSpeaker(_ isOn: Bool) { select(isOn ? .speaker : .iPhone) }

    // MARK: - The connection

    private func begin() {
        gaveUp = nil
        deviceFailed = false
        opening = Task { [weak self, timing] in
            var deadline = ContinuousClock.now + timing.giveUp
            while !Task.isCancelled {
                guard let self, let callID = wanted?.callID else { return }
                if wanted?.isHeld == true {
                    // Opened as soon as it goes on.
                    deadline = ContinuousClock.now + timing.giveUp
                    try? await Task.sleep(for: timing.retry)
                    continue
                }
                var problem = CallAudioState.Problem.noConnection
                if let transport {
                    isConnectingNow = true
                    let opened = try? await link.openAudio(callID: callID)
                    // A cancelled attempt may return after the next one began.
                    if !Task.isCancelled { isConnectingNow = false }
                    if let opened {
                        guard !Task.isCancelled else { return await opened.stop() }
                        let openedAt = ContinuousClock.now
                        if let brokeAt {
                            lastGap = openedAt - brokeAt
                            #if DEBUG
                            SoundLog.gap(openedAt - brokeAt)
                            #endif
                        }
                        brokeAt = nil
                        sound = opened
                        gaveUp = nil
                        refresh()
                        let wasStopped = await opened.ended()
                        SoundNumbers.shared.note(opened)
                        #if DEBUG
                        SoundLog.write(opened)
                        #endif
                        if sound === opened {
                            sound = nil
                            brokeAt = wasStopped ? nil : .now
                            // The hardware goes on for a while: starting it again takes longer than another connection.
                            device.replace(nil)
                        }
                        guard !Task.isCancelled else { return }
                        if wasStopped {
                            // The end of the call is on its way, or another iPhone took the sound.
                            gaveUp = opened.route == .bluetooth ? .bluetooth : .refused
                            refresh()
                            return
                        }
                        deadline = ContinuousClock.now + timing.giveUp
                        if ContinuousClock.now - openedAt >= timing.steady {
                            refresh()
                            continue
                        }
                    }
                    problem = transport == .bluetooth ? .bluetooth : .refused
                }
                guard !Task.isCancelled else { return }
                if ContinuousClock.now >= deadline { gaveUp = problem }
                refresh()
                try? await Task.sleep(for: gaveUp == nil ? timing.retry : timing.slowRetry)
            }
        }
    }

    /// Something changed that can make it work.
    private func tryNow() {
        guard wanted != nil, sound == nil, !isConnectingNow else { return }
        opening?.cancel()
        begin()
        refresh()
    }

    private func end() {
        opening?.cancel()
        opening = nil
        stopDevice()
        leaveSound()
    }

    /// Nothing of that call is heard any more, and nothing is sent to it.
    private func leaveSound() {
        opening?.cancel()
        isConnectingNow = false
        gaveUp = nil
        brokeAt = nil
        guard let sound else { return }
        device.replace(nil)
        self.sound = nil
        Task { await sound.stop() }
    }

    // MARK: - Microphone and speaker

    private func refresh() {
        // Wi-Fi is kept in the background for a call, but not once there is no hope: Bluetooth then does the rest.
        keepWifi((wanted != nil && gaveUp == nil) || (wanted == nil && isPreparing))
        if gaveUp != nil, sound == nil { stopDevice() }
        startDevice()
        state = currentState
    }

    private var currentState: CallAudioState {
        guard wanted != nil else { return .none }
        if deviceFailed { return .unavailable(.device) }
        if isRunning, sound != nil { return .active(isHeard: isMicrophoneUsed) }
        if let gaveUp, sound == nil { return .unavailable(gaveUp) }
        return .connecting
    }

    private func startDevice() {
        guard let sound, isSessionActive, let wanted, !deviceFailed else { return }
        let usesMicrophone = microphone == .allowed
        device.setMuted(wanted.isSilent)
        guard !isRunning || usesMicrophone != isMicrophoneUsed else { return device.replace(sound) }
        do {
            try device.start(sound, usesMicrophone: usesMicrophone)
            isRunning = true
            isMicrophoneUsed = usesMicrophone
            outputs = device.outputs
        } catch {
            #if DEBUG
            SoundLog.note("device failed: \((error as NSError).domain) \((error as NSError).code)")
            #endif
            stopDevice()
            deviceFailed = true
        }
    }

    private func stopDevice() {
        device.stop()
        isRunning = false
        isMicrophoneUsed = false
    }

    /// Another device, the end of an interruption, or a restart of the system's sound.
    private func restart() {
        guard isSessionActive, wanted != nil else { return }
        stopDevice()
        deviceFailed = false
        refresh()
    }

    private func routeChanged() {
        guard isSessionActive else { return }
        outputs = device.outputs
    }

    /// At the first call that is answered or placed here. iOS shows the question only while the app is open.
    private func askForMicrophone() {
        microphone = device.microphone
        guard microphone == .notAsked, isForeground, !isAsking, wanted != nil || isPreparing else { return }
        isAsking = true
        Task {
            microphone = await device.requestMicrophone()
            isAsking = false
            refresh()
        }
    }

    private func keepWifi(_ keeps: Bool) {
        guard keeps != keepsWifi else { return }
        keepsWifi = keeps
        // In order.
        linkTask = Task { [linkTask, link] in
            await linkTask?.value
            await link.setCallActive(keeps)
        }
    }
}
