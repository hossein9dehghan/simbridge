import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// Settings of the Android phone, changed from here (controls.md). What was asked for is shown until the phone says what became of it; then
/// it is what the phone read. Nothing is stored or logged, nothing is sent without the user, and nothing is repeated after a lost session.
@Observable
final class PhoneControls {
    struct Timing: Sendable {
        /// No word for so long: what was read counts again.
        var word: Duration = .seconds(40)
        /// While the phone would take a change back: it wants to hear from this iPhone.
        var proof: Duration = .seconds(6)
    }

    enum Control: CaseIterable, Hashable, Sendable {
        case airplaneMode, refreshNetwork, mobileData, dataSim, dataRoaming, wifi, doNotDisturb, soundMode, ringVolume, flashlight, batterySaver, location, screen, media, restart
        /// By the slot of the SIM.
        case networkMode1, networkMode2

        /// Nil: one that this version does not know.
        init?(_ control: SBControlItem.Control) {
            guard let known = Self.allCases.first(where: { $0.message == control }) else { return nil }
            self = known
        }

        var message: SBControlItem.Control {
            switch self {
            case .airplaneMode: .airplaneMode
            case .refreshNetwork: .refreshNetwork
            case .mobileData: .mobileData
            case .dataSim: .dataSim
            case .dataRoaming: .dataRoaming
            case .wifi: .wifi
            case .doNotDisturb: .doNotDisturb
            case .soundMode: .soundMode
            case .ringVolume: .ringVolume
            case .flashlight: .flashlight
            case .batterySaver: .batterySaver
            case .location: .location
            case .screen: .screen
            case .media: .media
            case .restart: .restart
            case .networkMode1: .networkMode1
            case .networkMode2: .networkMode2
            }
        }

        static func networkMode(_ slot: SimSlot) -> Control { slot == .one ? .networkMode1 : .networkMode2 }
    }

    enum Reason: Equatable, Sendable {
        case needsHelper, notOnThisPhone, inACall, notAllowed, needsBluetooth, needsUSBDebugging, charging, failed, undone, noService
        /// Of a later version.
        case other

        init?(_ reason: SBControlItem.Reason) {
            switch reason {
            case .unspecified: return nil
            case .needsHelper: self = .needsHelper
            case .notOnThisPhone: self = .notOnThisPhone
            case .inACall: self = .inACall
            case .notAllowed: self = .notAllowed
            case .needsBluetooth: self = .needsBluetooth
            case .needsUsbDebugging: self = .needsUSBDebugging
            case .charging: self = .charging
            case .failed: self = .failed
            case .undone: self = .undone
            case .noService: self = .noService
            case .UNRECOGNIZED: self = .other
            }
        }
    }

    struct Item: Equatable, Sendable {
        /// Why it cannot be changed now.
        var reason: Reason?
        /// As the phone read it. Nil: it does not know.
        var value: Int?
        var most = 0
        var isWorking = false
        var failed: Reason?
        /// The phone takes it back then, unless it hears from here.
        var undoIn: Duration?
        /// Of a network mode.
        var options: [Int] = []

        init(value: Int?) { self.value = value }

        init(_ item: SBControlItem) {
            reason = Reason(item.reason)
            value = item.known ? Int(item.value) : nil
            most = Int(item.most)
            isWorking = item.working
            failed = Reason(item.failed)
            undoIn = item.undoInS > 0 ? .seconds(item.undoInS) : nil
            options = item.options.prefix(10).map(Int.init)
        }
    }

    enum Access: Equatable, Sendable { case unknown, allowed, switchedOff }

    enum Problem: Equatable, Sendable {
        case reason(Reason)
        case request(PhoneRequestProblem)
    }

    private struct Wish {
        let round: Int
        let value: Int
        /// The phone has begun; before that its states say nothing about it.
        var isBegun = false
    }

    private(set) var access = Access.unknown
    private(set) var items: [Control: Item] = [:]
    /// Of the last wish.
    private(set) var problems: [Control: Problem] = [:]
    /// Of the last question.
    private(set) var problem: PhoneRequestProblem?
    private var wishes: [Control: Wish] = [:]

    @ObservationIgnored private let link: any LinkService
    /// Waits out a moment without a link.
    @ObservationIgnored var patience: () async -> Void = {}
    @ObservationIgnored private let timing: Timing
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var rounds = 0
    @ObservationIgnored private var proof: Task<Void, Never>?

    init(link: any LinkService, timing: Timing = Timing()) {
        self.link = link
        self.timing = timing
    }

    /// The Android app does not know it yet.
    var needsUpdate: Bool { problem == .needsUpdate }

    /// What was asked for, or what the phone read.
    func value(_ control: Control) -> Int? { wishes[control]?.value ?? items[control]?.value }
    func isOn(_ control: Control) -> Bool { value(control) == 1 }
    func isBusy(_ control: Control) -> Bool { wishes[control] != nil || items[control]?.isWorking == true }

    /// Nil: it can be changed.
    func obstacle(_ control: Control) -> Reason? { items[control].map(\.reason) ?? .notOnThisPhone }

    /// The phone has it.
    func has(_ control: Control) -> Bool { items[control].map { $0.reason != .notOnThisPhone } ?? false }

    /// On every new active session: a wish of before may have been lost with its session. It is asked about, not repeated.
    func connected() {
        // It is back from its restart.
        wishes[.restart] = nil
        Task { await ask() }
    }

    func ask() async {
        var envelope = SBEnvelope()
        envelope.controlRequest.action = .get
        await patience()
        do {
            guard case .controlState(let message) = try await link.request(envelope).payload else { return problem = .needsUpdate }
            problem = nil
            apply(message)
        } catch {
            problem = PhoneRequestProblem(error)
        }
    }

    /// The user's touch or shortcut, never anything else.
    func set(_ control: Control, _ value: Int) async {
        rounds += 1
        let round = rounds
        wishes[control] = Wish(round: round, value: value)
        problems[control] = nil
        var envelope = SBEnvelope()
        envelope.controlRequest.action = .set
        envelope.controlRequest.control = control.message
        envelope.controlRequest.value = Int32(clamping: value)
        if control == .restart { envelope.controlRequest.clientID = UUID().uuidString }
        await patience()
        do {
            guard case .controlState(let message) = try await link.request(envelope).payload else {
                problem = .needsUpdate
                return end(control, round, .request(.needsUpdate))
            }
            apply(message)
            if let refused = Reason(message.refused) {
                end(control, round, .reason(refused))
            } else if message.allowed, let item = items[control], item.isWorking {
                begun(control, round)
            } else {
                end(control, round, items[control]?.failed.map { .reason($0) })
            }
        } catch {
            let why = PhoneRequestProblem(error)
            if why == .needsUpdate { problem = .needsUpdate }
            // A phone that restarts may not answer any more.
            if control == .restart, why == .noAnswer { return begun(control, round) }
            end(control, round, .request(why))
        }
    }

    func receive(_ message: SBControlState, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        apply(message)
    }

    func reset() {
        proof?.cancel()
        proof = nil
        access = .unknown
        items = [:]
        problems = [:]
        problem = nil
        wishes = [:]
    }

    private func apply(_ message: SBControlState) {
        access = message.allowed ? .allowed : .switchedOff
        if needsUpdate { problem = nil }
        var new: [Control: Item] = [:]
        for item in message.items.prefix(50) {
            if let control = Control(item.control) { new[control] = Item(item) }
        }
        items = new
        for (control, wish) in wishes where wish.isBegun && new[control]?.isWorking != true {
            end(control, wish.round, new[control]?.failed.map { .reason($0) })
        }
        for (control, item) in new where wishes[control] == nil {
            if let taken = item.failed, taken == .undone || taken == .noService { problems[control] = .reason(taken) }
        }
        prove()
    }

    private func begun(_ control: Control, _ round: Int) {
        guard wishes[control]?.round == round else { return }
        wishes[control]?.isBegun = true
        Task { [weak self, timing] in
            try? await Task.sleep(for: timing.word)
            guard let self, wishes[control]?.round == round else { return }
            end(control, round, control == .restart ? nil : .request(.noAnswer))
            await ask()
        }
    }

    private func end(_ control: Control, _ round: Int, _ why: Problem?) {
        guard wishes[control]?.round == round else { return }
        wishes[control] = nil
        problems[control] = why
    }

    /// The phone takes the change back if it does not hear from here after it.
    private func prove() {
        guard proof == nil, items.values.contains(where: { $0.undoIn != nil }) else { return }
        proof = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.proof)
            guard !Task.isCancelled, let self else { return }
            await ask()
            proof = nil
            // Not heard there, or too early: once more. Without a link the next session asks.
            if problem == nil { prove() }
        }
    }
}
