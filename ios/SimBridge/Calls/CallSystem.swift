import Foundation

/// Why CallKit is told that a call is over.
nonisolated enum CallEndReason: Sendable, Equatable {
    case failed, remoteEnded, unanswered, answeredElsewhere, declinedElsewhere
}

/// What the user did in the system's call interface. Exactly one of the two is called, once.
protocol CallAction: AnyObject {
    func fulfill()
    func fail()
}

/// The system asks; on the main thread, in order.
protocol CallSystemDelegate: AnyObject {
    func performStart(_ id: UUID, number: String, _ action: any CallAction)
    func performAnswer(_ id: UUID, _ action: any CallAction)
    func performEnd(_ id: UUID, _ action: any CallAction)
    func performHeld(_ id: UUID, _ isHeld: Bool, _ action: any CallAction)
    func performMute(_ id: UUID, _ isMuted: Bool, _ action: any CallAction)
    func performTones(_ id: UUID, _ digits: String, _ action: any CallAction)
    /// The system gave up waiting for the action.
    func timedOut(_ action: any CallAction, call: UUID?)
    /// The system gave the audio session to this app, or took it back.
    func audioActivated()
    func audioDeactivated()
    /// There is a call that is not of this app (this iPhone's own SIM, another app), or none any more.
    func otherCallsChanged(_ hasOther: Bool)
    /// The system dropped every call.
    func systemDidReset()
}

/// What the app asks of the system's call interface, several together when they belong together.
nonisolated enum CallWish: Sendable, Equatable {
    case held(UUID, Bool), answer(UUID), end(UUID)

    var id: UUID {
        switch self {
        case .held(let id, _), .answer(let id), .end(let id): id
        }
    }
}

/// The system's call interface. `CallKitSystem` is the real one; tests use a fake.
protocol CallSystem: AnyObject {
    var delegate: (any CallSystemDelegate)? { get set }
    /// `number` is nil when it is withheld, `name` when nobody is known by it. `refused` runs if the system does not show the call (Do Not Disturb, limits).
    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void)
    func update(_ id: UUID, number: String?, name: String?)
    func reportConnecting(_ id: UUID)
    func reportConnected(_ id: UUID)
    /// Harmless for a call the system does not know.
    func reportEnded(_ id: UUID, _ reason: CallEndReason)
    func requestStart(_ id: UUID, number: String) async throws
    func requestEnd(_ id: UUID) async throws
    /// Whether the system may put it on hold, and so offer to hold it and answer another one. Not until it is said.
    func allowHolding(_ id: UUID, _ isAllowed: Bool)
    /// All of them or none. They come back one by one through the delegate.
    func request(_ wishes: [CallWish]) async throws
    func requestMute(_ id: UUID, _ isMuted: Bool) async throws
    func requestTones(_ id: UUID, _ digits: String) async throws
    /// The same as `reportIncoming`; `unusable` runs instead of `refused` if the system cannot show calls of this app at all.
    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void, unusable: @escaping @MainActor () -> Void)
    /// It rings in this app: no screen of the system shows it.
    func ringsInApp(_ id: UUID) -> Bool
}

extension CallSystem {
    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void, unusable: @escaping @MainActor () -> Void) {
        reportIncoming(id, number: number, name: name, refused: refused)
    }

    func ringsInApp(_ id: UUID) -> Bool { false }
}

/// Time to run in the background.
protocol RunTime: AnyObject {
    /// `expired` runs when iOS is about to stop the app. Beginning again while it runs changes nothing.
    func hold(_ expired: @escaping @MainActor () -> Void)
    func release()
}
