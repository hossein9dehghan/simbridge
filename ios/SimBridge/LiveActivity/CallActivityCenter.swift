import ActivityKit
import UIKit

/// The system's Live Activities. `SystemActivityHost` is the real one; tests use a fake.
protocol ActivityHost: AnyObject {
    typealias State = CallActivityAttributes.ContentState
    /// One is shown, perhaps left over from an earlier process.
    var isShown: Bool { get }
    /// The user swiped it away, or the system ended it.
    var onDismissed: () -> Void { get set }
    /// False when iOS does not allow it now. It only does while the app is open.
    func start(_ state: State, staleDate: Date) -> Bool
    func update(_ state: State, staleDate: Date)
    func end()
    /// The process ends: not later.
    func endNow()
}

/// Which call the Live Activity is about, and that none is left when the call is over.
final class CallActivityCenter {
    typealias State = CallActivityAttributes.ContentState

    struct Timing: Sendable {
        /// What an earlier process left is kept this long for the phone to say whether the call still lives.
        var adoption: Duration = .seconds(20)
        /// How often a running app says that nothing has changed.
        var refresh: Duration = .seconds(600)
        /// Without any news for this long, the activity says that it may be wrong.
        var trust: TimeInterval = 1800
        /// The same while nothing can wake the app: no connection, or only Wi-Fi in the background.
        var shortTrust: TimeInterval = 60
    }

    private let host: any ActivityHost
    private let timing: Timing
    private let now: () -> Date
    private(set) var shown: State?
    private var dismissedCall: String?
    private var isAdopting: Bool
    private var adoption: Task<Void, Never>?
    private var refreshing: Task<Void, Never>?
    private var wasWakeable = true

    init(host: any ActivityHost, timing: Timing = Timing(), now: @escaping () -> Date = { .now }) {
        self.host = host
        self.timing = timing
        self.now = now
        isAdopting = host.isShown
        host.onDismissed = { [weak self] in
            self?.dismissedCall = self?.shown?.callID
            self?.forget()
        }
        guard isAdopting else { return }
        adoption = Task { [weak self] in
            try? await Task.sleep(for: timing.adoption)
            guard !Task.isCancelled, let self, isAdopting else { return }
            isAdopting = false
            if shown == nil { host.end() }
        }
    }

    /// - Parameter isWakeable: iOS lets the app run when the call changes (open, connected over Bluetooth, or with sound).
    func show(_ wanted: State?, isWakeable: Bool) {
        guard let wanted else {
            dismissedCall = nil
            // Left by an earlier process: the phone has not said anything yet.
            guard !isAdopting else { return }
            if host.isShown { host.end() }
            return forget()
        }
        guard wanted.callID != dismissedCall else { return }
        isAdopting = false
        adoption?.cancel()
        if host.isShown {
            guard wanted != shown || isWakeable != wasWakeable else { return }
            host.update(wanted, staleDate: staleDate(isWakeable))
        } else {
            guard host.start(wanted, staleDate: staleDate(isWakeable)) else { return }
        }
        shown = wanted
        wasWakeable = isWakeable
        guard refreshing == nil else { return }
        refreshing = Task { [weak self, timing] in
            while true {
                try? await Task.sleep(for: timing.refresh)
                guard !Task.isCancelled, let self, let shown else { return }
                host.update(shown, staleDate: staleDate(wasWakeable))
            }
        }
    }

    func terminate() {
        host.endNow()
        forget()
    }

    private func staleDate(_ isWakeable: Bool) -> Date { now().addingTimeInterval(isWakeable ? timing.trust : timing.shortTrust) }

    private func forget() {
        shown = nil
        refreshing?.cancel()
        refreshing = nil
    }
}

extension CallActivityCenter {
    /// What to show. A call of this iPhone comes first; one that only the Android phone handles is shown with its caller.
    /// - Parameter previous: What is shown now. Hanging up takes a call out of CallKit for a moment; that is not news.
    static func state(
        active: ActiveCall?, phoneCalls: [ActiveCall], phoneID: (UUID) -> String?, route: Transport?, showsNames: Bool, previous: State?
    ) -> State? {
        if let active {
            // Until the phone has confirmed it there is no line yet.
            guard let callID = phoneID(active.id) else { return nil }
            let sound: State.Sound? = switch active.audio {
            case .connecting: .connecting
            case .active(let isHeard): isHeard ? .here : .listenOnly
            case .none where active.phase == .dialing: nil
            case .none, .unavailable: .onAndroidPhone
            }
            return State(
                place: .thisPhone, callID: callID, sim: active.sim?.rawValue, phase: .init(active.phase), isLinkLost: active.isLinkLost,
                sound: sound, route: (active.soundRoute ?? route).map { $0 == .wifi ? .wifi : .bluetooth }
            )
        }
        for call in phoneCalls {
            guard let callID = phoneID(call.id) else { continue }
            if call.phase == .ending, !call.endFailed, previous?.callID != callID || previous?.place != .androidPhone { continue }
            let name = call.contact?.name ?? call.number
            return State(
                place: .androidPhone, callID: callID, name: showsNames ? name : "",
                isNumber: showsNames && call.contact == nil && !call.number.isEmpty && !call.number.contains(where: \.isLetter),
                sim: call.sim?.rawValue, phase: .init(call.phase), connectedAt: call.connectedAt, isLinkLost: call.isLinkLost, endFailed: call.endFailed
            )
        }
        return nil
    }
}

extension CallActivityAttributes.ContentState.Phase {
    init(_ phase: ActiveCall.Phase) {
        self = switch phase {
        case .ringing: .ringing
        case .dialing: .dialing
        case .connected: .connected
        case .held: .held
        case .ending: .ending
        }
    }
}

/// ActivityKit, without push. One activity at most; changes reach the system in order.
final class SystemActivityHost: ActivityHost {
    private typealias SystemActivity = Activity<CallActivityAttributes>

    private var activity: SystemActivity?
    private var work: Task<Void, Never>?
    private var watching: Task<Void, Never>?
    var onDismissed: () -> Void = {}
    var isShown: Bool { activity != nil }

    init() {
        let left = SystemActivity.activities
        activity = left.first { $0.activityState == .active || $0.activityState == .stale }
        for id in left.map(\.id) where id != activity?.id { inOrder { await Self.end(id) } }
        if let activity { watch(activity) }
    }

    func start(_ state: State, staleDate: Date) -> Bool {
        // In the background iOS refuses it; coming back to the app tries again.
        guard activity == nil, UIApplication.shared.applicationState != .background, ActivityAuthorizationInfo().areActivitiesEnabled else { return false }
        guard let new = try? SystemActivity.request(
            attributes: CallActivityAttributes(), content: ActivityContent(state: state, staleDate: staleDate), pushType: nil
        ) else { return false }
        activity = new
        watch(new)
        return true
    }

    func update(_ state: State, staleDate: Date) {
        guard let id = activity?.id else { return }
        inOrder { await Self.find(id)?.update(ActivityContent(state: state, staleDate: staleDate)) }
    }

    func end() {
        guard let id = activity?.id else { return }
        activity = nil
        watching?.cancel()
        inOrder { await Self.end(id) }
    }

    func endNow() {
        guard let id = activity?.id else { return }
        activity = nil
        watching?.cancel()
        let done = DispatchSemaphore(value: 0)
        Task.detached {
            await Self.end(id)
            done.signal()
        }
        // The main thread is about to go away with the process.
        _ = done.wait(timeout: .now() + 1)
    }

    // By id: an activity is not Sendable. The main thread may be waiting in `endNow`.
    private nonisolated static func find(_ id: String) -> SystemActivity? { SystemActivity.activities.first { $0.id == id } }
    @concurrent private nonisolated static func end(_ id: String) async { await find(id)?.end(nil, dismissalPolicy: .immediate) }

    /// In the background too, where iOS would stop the app before the system has taken it.
    private func inOrder(_ body: @escaping @Sendable () async -> Void) {
        work = Task { [work] in
            await work?.value
            await BackgroundTime.run("activity") { await body() }
        }
    }

    private func watch(_ activity: SystemActivity) {
        watching?.cancel()
        watching = Task { [weak self] in
            for await state in activity.activityStateUpdates where state == .dismissed || state == .ended {
                guard !Task.isCancelled, let self, self.activity?.id == activity.id else { return }
                self.activity = nil
                return onDismissed()
            }
        }
    }
}
