import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// What CallKit would show. `shown` must be empty when every call is over: anything left is a ghost call.
@MainActor
final class FakeCallSystem: CallSystem {
    final class Action: CallAction {
        private(set) var result: Bool?
        private(set) var finishes = 0
        var onResult: () -> Void = {}
        func fulfill() { finish(true) }
        func fail() { finish(false) }
        private func finish(_ value: Bool) {
            result = value
            finishes += 1
            onResult()
        }
    }

    enum Event: Equatable { case incoming(String?), update(String?), connecting, connected, ended(CallEndReason), start(String) }

    weak var delegate: (any CallSystemDelegate)?
    private(set) var shown: Set<UUID> = []
    private(set) var events: [Event] = []
    private(set) var ids: [UUID] = []
    private(set) var reportedAt: ContinuousClock.Instant?
    var refuses = false
    /// CallKit is not there for this app.
    var isUnusable = false
    var startError: (any Error)?
    var endError: (any Error)?

    var reasons: [CallEndReason] { events.compactMap { if case .ended(let reason) = $0 { reason } else { nil } } }

    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void) {
        reportedAt = .now
        events.append(.incoming(number))
        names[id] = name
        ids.append(id)
        if refuses { Task { refused() } } else { shown.insert(id) }
    }
    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void, unusable: @escaping @MainActor () -> Void) {
        if isUnusable { Task { unusable() } } else { reportIncoming(id, number: number, name: name, refused: refused) }
    }
    private(set) var names: [UUID: String] = [:]
    func update(_ id: UUID, number: String?, name: String?) {
        names[id] = name
        events.append(.update(number))
    }
    func reportConnecting(_ id: UUID) { events.append(.connecting) }
    func reportConnected(_ id: UUID) { events.append(.connected) }
    func reportEnded(_ id: UUID, _ reason: CallEndReason) {
        if shown.remove(id) != nil { events.append(.ended(reason)) }
    }
    func requestStart(_ id: UUID, number: String) async throws {
        if let startError { throw startError }
        shown.insert(id)
        ids.append(id)
        events.append(.start(number))
        let action = Action()
        delegate?.performStart(id, number: number, action)
        if action.result != true { shown.remove(id) }
    }
    func requestEnd(_ id: UUID) async throws {
        if let endError { throw endError }
        hangUp(id)
    }
    private(set) var holdable: Set<UUID> = []
    private(set) var held: Set<UUID> = []
    private(set) var wishes: [[CallWish]] = []
    var requestError: (any Error)?
    func allowHolding(_ id: UUID, _ isAllowed: Bool) {
        if isAllowed { holdable.insert(id) } else { holdable.remove(id) }
    }
    func request(_ wishes: [CallWish]) async throws {
        self.wishes.append(wishes)
        if let requestError { throw requestError }
        for wish in wishes {
            switch wish {
            case .held(let id, let isHeld): hold(id, isHeld)
            case .answer(let id): answer(id)
            case .end(let id): hangUp(id)
            }
        }
    }
    func requestMute(_ id: UUID, _ isMuted: Bool) async throws { delegate?.performMute(id, isMuted, Action()) }
    func requestTones(_ id: UUID, _ digits: String) async throws { delegate?.performTones(id, digits, Action()) }

    // The user in the system's interface.

    @discardableResult
    func answer(_ id: UUID) -> Action {
        let action = Action()
        delegate?.performAnswer(id, action)
        return action
    }
    @discardableResult
    func hold(_ id: UUID, _ isHeld: Bool) -> Action {
        let action = Action()
        action.onResult = { [weak self] in
            guard action.result == true else { return }
            if isHeld { self?.held.insert(id) } else { self?.held.remove(id) }
        }
        delegate?.performHeld(id, isHeld, action)
        return action
    }
    @discardableResult
    func hangUp(_ id: UUID) -> Action {
        let action = Action()
        delegate?.performEnd(id, action)
        if action.result == true { shown.remove(id) }
        return action
    }
}

@MainActor
final class FakeRunTime: RunTime {
    private(set) var expire: (@MainActor () -> Void)?
    func hold(_ expired: @escaping @MainActor () -> Void) { if expire == nil { expire = expired } }
    func release() { expire = nil }
}

extension FakeLink {
    func call(_ sequence: UInt64, _ state: SBCallState.State, _ id: String = "c", incoming: Bool = true, number: String = "+15550100", client: String = "", reason: SBCallState.EndReason = .unspecified, session: UInt64 = 1, onPhone: Bool = false, hold: SBCallState.Hold = .unspecified, owner: SBCallState.Owner = .unspecified) {
        tell(session: session) {
            $0.callState = Self.callState(sequence, state, id, incoming: incoming, number: number, client: client, reason: reason)
            $0.callState.onPhone = onPhone
            $0.callState.hold = hold
            $0.callState.owner = owner
        }
    }
    func snapshot(session: UInt64, _ calls: [SBCallState] = []) {
        tell(session: session) {
            $0.callSnapshot = SBCallSnapshot()
            $0.callSnapshot.calls = calls
        }
    }
    static func callState(_ sequence: UInt64, _ state: SBCallState.State, _ id: String = "c", incoming: Bool = true, number: String = "+15550100", client: String = "", reason: SBCallState.EndReason = .unspecified) -> SBCallState {
        var call = SBCallState()
        call.callID = id
        call.state = state
        call.sequence = sequence
        call.incoming = incoming
        call.address = number
        call.clientCallID = client
        call.endReason = reason
        call.subscriptionID = 1
        return call
    }
    /// The call requests, by name.
    var callRequests: [String] {
        requests.compactMap {
            switch $0.payload {
            case .answerCall(let request): "answer \(request.callID)\(request.holdOthers ? " holding" : "")"
            case .rejectCall(let request): "reject \(request.callID)"
            case .endCall(let request): "end \(request.callID)"
            case .placeCall(let request): "place \(request.address)"
            case .setMuted(let request): "mute \(request.muted)"
            case .moveCall(let request): "move \(request.target == .phone ? "phone" : "here") \(request.callID)"
            case .sendDtmf(let request): "tones \(request.callID) \(request.digits)"
            case .holdCall(let request): "\(request.held ? "hold" : "back") \(request.callID)"
            default: nil
            }
        }
    }
    var placed: [SBPlaceCall] { requests.compactMap { if case .placeCall(let place) = $0.payload { place } else { nil } } }
}
