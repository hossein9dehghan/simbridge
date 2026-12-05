import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

// What is asked of the Android phone itself (device.md). States come as answers and, after a question on a session, by themselves. Nothing is
// stored, nothing is logged, and nothing that rings or costs money is sent without the user's touch or repeated after a lost session.

enum PhoneRequestProblem: Equatable, Sendable {
    case notConnected, noAnswer, notAllowed, invalid, notFound, failed
    /// Too often, another one runs, or a call is live.
    case busy
    /// The Android app does not know it yet.
    case needsUpdate

    init(_ error: any Error) {
        self = switch error {
        case LinkError.remote(.unsupported): .needsUpdate
        case LinkError.remote(.busy): .busy
        case LinkError.remote(.permissionDenied): .notAllowed
        case LinkError.remote(.invalidArgument): .invalid
        case LinkError.remote(.notFound): .notFound
        case LinkError.remote: .failed
        case LinkError.notConnected: .notConnected
        default: .noAnswer
        }
    }
}

/// Makes the Android phone heard.
@Observable
final class PhoneRinger {
    enum Ended: Equatable, Sendable { case here, onPhone, timeUp, call, failed }

    private(set) var isRinging = false
    /// When it stops by itself.
    private(set) var endsAt: Date?
    private(set) var ended: Ended?
    private(set) var mayBeSilent = false
    private(set) var problem: PhoneRequestProblem?
    private(set) var isAsking = false

    @ObservationIgnored private let link: any LinkService
    /// Waits out a moment without a link.
    @ObservationIgnored var patience: () async -> Void = {}
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored private var isOpen = false
    @ObservationIgnored private var session: UInt64 = 0

    init(link: any LinkService, now: @escaping () -> Date = { .now }) {
        self.link = link
        self.now = now
    }

    func opened() {
        isOpen = true
        Task { await ask(.get) }
    }

    func closed() { isOpen = false }
    func start() async { await ask(.start) }
    func stop() async { await ask(.stop) }

    func connected() {
        if isOpen || isRinging { Task { await ask(.get) } }
    }

    func receive(_ message: SBRingState, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        apply(message)
    }

    func reset() {
        isRinging = false
        endsAt = nil
        ended = nil
        problem = nil
    }

    private func ask(_ action: SBRingDevice.Action) async {
        if action != .get { isAsking = true }
        defer { if action != .get { isAsking = false } }
        var envelope = SBEnvelope()
        envelope.ringDevice.action = action
        await patience()
        do {
            guard case .ringState(let message) = try await link.request(envelope).payload else { return problem = .needsUpdate }
            problem = nil
            apply(message)
        } catch {
            problem = PhoneRequestProblem(error)
        }
    }

    private func apply(_ message: SBRingState) {
        isRinging = message.ringing
        endsAt = message.ringing && message.endsInS > 0 ? now().addingTimeInterval(TimeInterval(message.endsInS)) : nil
        mayBeSilent = message.mayBeSilent
        ended = switch message.ended {
        case _ where message.ringing: nil
        case .byRemote: .here
        case .onPhone: .onPhone
        case .timeUp: .timeUp
        case .call: .call
        case .failed: .failed
        default: nil
        }
    }
}

/// A service code of the carrier, such as *141#.
nonisolated enum ServiceCode {
    /// What a code changes at the carrier, for the question before it.
    enum Change: Equatable, Sendable { case forwarding, barring, waiting, callerID, other }

    enum Kind: Equatable, Sendable {
        case ask
        /// It changes a service of the SIM.
        case changes(Change)
        /// Never run from here: PINs, emergency, what some phones erase themselves with.
        case refused
    }

    static let maximum = 100

    /// Nil: not a service code.
    static func kind(of text: String) -> Kind? {
        let code = AddressMatcher.cleaned(text)
        guard code.count <= maximum, code.wholeMatch(of: /(\*\#|\*\*|\#\#|\*|\#)\d+(\*\d*)*\#/) != nil else { return nil }
        let digits = String(code.drop { "*#".contains($0) }.prefix { $0.isNumber })
        // Those that are one everywhere; a country's own number can be a carrier's code elsewhere, and the phone checks again.
        if EmergencyNumbers.contains(AddressMatcher.digits(code), region: nil) { return .refused }
        let isAsking = code.hasPrefix("*#")
        if code == "*#06#" || code.hasPrefix("*2767*") || code.hasPrefix("*#2767") { return .refused }
        if !isAsking, ["03", "04", "042", "05", "052"].contains(digits) { return .refused }
        guard !isAsking else { return .ask }
        return switch digits {
        case "002", "004", "21", "61", "62", "67": .changes(.forwarding)
        case "33", "330", "331", "332", "333", "35", "351", "353": .changes(.barring)
        case "43": .changes(.waiting)
        case "30", "31", "76", "77", "300": .changes(.callerID)
        case "37", "66", "75": .changes(.other)
        default: .ask
        }
    }
}

/// Runs a service code once, and tells what the carrier says.
@Observable
final class ServiceCodeRunner {
    struct Timing: Sendable {
        /// The phone gives up after 60 s.
        var answer: Duration = .seconds(75)
    }

    struct Run: Identifiable, Equatable, Sendable {
        enum Phase: Equatable, Sendable {
            case sending, running
            case answered(String)
            case refused, noService, timeout
            /// The phone wants to be told that it changes a service.
            case changesService
            case failed(PhoneRequestProblem)
            /// Nobody knows any more; it may have been run.
            case unknown
        }

        let id: String
        let code: String
        var phase = Phase.sending

        var isOver: Bool { phase != .sending && phase != .running }
    }

    /// The one on the screen. The answer stays in memory only while it is looked at.
    private(set) var run: Run?

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let timing: Timing
    @ObservationIgnored private var watch: Task<Void, Never>?

    init(link: any LinkService, timing: Timing = Timing()) {
        self.link = link
        self.timing = timing
    }

    /// After the user has said yes to this very code.
    func start(_ code: String, subscriptionID: Int, changesService: Bool) async {
        guard run?.isOver ?? true else { return }
        let new = Run(id: UUID().uuidString, code: AddressMatcher.cleaned(code))
        run = new
        var envelope = SBEnvelope()
        envelope.ussdRequest.action = .run
        envelope.ussdRequest.clientID = new.id
        envelope.ussdRequest.code = new.code
        envelope.ussdRequest.subscriptionID = Int32(clamping: subscriptionID)
        envelope.ussdRequest.changesService = changesService
        await send(envelope, id: new.id)
        waitForAnswer(new.id)
    }

    /// The answer is gone from here.
    func dismiss() {
        watch?.cancel()
        run = nil
    }

    /// A RUN whose answer got lost is asked about, never sent again.
    func connected() {
        guard let run, !run.isOver else { return }
        Task { await look(run.id) }
    }

    func receive(_ message: SBUssdState) { apply(message) }

    func reset() { dismiss() }

    private func look(_ id: String) async {
        var envelope = SBEnvelope()
        envelope.ussdRequest.action = .get
        envelope.ussdRequest.clientID = id
        await send(envelope, id: id)
    }

    private func send(_ envelope: SBEnvelope, id: String) async {
        let isRun = envelope.ussdRequest.action == .run
        do {
            guard case .ussdState(let message) = try await link.request(envelope).payload else { return set(.failed(.needsUpdate), id) }
            apply(message)
        } catch {
            switch PhoneRequestProblem(error) {
            // It was not handed over: nothing ran.
            case .notConnected where isRun: set(.failed(.notConnected), id)
            // It may be running. The next session asks.
            case .noAnswer, .notConnected: break
            case .notFound where !isRun: set(.unknown, id)
            case let problem: set(.failed(problem), id)
            }
        }
    }

    private func waitForAnswer(_ id: String) {
        watch?.cancel()
        watch = Task { [weak self, timing] in
            try? await Task.sleep(for: timing.answer)
            guard !Task.isCancelled else { return }
            await self?.look(id)
            if let run = self?.run, run.id == id, !run.isOver { self?.set(.unknown, id) }
        }
    }

    private func apply(_ message: SBUssdState) {
        switch message.state {
        case .running: set(.running, message.clientID)
        case .answered: set(.answered(String(message.text.prefix(2000))), message.clientID)
        case .failed:
            let phase: Run.Phase = switch message.failure {
            case .noService: .noService
            case .timeout: .timeout
            case .changesService: .changesService
            default: .refused
            }
            set(phase, message.clientID)
        default: break
        }
    }

    private func set(_ phase: Run.Phase, _ id: String) {
        guard let current = run, current.id == id, !current.isOver else { return }
        run?.phase = phase
        if run?.isOver == true { watch?.cancel() }
    }
}

/// What SimBridge on the Android phone lacks.
@Observable
final class Checkup {
    struct Item: Identifiable, Equatable, Sendable {
        enum Severity: Int, Comparable, Sendable {
            case ok, note, warning, problem
            static func < (a: Severity, b: Severity) -> Bool { a.rawValue < b.rawValue }
        }

        let id: Int
        /// Unspecified for one that this version does not know.
        let check: SBCheckupItem.Check
        let severity: Severity
        let reason: SBCheckupItem.Reason
        let value: Int

        init(_ item: SBCheckupItem, index: Int) {
            id = index
            check = if case .UNRECOGNIZED = item.check { .unspecified } else { item.check }
            reason = if case .UNRECOGNIZED = item.reason { .unspecified } else { item.reason }
            severity = switch item.severity {
            case .ok: .ok
            case .note: .note
            case .problem: .problem
            default: .warning
            }
            value = Int(item.value)
        }
    }

    struct Report: Equatable, Sendable {
        var items: [Item]
        var phone: String
        var android: String
        var app: String

        /// In the phone's order.
        var attention: [Item] { items.filter { $0.severity != .ok } }
        var worst: Item.Severity { items.map(\.severity).max() ?? .ok }

        init(_ message: SBCheckupReport) {
            items = message.items.prefix(100).enumerated().map { Item($1, index: $0) }
            phone = [message.manufacturer, message.model].filter { !$0.isEmpty }.joined(separator: " ")
            android = message.androidRelease
            app = message.appVersion
        }
    }

    private(set) var report: Report?
    private(set) var problem: PhoneRequestProblem?

    @ObservationIgnored private let link: any LinkService
    /// Waits out a moment without a link.
    @ObservationIgnored var patience: () async -> Void = {}
    @ObservationIgnored private var isOpen = false
    @ObservationIgnored private var session: UInt64 = 0

    init(link: any LinkService) { self.link = link }

    func opened() async {
        isOpen = true
        await ask()
    }

    func closed() { isOpen = false }
    func connected() { if isOpen { Task { await ask() } } }

    func receive(_ message: SBCheckupReport, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        report = Report(message)
    }

    func reset() {
        report = nil
        problem = nil
    }

    func ask() async {
        var envelope = SBEnvelope()
        envelope.checkupRequest = SBCheckupRequest()
        await patience()
        do {
            guard case .checkupReport(let message) = try await link.request(envelope).payload else { return problem = .needsUpdate }
            problem = nil
            report = Report(message)
        } catch {
            problem = PhoneRequestProblem(error)
        }
    }
}
