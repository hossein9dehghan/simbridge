import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// The Wi-Fi hotspot of the Android phone and the same over Bluetooth, switched from here, and what it says of its VPN (sharing.md). Name and password stay in memory, are not logged, and go with
/// the pairing.
@Observable
final class InternetSharing {
    struct Timing: Sendable {
        /// OFF that cannot be done leaves the state ON.
        var off: Duration = .seconds(15)
        /// STARTING is followed by ON or FAILED within 30 s.
        var start: Duration = .seconds(35)
        /// While the phone would take sharing over Bluetooth back: it wants to hear from this iPhone.
        var proof: Duration = .seconds(6)
    }

    /// What the phone said last, without what is not shown.
    struct State: Equatable, Sendable {
        enum Phase: Equatable, Sendable {
            case off, starting, on, stopping, failed, unsupported, needsServer

            /// Nil: one that this version does not know.
            init?(_ state: SBSharingState.State) {
                switch state {
                case .off: self = .off
                case .starting: self = .starting
                case .on: self = .on
                case .stopping: self = .stopping
                case .failed: self = .failed
                case .unsupported: self = .unsupported
                case .needsServer: self = .needsServer
                default: return nil
                }
            }

            var isOn: Bool { self == .on || self == .starting }
            var isBusy: Bool { self == .starting || self == .stopping }
        }

        enum Failure: Equatable, Sendable {
            case notAllowed, carrier, wifi, bluetooth, timeout, undone, other

            init(_ failure: SBSharingState.Failure) {
                self = switch failure {
                case .notAllowed: .notAllowed
                case .carrier: .carrier
                case .wifi: .wifi
                case .bluetooth: .bluetooth
                case .timeout: .timeout
                case .undone: .undone
                default: .other
                }
            }
        }

        /// The same over Bluetooth.
        struct Bluetooth: Equatable, Sendable {
            var phase: Phase
            var failure: Failure?
            var devices: Int?
            var endsIn: Duration?
            /// The phone takes it back then, unless it hears from here.
            var undoIn: Duration?
            /// Of the phone, as it is in the list of Bluetooth devices.
            var name = ""

            init?(_ message: SBBluetoothSharing) {
                guard let phase = Phase(message.state) else { return nil }
                self.phase = phase
                failure = phase == .failed ? Failure(message.failure) : nil
                devices = message.clientsKnown ? Int(message.clients) : nil
                endsIn = message.endsInS > 0 ? .seconds(message.endsInS) : nil
                undoIn = message.undoInS > 0 ? .seconds(message.undoInS) : nil
                name = String(message.name.prefix(64))
            }
        }

        /// The VPN of the phone, for the devices that share its internet.
        struct VPN: Equatable, Sendable {
            enum Phase: Equatable, Sendable { case notAllowed, notShared, noVPN, on, failed }

            var phase: Phase
            /// For automatic configuration. Nil: nothing is shared there.
            var address: String?

            init?(_ message: SBVpnSharing) {
                switch message.state {
                case .notAllowed: phase = .notAllowed
                case .notShared: phase = .notShared
                case .noVpn: phase = .noVPN
                case .on: phase = .on
                case .failed: phase = .failed
                default: return nil
                }
                address = Self.address(message.pacURL)
            }

            /// What the user would copy into the settings of this iPhone: nothing but the file of a numbered host in a network at home.
            private static func address(_ text: String) -> String? {
                guard text.count <= 64, text.wholeMatch(of: /http:\/\/(10|172|192)(\.[0-9]{1,3}){3}:[0-9]{1,5}\/proxy\.pac/) != nil else { return nil }
                return text
            }
        }
        enum Internet: Equatable, Sendable { case unknown, offline, mobile, other }

        var phase: Phase
        var failure: Failure?
        var name = ""
        var password = ""
        /// Android does not let the app read them.
        var isNetworkUnknown = false
        var isOpen = false
        /// Nil: not known.
        var devices: Int?
        var internet = Internet.unknown
        /// The timer set on the Android phone.
        var endsIn: Duration?
        var mayDropWifi = false
        /// Nil: the Android app does not know it yet.
        var bluetooth: Bluetooth?
        var vpn: VPN?

        init(phase: Phase) { self.phase = phase }

        /// Nil: a state that this version does not know.
        init?(_ message: SBSharingState) {
            guard let phase = Phase(message.state) else { return nil }
            self.phase = phase
            failure = phase == .failed ? Failure(message.failure) : nil
            name = String(message.ssid.prefix(64))
            password = String(message.passphrase.prefix(128))
            isNetworkUnknown = message.networkUnknown
            isOpen = message.security == .open
            devices = message.clientsKnown ? Int(message.clients) : nil
            internet = switch message.internet {
            case .noInternet: .offline
            case .mobile: .mobile
            case .otherNetwork: .other
            default: .unknown
            }
            endsIn = message.endsInS > 0 ? .seconds(message.endsInS) : nil
            mayDropWifi = message.mayDropWifi
            bluetooth = message.hasBluetooth ? Bluetooth(message.bluetooth) : nil
            vpn = message.hasVpn ? VPN(message.vpn) : nil
        }

        var isOn: Bool { phase.isOn }
        var isBusy: Bool { phase.isBusy }
    }

    enum Problem: Equatable, Sendable {
        case notConnected, noAnswer, tooOften
        /// The Android app does not know it yet.
        case needsUpdate
        /// Asked to stop, and it is still on.
        case stillOn
    }

    /// Nil: not asked yet.
    private(set) var state: State?
    private(set) var problem: Problem?
    private(set) var isAsking = false
    /// Of the switch for Bluetooth.
    private(set) var bluetoothProblem: Problem?
    private(set) var isAskingBluetooth = false

    @ObservationIgnored private let link: any LinkService
    /// Waits out a moment without a link.
    @ObservationIgnored var patience: () async -> Void = {}
    @ObservationIgnored private let timing: Timing
    @ObservationIgnored private var isOpen = false
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var watch: Task<Void, Never>?
    @ObservationIgnored private var bluetoothWatch: Task<Void, Never>?
    @ObservationIgnored private var proof: Task<Void, Never>?

    init(link: any LinkService, timing: Timing = Timing()) {
        self.link = link
        self.timing = timing
    }

    /// The screen is looked at.
    func opened() {
        isOpen = true
        Task { await ask(.get) }
    }

    func closed() { isOpen = false }

    /// The user's touch, never anything else.
    func set(_ isOn: Bool) async {
        problem = nil
        await ask(isOn ? .on : .off)
        guard !isOn, problem == nil, state?.phase == .on || state?.phase == .stopping else { return }
        waitForOff()
    }

    /// The same over Bluetooth, only on a phone that told of it.
    func setBluetooth(_ isOn: Bool) async {
        guard state?.bluetooth != nil else { return }
        bluetoothProblem = nil
        bluetoothWatch?.cancel()
        await ask(isOn ? .bluetoothOn : .bluetoothOff)
        guard !isOn, bluetoothProblem == nil, let phase = state?.bluetooth?.phase, phase == .on || phase == .stopping else { return }
        bluetoothWatch = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.off)
            guard !Task.isCancelled, let self, let phase = state?.bluetooth?.phase, phase == .on || phase == .stopping else { return }
            await ask(.get)
            if let phase = state?.bluetooth?.phase, phase == .on || phase == .stopping { bluetoothProblem = .stillOn }
        }
    }

    /// On every new active session: a wish of before may have been lost with its session. It is asked for, not repeated.
    func connected() {
        let bluetooth = state?.bluetooth?.phase
        guard isOpen || state?.isBusy == true || state?.phase == .on || bluetooth?.isBusy == true || bluetooth == .on else { return }
        Task { await ask(.get) }
    }

    /// The newest one counts, whichever session brought it last.
    func receive(_ message: SBSharingState, session: UInt64) {
        guard session >= self.session, let new = State(message) else { return }
        self.session = session
        apply(new)
    }

    func reset() {
        watch?.cancel()
        bluetoothWatch?.cancel()
        proof?.cancel()
        proof = nil
        state = nil
        problem = nil
        bluetoothProblem = nil
    }

    private func ask(_ action: SBSharingRequest.Action) async {
        let isBluetooth = action == .bluetoothOn || action == .bluetoothOff
        if isBluetooth { isAskingBluetooth = true } else if action != .get { isAsking = true }
        defer { if isBluetooth { isAskingBluetooth = false } else if action != .get { isAsking = false } }
        func say(_ problem: Problem?) { if isBluetooth { bluetoothProblem = problem } else { self.problem = problem } }
        var envelope = SBEnvelope()
        envelope.sharingRequest.action = action
        await patience()
        do {
            guard case .sharingState(let message) = try await link.request(envelope).payload, let new = State(message) else {
                return say(.needsUpdate)
            }
            if !isBluetooth, problem != .stillOn { problem = nil }
            apply(new)
        } catch LinkError.remote(.unsupported) {
            say(.needsUpdate)
        } catch LinkError.remote(.invalidArgument) where isBluetooth {
            say(.needsUpdate)
        } catch LinkError.remote(.busy) {
            say(.tooOften)
        } catch LinkError.notConnected {
            say(.notConnected)
        } catch {
            // It may have been done: the next session asks.
            say(.noAnswer)
        }
    }

    /// The phone switches Bluetooth off again if it does not hear from here after it.
    private func prove() {
        guard proof == nil, state?.bluetooth?.undoIn != nil else { return }
        proof = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.proof)
            guard !Task.isCancelled, let self else { return }
            await ask(.get)
            proof = nil
            // Not heard there, or too early: once more. Without a link the next session asks.
            if problem == nil { prove() }
        }
    }

    private func apply(_ new: State) {
        let before = state?.phase
        state = new
        if new.phase != .on, problem == .stillOn { problem = nil }
        if new.bluetooth?.phase != .on, bluetoothProblem == .stillOn { bluetoothProblem = nil }
        prove()
        guard new.phase != before else { return }
        watch?.cancel()
        watch = nil
        if new.phase == .starting {
            watch = Task { [weak self, timing] in
                try? await Task.sleep(for: timing.start)
                if !Task.isCancelled, self?.state?.phase == .starting { await self?.ask(.get) }
            }
        } else if new.phase == .stopping {
            waitForOff()
        }
    }

    private func waitForOff() {
        watch?.cancel()
        watch = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.off)
            guard !Task.isCancelled, let self, let phase = state?.phase, phase == .on || phase == .stopping else { return }
            await ask(.get)
            if state?.phase == .on || state?.phase == .stopping { problem = .stillOn }
        }
    }
}

/// Joins a Wi-Fi network for the user. None is built: `NEHotspotConfiguration` needs the Hotspot Configuration entitlement, which a
/// personal team does not have. With it, one type that conforms to this and is given to `AppFeatures.hotspotJoiner` is all that is missing.
protocol HotspotJoiner {
    func join(name: String, password: String) async throws
}

/// The text that cameras understand as a Wi-Fi network.
nonisolated enum WifiCode {
    static func text(name: String, password: String, isOpen: Bool) -> String {
        isOpen ? "WIFI:T:nopass;S:\(escaped(name));;" : "WIFI:T:WPA;S:\(escaped(name));P:\(escaped(password));;"
    }

    private static func escaped(_ text: String) -> String {
        var result = ""
        for character in text {
            if #"\;,":"#.contains(character) { result.append("\\") }
            result.append(character)
        }
        return result
    }
}
