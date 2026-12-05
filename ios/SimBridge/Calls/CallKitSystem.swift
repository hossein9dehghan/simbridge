import AVFAudio
import CallKit
import UIKit

/// CallKit. Every callback arrives on the main thread: the delegate queue is the main queue, and completion handlers,
/// which come on any thread, hop there first.
///
/// The audio session is CallKit's: the app only hears when it is active (`CallAudio`).
final class CallKitSystem: NSObject, CallSystem {
    weak var delegate: (any CallSystemDelegate)?
    private let provider: CXProvider
    private let controller = CXCallController(queue: .main)
    /// Calls that the system may put on hold.
    private var holdable: Set<UUID> = []
    /// Every call of this app in this process: the others are somebody else's.
    private var own: Set<UUID> = []
    private var hasOther = false
    private static let reportedKey = "callKitCalls"
    /// Ids only. What a process that crashed left behind is ended at the next launch.
    private var reported: Set<UUID> = [] {
        didSet { if reported != oldValue { UserDefaults.standard.set(reported.map(\.uuidString), forKey: Self.reportedKey) } }
    }

    override init() {
        let configuration = CXProviderConfiguration()
        configuration.supportsVideo = false
        // A second call can be shown, answered while the first is on hold, and rejected.
        configuration.maximumCallGroups = 2
        configuration.maximumCallsPerCallGroup = 1
        configuration.supportedHandleTypes = [.phoneNumber]
        configuration.includesCallsInRecents = true
        provider = CXProvider(configuration: configuration)
        super.init()
        provider.setDelegate(self, queue: .main)
        controller.callObserver.setDelegate(self, queue: .main)
        for id in (UserDefaults.standard.stringArray(forKey: Self.reportedKey) ?? []).compactMap(UUID.init(uuidString:)) {
            provider.reportCall(with: id, endedAt: nil, reason: .failed)
        }
        UserDefaults.standard.removeObject(forKey: Self.reportedKey)
    }

    private func update(_ id: UUID, number: String?, name: String?) -> CXCallUpdate {
        let update = CXCallUpdate()
        if let number {
            // Without a name from the Android phone the system adds the one from this iPhone's contacts.
            update.remoteHandle = CXHandle(type: .phoneNumber, value: number)
            update.localizedCallerName = name
        } else {
            update.localizedCallerName = String(localized: "Unknown")
        }
        update.hasVideo = false
        update.supportsHolding = holdable.contains(id)
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = true
        return update
    }

    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void) {
        reportIncoming(id, number: number, name: name, refused: refused, unusable: refused)
    }

    func reportIncoming(_ id: UUID, number: String?, name: String?, refused: @escaping @MainActor () -> Void, unusable: @escaping @MainActor () -> Void) {
        own.insert(id)
        // First, before anything else.
        provider.reportNewIncomingCall(with: id, update: update(id, number: number, name: name)) { @Sendable error in
            let failed = error != nil
            let isUnusable = (error as? CXErrorCodeIncomingCallError).map { $0.code == .unknown || $0.code == .unentitled } ?? failed
            Task { @MainActor in
                // A call that was over before CallKit had taken it in may still appear for a moment: end it again.
                let isOver = !self.reported.contains(id)
                if failed || isOver { self.reportEnded(id, .unanswered) }
                if failed { if isUnusable, !isOver { unusable() } else { refused() } }
            }
        }
        reported.insert(id)
    }

    func update(_ id: UUID, number: String?, name: String?) { provider.reportCall(with: id, updated: update(id, number: number, name: name)) }

    func allowHolding(_ id: UUID, _ isAllowed: Bool) {
        if isAllowed { holdable.insert(id) } else { holdable.remove(id) }
        let update = CXCallUpdate()
        update.supportsHolding = isAllowed
        provider.reportCall(with: id, updated: update)
    }
    func reportConnecting(_ id: UUID) { provider.reportOutgoingCall(with: id, startedConnectingAt: nil) }
    func reportConnected(_ id: UUID) { provider.reportOutgoingCall(with: id, connectedAt: nil) }

    func reportEnded(_ id: UUID, _ reason: CallEndReason) {
        let system: CXCallEndedReason = switch reason {
        case .failed: .failed
        case .remoteEnded: .remoteEnded
        case .unanswered: .unanswered
        case .answeredElsewhere: .answeredElsewhere
        case .declinedElsewhere: .declinedElsewhere
        }
        provider.reportCall(with: id, endedAt: nil, reason: system)
        holdable.remove(id)
        reported.remove(id)
    }

    func requestStart(_ id: UUID, number: String) async throws {
        // A call that is taken from the Android phone may have no number.
        let handle = number.isEmpty ? CXHandle(type: .generic, value: String(localized: "Unknown")) : CXHandle(type: .phoneNumber, value: number)
        own.insert(id)
        try await request(CXStartCallAction(call: id, handle: handle))
    }
    func requestEnd(_ id: UUID) async throws { try await request(CXEndCallAction(call: id)) }
    func requestMute(_ id: UUID, _ isMuted: Bool) async throws { try await request(CXSetMutedCallAction(call: id, muted: isMuted)) }
    func requestTones(_ id: UUID, _ digits: String) async throws {
        try await request(CXPlayDTMFCallAction(call: id, digits: digits, type: .singleTone))
    }

    func request(_ wishes: [CallWish]) async throws {
        try await request(CXTransaction(actions: wishes.map {
            switch $0 {
            case .held(let id, let isHeld): CXSetHeldCallAction(call: id, onHold: isHeld)
            case .answer(let id): CXAnswerCallAction(call: id)
            case .end(let id): CXEndCallAction(call: id)
            }
        }))
    }

    private func request(_ action: CXAction) async throws { try await request(CXTransaction(action: action)) }

    private func request(_ transaction: CXTransaction) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
            controller.request(transaction) { @Sendable error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            }
        }
    }
}

/// Finishes a CallKit action at most once.
final class CallKitAction: CallAction {
    private var action: CXAction?
    init(_ action: CXAction) { self.action = action }
    func fulfill() { action?.fulfill(); action = nil }
    func fail() { action?.fail(); action = nil }
}

extension CallKitSystem: CXProviderDelegate {
    /// Synchronous: actions of one transaction (end and answer) must be handled in order.
    private nonisolated func onMain(_ action: CXAction, _ body: @MainActor (CallKitSystem, CallKitAction) -> Void) {
        nonisolated(unsafe) let action = action
        MainActor.assumeIsolated { body(self, CallKitAction(action)) }
    }

    nonisolated func providerDidReset(_ provider: CXProvider) {
        MainActor.assumeIsolated {
            reported = []
            delegate?.systemDidReset()
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        let id = action.callUUID, number = action.handle.value
        onMain(action) { system, action in
            system.reported.insert(id)
            if let delegate = system.delegate { delegate.performStart(id, number: number, action) } else { action.fail() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        let id = action.callUUID
        onMain(action) { system, action in
            if let delegate = system.delegate { delegate.performAnswer(id, action) } else { action.fail() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let id = action.callUUID
        onMain(action) { system, action in
            system.reported.remove(id)
            if let delegate = system.delegate { delegate.performEnd(id, action) } else { action.fulfill() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        let id = action.callUUID, isHeld = action.isOnHold
        onMain(action) { system, action in
            if let delegate = system.delegate { delegate.performHeld(id, isHeld, action) } else { action.fail() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        let id = action.callUUID, isMuted = action.isMuted
        onMain(action) { system, action in
            if let delegate = system.delegate { delegate.performMute(id, isMuted, action) } else { action.fail() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        let id = action.callUUID, digits = action.digits
        onMain(action) { system, action in
            if let delegate = system.delegate { delegate.performTones(id, digits, action) } else { action.fail() }
        }
    }

    nonisolated func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        MainActor.assumeIsolated { delegate?.audioActivated() }
    }

    nonisolated func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        MainActor.assumeIsolated { delegate?.audioDeactivated() }
    }

    nonisolated func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        let id = (action as? CXCallAction)?.callUUID
        onMain(action) { system, action in system.delegate?.timedOut(action, call: id) }
    }
}

extension CallKitSystem: CXCallObserverDelegate {
    nonisolated func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        let live = Set(callObserver.calls.filter { !$0.hasEnded }.map(\.uuid))
        MainActor.assumeIsolated {
            let has = !live.subtracting(own).isEmpty
            guard has != hasOther else { return }
            hasOther = has
            delegate?.otherCallsChanged(has)
        }
    }
}

/// `UIApplication.beginBackgroundTask`, one at a time.
final class BackgroundRunTime: RunTime {
    private var task = UIBackgroundTaskIdentifier.invalid

    func hold(_ expired: @escaping @MainActor () -> Void) {
        guard task == .invalid else { return }
        task = UIApplication.shared.beginBackgroundTask(withName: "call") { [weak self] in
            expired()
            self?.release()
        }
    }

    func release() {
        guard task != .invalid else { return }
        let ended = task
        task = .invalid
        UIApplication.shared.endBackgroundTask(ended)
    }
}
