import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// The calls of the Android phone, joined with CallKit (calls.md). The phone is the only source of truth; this decides
/// what the system's call interface shows, and that it shows nothing that is over.
///
/// Works without the store and the screens: iOS may have started the app for Bluetooth on a locked iPhone a moment ago.
/// Nothing here logs or stores a number.
final class CallCenter {
    struct Timing: Sendable {
        /// Without a connection: how long a ringing call stays, and an active one.
        var ringingGrace: Duration = .seconds(10)
        var activeGrace: Duration = .seconds(60)
        /// From answering here until the phone says that the call is active.
        var answer: Duration = .seconds(10)
        /// A new call waits this long for the connection and for the Ack.
        var place: Duration = .seconds(20)
        /// How long a new call waits for a connection that is not there.
        var connect: Duration = .seconds(10)
        /// From the Ack of PlaceCall until its first CallState.
        var firstState: Duration = .seconds(10)
        /// A call that rings this long without any news is not believed any more.
        var ringing: Duration = .seconds(120)
        var request: Duration = .seconds(8)
        /// Without an answer to MoveCall everything stays as it is.
        var move: Duration = .seconds(5)
        var poll: Duration = .milliseconds(100)
        /// Android was in the middle of a change (INTERNAL).
        var tryAgain: Duration = .milliseconds(400)
        /// What the system asks in one go comes one after the other.
        var together: Duration = .milliseconds(40)
        /// From the end of this iPhone's own call until a call that iOS held for it is taken back.
        var resume: Duration = .seconds(1)
    }

    enum State: Equatable, Sendable { case ringing, dialing, active, holding }

    /// What holding can do for a call now, as the phone says (calls.md, "Two calls"). Unknown: an older phone.
    enum Hold: Equatable, Hashable, Sendable { case unknown, notAvailable, notNow, ready }

    struct Call: Identifiable, Equatable {
        /// The CallKit UUID, and the `client_call_id` of a call placed here. Another one when it comes back here: CallKit has ended the first.
        var id: UUID
        /// The phone's id; nil until it confirmed a call placed here.
        var callID: String?
        /// Empty when withheld or not allowed.
        var number: String
        var subscriptionID: Int
        var isIncoming: Bool
        var state: State
        /// CallKit shows it on this iPhone. False: it lives on the Android phone only.
        var isInCallKit: Bool
        var connectedAt: Date?
        var isMuted = false
        /// The user hung up or rejected; the phone has not confirmed it yet.
        var isEnding = false
        /// The phone did not end it when asked.
        var endFailed = false
        /// The user goes on with it on the Android phone (MoveCall).
        var isOnPhone = false
        /// Asked to move, and not answered yet.
        var isMoving = false
        /// The user does not want to hear it here. It rings on the Android phone only.
        var isBlocked = false
        var hold = Hold.unknown
        /// As CallKit shows it.
        var isHeldInSystem = false
        var isHoldableInSystem = false
        /// Another paired device has it (several.md): it answered first, placed it or took it.
        var isElsewhere = false

        var mayBeHeldInSystem: Bool { hold == .ready || state == .holding }
        /// CallKit shows it on this iPhone, and it was answered or placed here.
        var isCarried: Bool { isInCallKit && state != .ringing }
    }

    /// Something went wrong that the user should read.
    nonisolated enum Problem: Equatable {
        case emergency, serviceCode, invalidNumber, notConnected, notAllowed, busy, refused, notConfirmed, system, answerFailed, controlFailed
        /// It could not be given to the Android phone, or taken from it.
        case moveFailed
        /// Holding needs full call control on the Android phone.
        case holdNotAvailable
        case holdFailed
        /// Another paired device answered first, or took the call (several.md).
        case otherDevice
    }

    private let link: any LinkService
    private let system: any CallSystem
    private let runTime: any RunTime
    let audio: CallAudio
    private let timing: Timing
    private let now: () -> Date

    private(set) var calls: [Call] = []
    private(set) var isLinkLost = false
    var isForeground = false {
        didSet {
            guard oldValue != isForeground else { return }
            audio.isForeground = isForeground
            updateRunTime()
        }
    }
    var onChange: () -> Void = {}
    /// From the Android phone's contacts, once they are read.
    var contactName: (String) -> String? = { _ in nil }
    var onProblem: (Problem) -> Void = { _ in }
    /// The call with this id of the phone went from here to the Android phone.
    var onHandedOver: (String) -> Void = { _ in }

    /// blocking.md. Never an emergency number.
    var isBlocked: (String) -> Bool = { _ in false }
    /// A call is live on the Android phone, whoever carries it.
    var onLive: (Bool) -> Void = { _ in }
    private var wasLive = false

    private var tracker = CallTracker()
    private var isConnected = false
    private var isOverWifi = false
    private var chosenSubscription: [UUID: Int] = [:]
    private var answers: [UUID: any CallAction] = [:]
    /// Answering is under way here, whether or not the request has been sent.
    private var answering: Set<UUID> = []
    /// The user wants silence, and the phone has not answered yet: nothing is sent meanwhile.
    private var muting: Set<UUID> = []
    private var requests: Set<Request> = []
    private var timers: [UUID: [Timer: Task<Void, Never>]] = [:]
    private var lostTimers: [Task<Void, Never>] = []
    /// Being put into CallKit for a call that the phone gave back.
    private var taking: UUID?

    /// The user wants a call on hold, or back, and the phone has not done it yet. Nothing is sent to a call that goes on hold.
    private struct HoldWish {
        let isHeld: Bool
        let action: any CallAction
    }

    private var holdWishes: [UUID: HoldWish] = [:]
    /// Asked for in this app, so not by iOS for a call of its own.
    private var ownHolds: Set<UUID> = []
    private var isTellingHolds = false
    private var hasOtherCall = false
    /// iOS put them on hold for a call that is not of this app.
    private var heldForOther: Set<UUID> = []

    private enum Timer: Hashable { case answer, firstState, ringing, hold }

    /// What becomes of a text that goes with a rejection.
    enum RejectOutcome: Equatable, Sendable {
        /// The phone rejected the call and takes care of the text.
        case rejected
        /// It was not rejected: nothing is sent.
        case notRejected
        case unknown
    }

    private struct RejectText {
        let message: String
        let clientID: String
        let done: (RejectOutcome) -> Void
        var isSent = false
    }

    private var rejectTexts: [UUID: RejectText] = [:]

    private func settleReject(_ id: UUID, _ outcome: RejectOutcome) { rejectTexts.removeValue(forKey: id)?.done(outcome) }

    private struct Request: Hashable {
        enum Kind { case answer, reject, end, hold }
        let kind: Kind
        let id: UUID
    }

    init(
        link: any LinkService, system: any CallSystem, runTime: any RunTime, audio: CallAudio, timing: Timing = Timing(),
        now: @escaping () -> Date = { .now }
    ) {
        self.link = link
        self.system = system
        self.runTime = runTime
        self.audio = audio
        self.timing = timing
        self.now = now
        system.delegate = self
        audio.onChange = { [weak self] in
            self?.updateRunTime()
            self?.onChange()
        }
    }

    private func index(_ id: UUID) -> Int? { calls.firstIndex { $0.id == id } }
    private func call(_ id: UUID) -> Call? { calls.first { $0.id == id } }

    private func changed() {
        tellHoldable()
        tellHolds()
        updateAudio()
        updateRunTime()
        if wasLive != !calls.isEmpty {
            wasLive = !calls.isEmpty
            onLive(wasLive)
        }
        onChange()
    }

    /// The call of this iPhone that talks, or the one that is about to; of calls on hold the first.
    var talking: Call? {
        let here = calls.filter(\.isCarried)
        return here.first { $0.state != .holding && holdWishes[$0.id]?.isHeld != true } ?? here.first { holdWishes[$0.id]?.isHeld == false }
            ?? here.first { $0.state != .holding } ?? here.first
    }

    /// The sound belongs to the call that was answered or placed here. Also while it is dialing: that is where the other
    /// side's ringing is heard, and without full call control the phone never learns more. Of two calls it is the one that talks.
    private func updateAudio() {
        let here = talking.flatMap { $0.callID == nil ? nil : $0 }
        let wanted = here.flatMap { call in
            call.callID.map {
                CallAudio.Wanted(
                    id: call.id, callID: $0, isAnswered: call.connectedAt != nil, isHeld: call.state == .holding || holdWishes[call.id]?.isHeld == true,
                    isMuted: call.isMuted || muting.contains(call.id)
                )
            }
        }
        audio.update(wanted, isPreparing: calls.contains { $0.isInCallKit && ($0.state != .ringing || answering.contains($0.id)) })
    }

    /// The contacts were read, perhaps only after the app was started for this call.
    func namesChanged() {
        for call in calls where call.isInCallKit && !call.number.isEmpty {
            if let name = contactName(call.number) { system.update(call.id, number: call.number, name: name) }
        }
    }

    // MARK: - From the phone

    func receive(_ state: SBCallState, session: UInt64) {
        guard tracker.apply(state, on: session) else { return }
        apply(state)
        changed()
    }

    func receive(_ snapshot: SBCallSnapshot, session: UInt64) {
        let result = tracker.apply(snapshot, on: session)
        for callID in result.ended {
            if let call = calls.first(where: { $0.callID == callID }) { finish(call.id, .remoteEnded) }
        }
        result.updated.forEach(apply)
        // The phone has not done yet what was asked while the connection broke. Requests are safe to repeat.
        for call in calls where call.callID != nil {
            if call.isEnding { sendEnd(call.id) } else if answering.contains(call.id), call.state == .ringing { sendAnswer(call.id) }
        }
        if !holdWishes.isEmpty { settleSoon() }
        changed()
    }

    private func apply(_ state: SBCallState) {
        let clientID = UUID(uuidString: state.clientCallID)
        let known = calls.firstIndex { $0.callID == state.callID }
            ?? clientID.flatMap { id in calls.firstIndex { $0.id == id && $0.callID == nil } }
        if state.state == .ended {
            if let known { finish(calls[known].id, reason(state, calls[known])) }
            return
        }
        let new: State = switch state.state {
        case .ringing: .ringing
        case .dialing: .dialing
        case .holding: .holding
        default: .active
        }
        guard let known else {
            add(state, new)
            return
        }
        let id = calls[known].id, old = calls[known]
        let isElsewhere = state.owner == .other
        calls[known].callID = state.callID
        calls[known].state = new
        calls[known].isElsewhere = isElsewhere
        // Another device answered first, or took it: it ends here without EndCall, and goes on there (several.md).
        if isElsewhere, old.isInCallKit, !old.isEnding, taking != id { return lost(id, old) }
        // The user declined here while another device answered: that is no hang-up of its call.
        if isElsewhere, old.isEnding, old.state == .ringing {
            calls[known].isEnding = false
            settleReject(id, .notRejected)
            return
        }
        // A number the phone learned later. What the user dialled stays.
        if !state.address.isEmpty, old.number.isEmpty {
            calls[known].number = state.address
            if old.isInCallKit { system.update(id, number: state.address, name: contactName(state.address)) }
            numberLearned(id, new)
        }
        if state.subscriptionID != 0 { calls[known].subscriptionID = Int(state.subscriptionID) }
        calls[known].isOnPhone = state.onPhone
        calls[known].hold = Hold(state.hold)
        cancel(.firstState, id)
        if let wish = holdWishes[id], wish.isHeld == (new == .holding) { holdDone(id) }
        if new != .ringing { cancel(.ringing, id) }
        switch new {
        case .ringing:
            break
        case .dialing:
            if old.isInCallKit, !old.isIncoming { system.reportConnecting(id) }
        case .active, .holding:
            if calls[known].connectedAt == nil { calls[known].connectedAt = now() }
            if old.isIncoming, old.state == .ringing {
                if answering.contains(id) {
                    answered(id)
                } else if old.isInCallKit {
                    detach(id, .answeredElsewhere)
                }
            } else if old.isInCallKit, !old.isIncoming, old.state == .dialing {
                system.reportConnected(id)
            }
        }
        // Taken on the Android phone: the same as giving it away here.
        if state.onPhone, new != .ringing, old.isInCallKit, !old.isEnding { handedOver(id) }
        // The user hung up before the phone told its id, or while it was answering.
        if old.isEnding, old.callID == nil || (old.state == .ringing && new != .ringing) { sendEnd(id) }
    }

    /// It is another device's now. Its sound stops; it stays on the list, where it may be taken back.
    private func lost(_ id: UUID, _ old: Call) {
        guard let index = index(id) else { return }
        muting.remove(id)
        cancel(.firstState, id)
        calls[index].isMuted = false
        calls[index].isMoving = false
        if calls[index].state != .ringing, calls[index].connectedAt == nil { calls[index].connectedAt = now() }
        let wasAnswering = answering.contains(id)
        detach(id, .answeredElsewhere)
        // The user answered or talks here: say why it went, and keep it on the screen, to be taken back.
        if wasAnswering || old.state != .ringing { onProblem(.otherDevice) }
        if old.state != .ringing, let callID = old.callID { onHandedOver(callID) }
    }

    /// The phone may hear of a call a moment before its number: only now it is known whether the user wants to hear it.
    private func numberLearned(_ id: UUID, _ state: State) {
        guard let index = index(id), calls[index].isIncoming, state == .ringing, !answering.contains(id), !calls[index].isEnding else { return }
        let isBlocked = isBlocked(calls[index].number)
        guard isBlocked != calls[index].isBlocked else { return }
        calls[index].isBlocked = isBlocked
        if isBlocked {
            if calls[index].isInCallKit {
                calls[index].isInCallKit = false
                system.reportEnded(id, .declinedElsewhere)
            }
        } else {
            calls[index].isInCallKit = true
            ring(id, calls[index].number)
        }
    }

    private func ring(_ id: UUID, _ number: String) {
        system.reportIncoming(id, number: number.isEmpty ? nil : number, name: number.isEmpty ? nil : contactName(number)) { [weak self] in self?.refusedBySystem(id) }
        after(timing.ringing, .ringing, id) { [weak self] in
            guard let self, let call = call(id), call.state == .ringing else { return }
            drop(id, .unanswered)
        }
    }

    private func add(_ state: SBCallState, _ new: State) {
        let id = UUID()
        let isBlocked = state.incoming && isBlocked(state.address)
        let isRinging = new == .ringing && state.incoming && !isBlocked && state.owner != .other
        // At once: in the background there may be little time.
        if isRinging { ring(id, state.address) }
        calls.append(Call(
            id: id, callID: state.callID, number: state.address, subscriptionID: Int(state.subscriptionID), isIncoming: state.incoming,
            state: new, isInCallKit: isRinging, connectedAt: new == .active || new == .holding ? now() : nil,
            isOnPhone: state.onPhone, isBlocked: isBlocked, hold: Hold(state.hold), isElsewhere: state.owner == .other
        ))
    }

    /// Do Not Disturb, a blocked number, or too many calls: the system does not show it. It still rings on the phone.
    private func refusedBySystem(_ id: UUID) {
        guard let index = index(id) else { return }
        calls[index].isInCallKit = false
        changed()
    }

    private func reason(_ state: SBCallState, _ call: Call) -> CallEndReason {
        let wasRinging = call.isIncoming && call.state == .ringing
        return switch state.endReason {
        case .answeredElsewhere: .answeredElsewhere
        case .rejected: wasRinging ? .declinedElsewhere : .remoteEnded
        case .local: wasRinging ? .declinedElsewhere : .remoteEnded
        case .missed: .unanswered
        case .failed: .failed
        default: wasRinging ? .unanswered : .remoteEnded
        }
    }

    // MARK: - Removing

    /// The call is over.
    private func finish(_ id: UUID, _ reason: CallEndReason) {
        guard let call = call(id) else { return }
        if let answer = answers.removeValue(forKey: id) { answer.fail() }
        answering.remove(id)
        muting.remove(id)
        dropHold(id)
        if call.isInCallKit { system.reportEnded(id, reason) }
        timers.removeValue(forKey: id)?.values.forEach { $0.cancel() }
        chosenSubscription[id] = nil
        // While it is being asked, the answer tells.
        if !requests.contains(Request(kind: .reject, id: id)) { settleReject(id, rejectTexts[id]?.isSent == true ? .unknown : .notRejected) }
        calls.removeAll { $0.id == id }
        // Another call may wait for this one to end.
        for waiting in calls where answering.contains(waiting.id) { sendAnswer(waiting.id) }
    }

    /// Removes a call without word from the phone. If the phone still has it, it comes back with the next snapshot.
    private func drop(_ id: UUID, _ reason: CallEndReason) {
        let callID = call(id)?.callID
        finish(id, reason)
        if let callID { tracker.forget(callID) }
        changed()
    }

    /// Ends it for this iPhone; it goes on, on the Android phone.
    private func detach(_ id: UUID, _ reason: CallEndReason) {
        guard let index = index(id) else { return }
        if let answer = answers.removeValue(forKey: id) { answer.fail() }
        answering.remove(id)
        cancel(.answer, id)
        dropHold(id)
        if calls[index].isInCallKit {
            leave(index)
            system.reportEnded(id, reason)
        }
        changed()
    }

    /// Out of CallKit.
    private func leave(_ index: Int) {
        calls[index].isInCallKit = false
        calls[index].isHeldInSystem = false
        calls[index].isHoldableInSystem = false
    }

    /// The pairing is over, so nothing here can be true any more.
    func reset() {
        for call in calls { finish(call.id, .failed) }
        tracker = CallTracker()
        changed()
    }

    // MARK: - Connection

    func linkChanged(_ status: LinkStatus) {
        if status.isPaired == false {
            if !calls.isEmpty { reset() }
        }
        isOverWifi = status.transport == .wifi
        audio.linkChanged(status.transport)
        audio.wayChanged(status.sound)
        let connected = status.transport != nil
        guard connected != isConnected else { return updateRunTime() }
        isConnected = connected
        lostTimers.forEach { $0.cancel() }
        lostTimers = []
        isLinkLost = !connected && !calls.isEmpty
        if !connected {
            lostTimers = [
                later(timing.ringingGrace) { [weak self] in self?.dropLost(onlyRinging: true) },
                later(timing.activeGrace) { [weak self] in self?.dropLost(onlyRinging: false) },
            ]
        }
        changed()
    }

    /// Calls placed here that the phone has not confirmed have their own deadlines.
    private func dropLost(onlyRinging: Bool) {
        guard !isConnected else { return }
        for call in calls where call.callID != nil && (!onlyRinging || (call.state == .ringing && !call.isEnding)) {
            drop(call.id, call.isIncoming && call.state == .ringing ? .unanswered : .failed)
        }
    }

    /// The app would be suspended with a call on the screen of which it hears nothing any more: no connection, or only
    /// Wi-Fi, which stops with the app. Bluetooth wakes the app, so then suspension does not matter. Running sound keeps
    /// the app running by itself.
    private var needsRunTime: Bool {
        if audio.isRunning { return false }
        let inCallKit = calls.contains(where: \.isInCallKit)
        if inCallKit, !isConnected || (isOverWifi && !isForeground) { return true }
        return !requests.isEmpty || !answers.isEmpty || !holdWishes.isEmpty || calls.contains { $0.callID == nil || $0.isEnding }
    }

    private func updateRunTime() {
        if isConnected || calls.isEmpty { isLinkLost = false }
        if needsRunTime {
            runTime.hold { [weak self] in self?.runTimeExpired() }
        } else {
            runTime.release()
        }
    }

    /// Better no call on the screen than one that is over without anybody noticing.
    private func runTimeExpired() {
        guard !audio.isRunning else { return }
        for call in calls where call.isInCallKit {
            if !isConnected || isOverWifi || call.callID == nil { drop(call.id, .failed) } else if answers[call.id] != nil { detach(call.id, .failed) }
        }
    }

    // MARK: - Requests to the phone

    private func send(within time: Duration? = nil, _ fill: (inout SBEnvelope) -> Void) async throws {
        var envelope = SBEnvelope()
        fill(&envelope)
        _ = try await link.request(envelope, timeout: time ?? timing.request)
    }

    private static func problem(_ code: SBError.Code, else other: Problem) -> Problem {
        switch code {
        case .permissionDenied: .notAllowed
        case .busy: .busy
        default: other
        }
    }

    private func sendAnswer(_ id: UUID) {
        guard let call = call(id), let callID = call.callID, call.state == .ringing else { return }
        // Two at once: this one waits until the other has ended, or that one is put on hold for it.
        let holds = canHoldOther(for: call)
        guard holds || !hasOther(than: id) else { return }
        let request = Request(kind: .answer, id: id)
        guard requests.insert(request).inserted else { return }
        Task {
            defer {
                requests.remove(request)
                changed()
            }
            do {
                try await send {
                    $0.answerCall.callID = callID
                    $0.answerCall.holdOthers = holds
                }
            } catch LinkError.remote(.notFound) {
                finish(id, .remoteEnded)
            } catch LinkError.remote(.internal) {
                // Until it works or the deadline passes.
                later(timing.tryAgain) {
                    if self.answering.contains(id) { self.sendAnswer(id) }
                }
            } catch LinkError.remote(let code) {
                guard answering.contains(id) else { return }
                failHolds()
                detach(id, .failed)
                onProblem(Self.problem(code, else: .answerFailed))
            } catch {
                // The next snapshot tells, or the deadline passes.
            }
        }
    }

    private func sendEnd(_ id: UUID, attempt: Int = 1, mayReject: Bool = true) {
        guard let call = call(id), let callID = call.callID, call.isEnding else { return }
        let isReject = mayReject && call.isIncoming && call.state == .ringing
        let request = Request(kind: isReject ? .reject : .end, id: id)
        guard requests.insert(request).inserted else { return }
        let text = isReject ? rejectTexts[id] : nil
        if text != nil { rejectTexts[id]?.isSent = true }
        Task {
            defer {
                requests.remove(request)
                // Over while it was asked, and no answer.
                if isReject, self.call(id) == nil { settleReject(id, .unknown) }
                changed()
            }
            do {
                try await send {
                    if isReject {
                        $0.rejectCall.callID = callID
                        if let text {
                            $0.rejectCall.message = text.message
                            $0.rejectCall.clientMessageID = text.clientID
                        }
                    } else {
                        $0.endCall.callID = callID
                    }
                }
                if isReject { settleReject(id, .rejected) }
            } catch LinkError.remote(.notFound) {
                if isReject { settleReject(id, .notRejected) }
                finish(id, .remoteEnded)
            } catch LinkError.remote(.internal) where attempt < 5 {
                later(timing.tryAgain) { self.sendEnd(id, attempt: attempt + 1, mayReject: mayReject) }
            } catch LinkError.remote(let code) {
                if isReject { settleReject(id, .notRejected) }
                guard let index = index(id) else { return }
                if isReject, calls[index].state != .ringing { return } // EndCall is on its way instead.
                // Another device answered it: declining here does not end its call.
                if isReject, calls[index].isElsewhere {
                    calls[index].isEnding = false
                    return
                }
                if isReject, code == .invalidArgument { return sendEnd(id, mayReject: false) }
                calls[index].isEnding = false
                calls[index].endFailed = true
                onProblem(Self.problem(code, else: .controlFailed))
            } catch {
                // Sent again with the next snapshot; after the grace time the call is dropped here.
            }
        }
    }

    /// Another call that is live and not about to end.
    private func hasOther(than id: UUID, includingEnding: Bool = true) -> Bool {
        calls.contains { $0.id != id && $0.state != .ringing && (includingEnding || !$0.isEnding) }
    }

    /// The one call that is in the way is of this iPhone, and the phone can put it on hold.
    private func canHoldOther(for call: Call) -> Bool {
        let others = calls.filter { $0.id != call.id && $0.state != .ringing }
        guard call.hold == .ready, others.count == 1, let other = others.first else { return false }
        return other.isInCallKit && other.state == .active && !other.isMoving
    }

    private func answered(_ id: UUID) {
        answering.remove(id)
        cancel(.answer, id)
        answers.removeValue(forKey: id)?.fulfill()
    }

    // MARK: - Placing

    /// From the keypad, a conversation, or the Phone app's Recents. False when it was refused at once.
    @discardableResult
    func place(_ number: String, subscriptionID: Int) async -> Bool {
        let cleaned = AddressMatcher.cleaned(number)
        if let problem = EmergencyNumbers.problem(with: number) { return refuse(problem) }
        // The phone would refuse it, after the system had put the other one on hold.
        if calls.contains(where: \.isCarried) { return refuse(.busy) }
        let id = UUID()
        chosenSubscription[id] = subscriptionID
        do {
            try await system.requestStart(id, number: cleaned)
            return true
        } catch {
            chosenSubscription[id] = nil
            return refuse(.system)
        }
    }

    private func refuse(_ problem: Problem) -> Bool {
        onProblem(problem)
        return false
    }

    private func transmit(_ id: UUID, number: String, subscriptionID: Int) async {
        let start = ContinuousClock.now
        var sent = false
        while let call = call(id), call.callID == nil {
            // Hung up: nothing is sent any more. If the phone has it already, its CallState is answered with EndCall.
            if call.isEnding {
                if sent { expectFirstState(id) } else { finish(id, .remoteEnded) }
                return
            }
            if !isConnected {
                guard ContinuousClock.now - start < (sent ? timing.place : timing.connect) else { return failPlacing(id, .notConnected) }
                try? await Task.sleep(for: timing.poll)
                continue
            }
            do {
                try await send {
                    $0.placeCall.address = number
                    $0.placeCall.subscriptionID = Int32(clamping: subscriptionID)
                    $0.placeCall.clientCallID = id.uuidString
                }
                return expectFirstState(id)
            } catch LinkError.remote(.internal) where ContinuousClock.now - start < timing.connect {
                try? await Task.sleep(for: timing.tryAgain)
            } catch LinkError.remote(let code) {
                return failPlacing(id, Self.problem(code, else: .refused))
            } catch LinkError.notConnected {
                guard ContinuousClock.now - start < timing.connect else { return failPlacing(id, .notConnected) }
                try? await Task.sleep(for: timing.poll)
            } catch {
                sent = true
                // The phone may have it: the same id again is safe, and it answers Ack.
                guard ContinuousClock.now - start < timing.place else { return failPlacing(id, .notConfirmed) }
                try? await Task.sleep(for: timing.poll)
            }
        }
    }

    private func expectFirstState(_ id: UUID) {
        guard let call = call(id), call.callID == nil else { return }
        after(call.isEnding ? timing.activeGrace : timing.firstState, .firstState, id) { [weak self] in
            guard let self, self.call(id)?.callID == nil else { return }
            failPlacing(id, .notConfirmed)
        }
    }

    private func failPlacing(_ id: UUID, _ problem: Problem) {
        guard let call = call(id) else { return }
        let isShown = call.isInCallKit
        finish(id, .failed)
        changed()
        if isShown { onProblem(problem) }
    }

    // MARK: - From the screens

    /// Hangs up or rejects. A call in CallKit goes through CallKit.
    func end(_ id: UUID) {
        guard let call = call(id) else { return }
        guard call.isInCallKit else { return beginEnding(id) }
        Task {
            do { try await system.requestEnd(id) } catch {
                // CallKit does not know it: never leave it on the screen.
                guard self.call(id) != nil else { return }
                system.reportEnded(id, .remoteEnded)
                beginEnding(id)
            }
        }
    }

    /// Whether a text may go with the rejection of this call.
    func canRejectWithText(_ call: Call) -> Bool {
        call.isIncoming && call.state == .ringing && call.callID != nil && !call.isEnding && !answering.contains(call.id) && RejectTexts.canSend(to: call.number)
    }

    /// Rejects a ringing call; the phone then sends the text to its caller. Only by the user's touch. False: not possible any more.
    func reject(_ id: UUID, message: String, clientID: String, done: @escaping (RejectOutcome) -> Void) -> Bool {
        guard let call = call(id), canRejectWithText(call) else { return false }
        rejectTexts[id] = RejectText(message: message, clientID: clientID, done: done)
        end(id)
        return true
    }

    func setMuted(_ id: UUID, _ isMuted: Bool) {
        guard call(id)?.isInCallKit == true else { return }
        Task { try? await system.requestMute(id, isMuted) }
    }

    func playTones(_ id: UUID, _ digits: String) {
        guard call(id)?.isInCallKit == true else { return }
        Task { try? await system.requestTones(id, digits) }
    }

    // MARK: - Two calls (calls.md)

    /// The call that rings here while another one of this iPhone goes on.
    var waiting: Call? { calls.contains(where: \.isCarried) ? calls.first { $0.isInCallKit && $0.state == .ringing && !answering.contains($0.id) } : nil }

    /// Rings in this app, because the system's call interface does not show it.
    var ringingInApp: Call? { calls.first { $0.isInCallKit && $0.state == .ringing && !answering.contains($0.id) && system.ringsInApp($0.id) } }

    /// Whether this call rings, and the other one can be put on hold for it.
    func canAnswerHolding(_ call: Call) -> Bool { call.isInCallKit && call.state == .ringing && canHoldOther(for: call) }

    /// Of two calls of this iPhone one talks, and the other can be taken back for it.
    var canSwap: Bool {
        let here = calls.filter(\.isCarried)
        return here.count == 2 && holdWishes.isEmpty && here.contains { $0.state == .active } && here.contains { $0.state == .holding && $0.hold == .ready }
    }

    func canHold(_ call: Call) -> Bool {
        call.isCarried && call.hold == .ready && !call.isEnding && !call.isMoving && holdWishes[call.id] == nil
            && (call.state == .active ? !calls.contains { $0.id != call.id && $0.state == .holding } : call.state == .holding)
    }

    func isSwitching(_ call: Call) -> Bool { holdWishes[call.id] != nil }

    /// Puts it on hold or takes it back; with another one that talks, they are swapped.
    func setHeld(_ id: UUID, _ isHeld: Bool) {
        guard let call = call(id), canHold(call) else { return onProblem(call(id)?.hold == .notAvailable ? .holdNotAvailable : .holdFailed) }
        let other = isHeld ? nil : calls.first { $0.id != id && $0.isCarried && $0.state == .active }
        askHolds((other.map { [($0.id, true)] } ?? []) + [(id, isHeld)])
    }

    func swap() {
        guard canSwap, let held = calls.first(where: { $0.isCarried && $0.state == .holding }) else { return }
        setHeld(held.id, false)
    }

    private func askHolds(_ holds: [(id: UUID, isHeld: Bool)]) {
        ownHolds.formUnion(holds.map(\.id))
        Task {
            do {
                try await system.request(holds.map { .held($0.id, $0.isHeld) })
            } catch {
                onProblem(.system)
            }
            ownHolds.subtract(holds.map(\.id))
        }
    }

    /// The call that rings takes the place of the other one, which is put on hold or ended.
    func answer(_ id: UUID, holding: Bool) {
        guard let call = call(id), call.isInCallKit, call.state == .ringing else { return }
        let others = calls.filter { $0.id != id && $0.isCarried && $0.state != .holding }
        guard !holding || canHoldOther(for: call) else { return onProblem(.holdFailed) }
        ownHolds.formUnion(others.map(\.id))
        Task {
            do {
                try await system.request(others.map { holding ? .held($0.id, true) : .end($0.id) } + [.answer(id)])
            } catch {
                onProblem(.system)
            }
            ownHolds.subtract(others.map(\.id))
        }
    }

    /// Everything that the system asked for in one go is here.
    private func settleSoon() {
        later(timing.together) { [weak self] in self?.settle() }
    }

    private func settle() {
        let waiting = calls.filter { answering.contains($0.id) && $0.state == .ringing }
        waiting.forEach { sendAnswer($0.id) }
        if let back = holdWishes.first(where: { !$0.value.isHeld })?.key {
            // The other one goes on hold with it.
            sendHold(back, false)
        } else if waiting.isEmpty, let away = holdWishes.first?.key {
            sendHold(away, true)
        }
    }

    private func sendHold(_ id: UUID, _ isHeld: Bool) {
        guard let callID = call(id)?.callID, holdWishes[id]?.isHeld == isHeld else { return }
        let request = Request(kind: .hold, id: id)
        guard requests.insert(request).inserted else { return }
        Task {
            defer {
                requests.remove(request)
                changed()
            }
            do {
                try await send {
                    $0.holdCall.callID = callID
                    $0.holdCall.held = isHeld
                }
            } catch LinkError.remote(.notFound) {
                finish(id, .remoteEnded)
            } catch LinkError.remote(.internal) {
                later(timing.tryAgain) { self.sendHold(id, isHeld) }
            } catch LinkError.remote(let code) {
                failHolds()
                onProblem(code == .permissionDenied ? .holdNotAvailable : Self.problem(code, else: .holdFailed))
            } catch {
                // The phone may have done it: its state tells, or the deadline passes.
            }
        }
    }

    private func holdDone(_ id: UUID) {
        guard let wish = holdWishes.removeValue(forKey: id), let index = index(id) else { return }
        cancel(.hold, id)
        calls[index].isHeldInSystem = wish.isHeld
        wish.action.fulfill()
    }

    private func dropHold(_ id: UUID) {
        holdWishes.removeValue(forKey: id)?.action.fail()
        cancel(.hold, id)
        heldForOther.remove(id)
    }

    /// Everything stays as it was.
    private func failHolds() {
        for id in holdWishes.keys { dropHold(id) }
    }

    /// The system offers to hold a call only if the phone can.
    private func tellHoldable() {
        for index in calls.indices where calls[index].isInCallKit && calls[index].isHoldableInSystem != calls[index].mayBeHeldInSystem {
            calls[index].isHoldableInSystem.toggle()
            system.allowHolding(calls[index].id, calls[index].isHoldableInSystem)
        }
    }

    private func isShownWrong(_ call: Call) -> Bool {
        call.isInCallKit && !call.isEnding && holdWishes[call.id] == nil && (call.state == .active || call.state == .holding)
            && call.isHeldInSystem != (call.state == .holding)
    }

    /// It was put on hold or taken back on the Android phone, or by it: the system is told. Both calls of a swap come in a moment.
    private func tellHolds() {
        guard !isTellingHolds, calls.contains(where: isShownWrong) else { return }
        isTellingHolds = true
        later(timing.together) { [weak self] in
            guard let self else { return }
            isTellingHolds = false
            let wrong = calls.filter(isShownWrong).sorted { $0.state == .holding && $1.state != .holding }
            guard !wrong.isEmpty else { return }
            // A refusal changes nothing: the sound goes by the phone.
            Task { try? await self.system.request(wrong.map { .held($0.id, $0.state == .holding) }) }
        }
    }

    // MARK: - Moving (calls.md, Going on with a call on the other phone)

    /// The user goes on with the call on the Android phone. The call itself is not touched.
    func giveToPhone(_ id: UUID) {
        guard let index = index(id), calls[index].isInCallKit, let callID = calls[index].callID, calls[index].state != .ringing,
              !calls[index].isMoving, !calls[index].isEnding else { return }
        calls[index].isMoving = true
        changed()
        Task {
            defer { changed() }
            do {
                try await send(within: timing.move) {
                    $0.moveCall.callID = callID
                    $0.moveCall.target = .phone
                }
            } catch LinkError.remote(.unsupported) {
                // An older phone takes the sound back by itself when there is none here.
                if call(id)?.isMuted == true {
                    try? await send(within: timing.move) {
                        $0.setMuted.callID = callID
                        $0.setMuted.muted = false
                    }
                }
            } catch {
                guard let index = self.index(id) else { return }
                calls[index].isMoving = false
                if calls[index].isInCallKit { onProblem(.moveFailed) }
                return
            }
            handedOver(id)
        }
    }

    private func handedOver(_ id: UUID) {
        guard let index = index(id), let callID = calls[index].callID, !calls[index].isEnding else { return }
        calls[index].isMoving = false
        calls[index].isOnPhone = true
        calls[index].isMuted = false
        muting.remove(id)
        guard calls[index].isInCallKit else { return }
        // Without EndCall: it goes on there.
        detach(id, .answeredElsewhere)
        onHandedOver(callID)
    }

    /// Whether a call of the Android phone may be taken here. Never one with an emergency number.
    func canTake(_ call: Call) -> Bool {
        !call.isInCallKit && call.callID != nil && call.state != .ringing && !call.isEnding && !call.isMoving && isConnected
            && !EmergencyNumbers.contains(call.number) && !hasOther(than: call.id)
    }

    /// The user takes it (back) to this iPhone, by a touch in the app.
    func takeHere(_ id: UUID) {
        guard let index = index(id), let callID = calls[index].callID, canTake(calls[index]) else { return onProblem(.moveFailed) }
        calls[index].isMoving = true
        changed()
        Task {
            defer { changed() }
            do {
                try await send(within: timing.move) {
                    $0.moveCall.callID = callID
                    $0.moveCall.target = .remote
                }
            } catch LinkError.remote(.unsupported) {
                // An older phone never knew that it had it.
            } catch {
                guard let index = self.index(id) else { return }
                calls[index].isMoving = false
                return onProblem(.moveFailed)
            }
            guard let index = self.index(id), calls[index].callID == callID else { return }
            calls[index].isMoving = false
            calls[index].isOnPhone = false
            // CallKit has ended the call with the old id.
            let new = UUID()
            calls[index].id = new
            calls[index].isHeldInSystem = false
            calls[index].isHoldableInSystem = false
            taking = new
            do {
                try await system.requestStart(new, number: calls[index].number)
            } catch {
                taking = nil
                // Nobody would carry its sound.
                try? await send(within: timing.move) {
                    $0.moveCall.callID = callID
                    $0.moveCall.target = .phone
                }
                onProblem(.system)
            }
        }
    }

    /// The app is ended: the sound stops at once, and nobody is left to see the calls.
    func terminate() { audio.terminate() }

    private func beginEnding(_ id: UUID) {
        guard let index = index(id) else { return }
        dropHold(id)
        leave(index)
        calls[index].isEnding = true
        calls[index].endFailed = false
        if let answer = answers.removeValue(forKey: id) { answer.fail() }
        answering.remove(id)
        cancel(.answer, id)
        if timers[id]?[.firstState] != nil { expectFirstState(id) }
        sendEnd(id)
        changed()
    }

    // MARK: - Timers

    private func after(_ duration: Duration, _ timer: Timer, _ id: UUID, _ body: @escaping @MainActor () -> Void) {
        cancel(timer, id)
        timers[id, default: [:]][timer] = later(duration, body)
    }

    private func cancel(_ timer: Timer, _ id: UUID) { timers[id]?.removeValue(forKey: timer)?.cancel() }

    @discardableResult
    private func later(_ duration: Duration, _ body: @escaping @MainActor () -> Void) -> Task<Void, Never> {
        Task {
            try? await Task.sleep(for: duration)
            if !Task.isCancelled { body() }
        }
    }
}

extension CallCenter.Hold {
    init(_ hold: SBCallState.Hold) {
        self = switch hold {
        case .notAvailable: .notAvailable
        case .notNow: .notNow
        case .ready: .ready
        default: .unknown
        }
    }
}

extension CallCenter: CallSystemDelegate {
    func performStart(_ id: UUID, number: String, _ action: any CallAction) {
        let cleaned = AddressMatcher.cleaned(number)
        if id == taking {
            taking = nil
            // Ended meanwhile. Never a new call to that number.
            guard let index = index(id) else {
                action.fail()
                return system.reportEnded(id, .remoteEnded)
            }
            audio.prepareSession()
            calls[index].isInCallKit = true
            action.fulfill()
            system.update(id, number: calls[index].number.isEmpty ? nil : calls[index].number, name: contactName(calls[index].number))
            if calls[index].state == .dialing { system.reportConnecting(id) } else { system.reportConnected(id) }
            return changed()
        }
        guard index(id) == nil, EmergencyNumbers.problem(with: number) == nil else {
            chosenSubscription[id] = nil
            action.fail()
            // Not for a repeated action: that call lives.
            if index(id) == nil { system.reportEnded(id, .failed) }
            return
        }
        let subscription = chosenSubscription.removeValue(forKey: id) ?? 0
        audio.prepareSession()
        calls.append(Call(id: id, number: cleaned, subscriptionID: subscription, isIncoming: false, state: .dialing, isInCallKit: true))
        action.fulfill()
        changed()
        Task {
            await transmit(id, number: cleaned, subscriptionID: subscription)
            changed()
        }
    }

    func performAnswer(_ id: UUID, _ action: any CallAction) {
        guard let call = call(id), call.isInCallKit else {
            action.fail()
            system.reportEnded(id, .failed)
            return
        }
        guard call.state == .ringing else {
            // Answered here already.
            return action.fulfill()
        }
        let mustWait = hasOther(than: id)
        guard !hasOther(than: id, includingEnding: false) || canHoldOther(for: call) else {
            // Not while another call is in the way. It goes on ringing on the Android phone.
            action.fail()
            detach(id, .failed)
            return
        }
        audio.prepareSession()
        answers.updateValue(action, forKey: id)?.fail()
        answering.insert(id)
        after(timing.answer, .answer, id) { [weak self] in self?.answerTimedOut(id) }
        // Whether the other one ends or goes on hold may come in the same moment.
        if mustWait { settleSoon() } else { sendAnswer(id) }
        changed()
    }

    private func answerTimedOut(_ id: UUID) {
        guard answering.contains(id) else { return }
        failHolds()
        detach(id, .failed)
        onProblem(.answerFailed)
    }

    func performEnd(_ id: UUID, _ action: any CallAction) {
        // At once, also when the phone cannot be reached: the system must not keep it on the screen.
        action.fulfill()
        beginEnding(id)
    }

    func performHeld(_ id: UUID, _ isHeld: Bool, _ action: any CallAction) {
        guard let index = index(id), calls[index].isInCallKit else { return action.fail() }
        if !isHeld {
            heldForOther.remove(id)
            audio.prepareSession()
        }
        guard (calls[index].state == .holding) != isHeld else {
            // As the phone says; or the user changed his mind before anything was done.
            dropHold(id)
            calls[index].isHeldInSystem = isHeld
            action.fulfill()
            return changed()
        }
        guard calls[index].callID != nil, calls[index].state == .active || calls[index].state == .holding, !calls[index].isEnding else { return action.fail() }
        if isHeld, hasOtherCall, !ownHolds.contains(id) { heldForOther.insert(id) }
        holdWishes.updateValue(HoldWish(isHeld: isHeld, action: action), forKey: id)?.action.fail()
        after(timing.answer, .hold, id) { [weak self] in
            self?.failHolds()
            self?.changed()
            self?.onProblem(.holdFailed)
        }
        // Silent at once; heard again when the phone says so.
        settleSoon()
        changed()
    }

    func otherCallsChanged(_ hasOther: Bool) {
        hasOtherCall = hasOther
        guard !hasOther, !heldForOther.isEmpty else { return }
        later(timing.resume) { [weak self] in self?.resumeAfterOther() }
    }

    /// iOS held it for a call of its own, which is over. Never one that the user put on hold.
    private func resumeAfterOther() {
        guard !hasOtherCall else { return }
        let candidates = heldForOther
        heldForOther = []
        guard !calls.contains(where: { $0.isCarried && $0.state != .holding }),
              let call = calls.first(where: { candidates.contains($0.id) && $0.state == .holding && holdWishes[$0.id] == nil }) else { return }
        askHolds([(call.id, false)])
    }

    func performMute(_ id: UUID, _ isMuted: Bool, _ action: any CallAction) {
        // Silent at once; heard again only when the phone agreed. If it does not, everything is as it was, and CallKit shows that.
        if isMuted { muting.insert(id) } else { muting.remove(id) }
        updateAudio()
        control(id, action) { $0.setMuted.callID = $1; $0.setMuted.muted = isMuted } then: { [weak self] in
            if let index = self?.index(id) { self?.calls[index].isMuted = isMuted }
        } finally: { [weak self] in
            if isMuted { self?.muting.remove(id) }
        }
    }

    func performTones(_ id: UUID, _ digits: String, _ action: any CallAction) {
        control(id, action) { $0.sendDtmf.callID = $1; $0.sendDtmf.digits = digits } then: {}
    }

    private func control(
        _ id: UUID, _ action: any CallAction, _ fill: @escaping (inout SBEnvelope, String) -> Void, then done: @escaping () -> Void,
        finally: @escaping () -> Void = {}
    ) {
        guard let callID = call(id)?.callID else {
            finally()
            return action.fail()
        }
        Task {
            defer {
                finally()
                changed()
            }
            do {
                try await send { fill(&$0, callID) }
                done()
                action.fulfill()
            } catch {
                action.fail()
                if call(id) != nil { onProblem(.controlFailed) }
            }
        }
    }

    func timedOut(_ action: any CallAction, call id: UUID?) {
        action.fail()
        if let id { answerTimedOut(id) }
    }

    func audioActivated() { audio.sessionActivated() }
    func audioDeactivated() { audio.sessionDeactivated() }

    func systemDidReset() {
        audio.sessionDeactivated()
        for action in answers.values { action.fail() }
        answers = [:]
        answering = []
        failHolds()
        for index in calls.indices { leave(index) }
        // A call that only the system and this iPhone knew.
        for call in calls where call.callID == nil { finish(call.id, .failed) }
        changed()
    }
}
