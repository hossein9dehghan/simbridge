import AVFAudio
import CallKit

/// Turns the audio session on and off for `InAppCallSystem`; tests use a fake.
protocol CallSession: AnyObject {
    func activate() throws
    func deactivate()
}

final class SystemCallSession: CallSession {
    func activate() throws { try AVAudioSession.sharedInstance().setActive(true) }
    func deactivate() { try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation) }
}

/// Calls without CallKit: the app itself rings (a notification, and a banner when it is open), and owns the audio session.
final class InAppCallSystem: CallSystem {
    private final class Action: CallAction {
        func fulfill() {}
        func fail() {}
    }

    weak var delegate: (any CallSystemDelegate)?
    private let session: any CallSession
    private(set) var ringing: Set<UUID> = []
    /// Answered or placed here.
    private(set) var live: Set<UUID> = []
    private var isActive = false
    /// A call began to ring: nobody else tells the screens.
    var onRinging: () -> Void = {}

    init(session: any CallSession = SystemCallSession()) { self.session = session }

    func knows(_ id: UUID) -> Bool { ringing.contains(id) || live.contains(id) }
    func ringsInApp(_ id: UUID) -> Bool { ringing.contains(id) }

    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void) {
        ringing.insert(id)
        onRinging()
    }

    func update(_ id: UUID, number: String?, name: String?) {}
    func reportConnecting(_ id: UUID) {}
    func reportConnected(_ id: UUID) {}
    func allowHolding(_ id: UUID, _ isAllowed: Bool) {}

    func reportEnded(_ id: UUID, _ reason: CallEndReason) {
        ringing.remove(id)
        live.remove(id)
        letGo()
    }

    func requestStart(_ id: UUID, number: String) async throws {
        live.insert(id)
        delegate?.performStart(id, number: number, Action())
        takeSession()
    }

    func requestEnd(_ id: UUID) async throws {
        ringing.remove(id)
        live.remove(id)
        delegate?.performEnd(id, Action())
        letGo()
    }

    func request(_ wishes: [CallWish]) async throws {
        for wish in wishes {
            switch wish {
            case .held(let id, let isHeld): delegate?.performHeld(id, isHeld, Action())
            case .answer(let id):
                // Over meanwhile.
                guard ringing.remove(id) != nil else { continue }
                live.insert(id)
                delegate?.performAnswer(id, Action())
                takeSession()
            case .end(let id): try await requestEnd(id)
            }
        }
        letGo()
    }

    func requestMute(_ id: UUID, _ isMuted: Bool) async throws { delegate?.performMute(id, isMuted, Action()) }
    func requestTones(_ id: UUID, _ digits: String) async throws { delegate?.performTones(id, digits, Action()) }

    /// Not for a call that was refused in the same moment.
    private func takeSession() {
        guard !live.isEmpty, !isActive, (try? session.activate()) != nil else { return }
        isActive = true
        delegate?.audioActivated()
    }

    private func letGo() {
        guard live.isEmpty, isActive else { return }
        isActive = false
        delegate?.audioDeactivated()
        session.deactivate()
    }
}

/// CallKit, and the app's own way for what CallKit does not take: where it may not be used, or is not there for this app.
final class FallbackCallSystem: CallSystem {
    private let kit: (any CallSystem)?
    private let own: InAppCallSystem

    weak var delegate: (any CallSystemDelegate)? {
        didSet {
            kit?.delegate = delegate
            own.delegate = delegate
        }
    }

    /// - Parameter kit: Nil: no CallKit at all.
    init(kit: (any CallSystem)?, own: InAppCallSystem) {
        self.kit = kit
        self.own = own
    }

    /// Apple takes no app with CallKit in mainland China.
    static func mayUseCallKit(region: Locale.Region?) -> Bool { region != .chinaMainland }

    private func system(_ id: UUID) -> any CallSystem { kit.flatMap { own.knows(id) ? nil : $0 } ?? own }

    func ringsInApp(_ id: UUID) -> Bool { own.ringsInApp(id) }

    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void) {
        guard let kit else { return own.reportIncoming(id, number: number, name: name, refused: refused) }
        kit.reportIncoming(id, number: number, name: name, refused: refused) { [own] in
            own.reportIncoming(id, number: number, name: name, refused: refused)
        }
    }

    func requestStart(_ id: UUID, number: String) async throws {
        guard let kit else { return try await own.requestStart(id, number: number) }
        do {
            try await kit.requestStart(id, number: number)
        } catch let error as CXErrorCodeRequestTransactionError where [.unknown, .unentitled, .unknownCallProvider].contains(error.code) {
            try await own.requestStart(id, number: number)
        }
    }

    /// Wishes that belong together are about calls of one system; if not, each goes to its own.
    func request(_ wishes: [CallWish]) async throws {
        let own = wishes.filter { self.own.knows($0.id) }
        let others = wishes.filter { !self.own.knows($0.id) }
        if let kit, !others.isEmpty { try await kit.request(others) }
        if !own.isEmpty { try await self.own.request(own) }
    }

    func update(_ id: UUID, number: String?, name: String?) { system(id).update(id, number: number, name: name) }
    func reportConnecting(_ id: UUID) { system(id).reportConnecting(id) }
    func reportConnected(_ id: UUID) { system(id).reportConnected(id) }
    func reportEnded(_ id: UUID, _ reason: CallEndReason) { system(id).reportEnded(id, reason) }
    func requestEnd(_ id: UUID) async throws { try await system(id).requestEnd(id) }
    func allowHolding(_ id: UUID, _ isAllowed: Bool) { system(id).allowHolding(id, isAllowed) }
    func requestMute(_ id: UUID, _ isMuted: Bool) async throws { try await system(id).requestMute(id, isMuted) }
    func requestTones(_ id: UUID, _ digits: String) async throws { try await system(id).requestTones(id, digits) }
}
