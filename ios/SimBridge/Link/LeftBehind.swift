import CryptoKit
import Foundation
import Network
import SimBridgeLink

/// When the alert may come. Switches only.
nonisolated struct LeftBehindSettings: Sendable, Equatable {
    static let onKey = "leftBehindAlert"
    static let minutesKey = "leftBehindMinutes"
    static let wifiKey = "leftBehindQuietOnWifi"
    static let nightKey = "leftBehindQuietAtNight"
    static let nightFromKey = "leftBehindNightFrom"
    static let nightToKey = "leftBehindNightTo"

    static let choices = [5, 10, 20, 30, 60]
    static let defaultMinutes = 10
    static let defaultNightFrom = 22 * 60
    static let defaultNightTo = 7 * 60

    var isOn = true
    var minutes = defaultMinutes
    /// On a Wi-Fi where both phones have been together.
    var isQuietOnWifi = true
    var isQuietAtNight = false
    /// Minutes of the day.
    var nightFrom = defaultNightFrom
    var nightTo = defaultNightTo

    init() {}

    init(_ defaults: UserDefaults) {
        func value<T>(_ key: String, _ standard: T) -> T { defaults.object(forKey: key) as? T ?? standard }
        isOn = value(Self.onKey, true)
        minutes = min(max(value(Self.minutesKey, Self.defaultMinutes), 1), 24 * 60)
        isQuietOnWifi = value(Self.wifiKey, true)
        isQuietAtNight = value(Self.nightKey, false)
        nightFrom = value(Self.nightFromKey, Self.defaultNightFrom)
        nightTo = value(Self.nightToKey, Self.defaultNightTo)
    }

    /// Not in the night, if that is wished: then at its end.
    func allowed(_ date: Date, _ calendar: Calendar) -> Date {
        guard isQuietAtNight, nightFrom != nightTo else { return date }
        let parts = calendar.dateComponents([.hour, .minute], from: date)
        let minute = (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
        let isNight = nightFrom < nightTo ? (nightFrom..<nightTo).contains(minute) : minute >= nightFrom || minute < nightTo
        guard isNight else { return date }
        return calendar.nextDate(after: date, matching: DateComponents(hour: nightTo / 60, minute: nightTo % 60), matchingPolicy: .nextTime) ?? date
    }
}

/// Whether this iPhone is on a Wi-Fi where both phones have been together.
protocol FamiliarNetwork: AnyObject {
    var isFamiliar: Bool { get }
    var onChange: () -> Void { get set }
    /// The phone is reached over this Wi-Fi right now.
    func learn()
    func forget()
}

/// Tells once that the Android phone has been away for a while, after it was near (N-11).
///
/// iOS wakes the app when the Bluetooth connection ends, and for nothing after that. So the notification is scheduled at that moment, for later, and taken
/// back when the phone is there again. What nothing can help with: an app that the user swiped away, Bluetooth switched off, and leaving a familiar Wi-Fi
/// while the app sleeps (it is looked at again whenever the app runs, and for half a minute after the loss).
final class LeftBehindWatch {
    private struct State: Codable, Equatable {
        /// Connected since; nil without a connection.
        var nearSince: Date?
        var lostAt: Date?
        /// When it is, or was, told.
        var fireAt: Date?
        /// Has been near since it was told last.
        var isArmed = false
    }

    /// A connection that was shorter does not count as near.
    static let near: TimeInterval = 60
    /// At least so long after it was noticed: a link that comes back in a moment says nothing.
    static let soonest: TimeInterval = 60
    private static let key = "leftBehindState"

    private let notifier: any Notifier
    private let network: any FamiliarNetwork
    private let defaults: UserDefaults
    private let settings: () -> LeftBehindSettings
    private let now: () -> Date
    private let calendar: () -> Calendar
    private let hold: Duration
    private var state: State { didSet { if state != oldValue { defaults.set(try? JSONEncoder().encode(state), forKey: Self.key) } } }
    /// What is known of the link, nil before it has said anything.
    private var status: LinkStatus?
    private var holding: Task<Void, Never>?

    init(
        notifier: any Notifier, network: any FamiliarNetwork, defaults: UserDefaults, settings: @escaping () -> LeftBehindSettings,
        now: @escaping () -> Date = { .now }, calendar: @escaping () -> Calendar = { .current }, hold: Duration = .seconds(25)
    ) {
        self.notifier = notifier
        self.network = network
        self.defaults = defaults
        self.settings = settings
        self.now = now
        self.calendar = calendar
        self.hold = hold
        state = defaults.data(forKey: Self.key).flatMap { try? JSONDecoder().decode(State.self, from: $0) } ?? State()
        network.onChange = { [weak self] in self?.networkChanged() }
    }

    /// Nil: nothing is waiting.
    var isWaiting: Date? { state.fireAt.flatMap { $0 > now() ? $0 : nil } }

    func changed(_ new: LinkStatus) {
        status = new
        if new.isPaired == false { return reset() }
        guard new.isPaired == true else { return }
        if new.transport != nil {
            returned()
            if new.transport == .wifi || new.wifiSession != nil { network.learn() }
        } else if state.nearSince != nil {
            // Also what an earlier process of the app saw last.
            lost()
        } else {
            look()
        }
    }

    /// Whenever the app runs, or the settings were changed.
    func look() {
        guard let lostAt = state.lostAt, status?.transport == nil else { return }
        // Told already: once.
        if let fireAt = state.fireAt, fireAt <= now() { return }
        guard state.isArmed, isPossible else { return withdraw() }
        let settings = settings()
        if settings.isQuietOnWifi, network.isFamiliar { return withdraw() }
        guard state.fireAt == nil else { return }
        let due = max(lostAt.addingTimeInterval(TimeInterval(settings.minutes * 60)), now().addingTimeInterval(Self.soonest))
        let fireAt = settings.allowed(due, calendar())
        state.fireAt = fireAt
        let content = NotificationBuilder.leftBehind(since: lostAt), delay = max(fireAt.timeIntervalSince(now()), 1)
        inOrder { await $0.schedule(content, after: delay) }
    }

    /// The user changed when it may come.
    func settingsChanged() {
        if isWaiting != nil { withdraw() }
        look()
    }

    func reset() {
        network.forget()
        guard state != State() else { return }
        state = State()
        take()
    }

    private func returned() {
        guard state.nearSince == nil else { return }
        if let fireAt = state.fireAt, fireAt <= now() { state.isArmed = false }
        if state.lostAt != nil { take() }
        state.lostAt = nil
        state.fireAt = nil
        state.nearSince = now()
        holding?.cancel()
        holding = nil
    }

    private func lost() {
        guard let since = state.nearSince else { return }
        if now().timeIntervalSince(since) >= Self.near { state.isArmed = true }
        state.nearSince = nil
        state.lostAt = now()
        state.fireAt = nil
        look()
        guard state.isArmed, isPossible, state.fireAt == nil, hold > .zero else { return }
        // Quiet because of the Wi-Fi. Whoever leaves the house loses it a moment after Bluetooth: iOS lets the app run about so long.
        holding?.cancel()
        holding = Task { [hold] in await BackgroundTime.run("away") { try? await Task.sleep(for: hold) } }
    }

    private func networkChanged() {
        if state.lostAt != nil { return look() }
        // It was not known yet which Wi-Fi this is, when the phone was found on it.
        if let status, status.transport == .wifi || status.wifiSession != nil { network.learn() }
    }

    /// Without Bluetooth, or with Wi-Fi only, a lost connection says nothing about where the phone is.
    private var isPossible: Bool {
        guard let status else { return settings().isOn }
        return settings().isOn && status.mode != .wifiOnly && status.bluetooth != .poweredOff && status.bluetooth != .unauthorized && status.bluetooth != .unsupported
    }

    private func withdraw() {
        guard state.fireAt != nil else { return }
        state.fireAt = nil
        take()
    }

    private func take() {
        inOrder { await $0.unschedule(NotificationBuilder.leftBehindIdentifier) }
    }

    private var last: Task<Void, Never>?

    /// Taking back must never overtake scheduling.
    private func inOrder(_ work: @escaping (any Notifier) async -> Void) {
        last = Task { [notifier, last] in
            await last?.value
            await BackgroundTime.run("away") { await work(notifier) }
        }
    }
}

/// Knows a Wi-Fi by its router's address, because the name needs a location permission that this app does not ask for. An IPv6 router has an address of its
/// own; where there is only IPv4, two networks may look alike ("192.168.1.1"). Kept: salted digests of at most 20.
final class RouterNetwork: FamiliarNetwork {
    private static let key = "familiarWifi"
    private static let saltKey = "familiarWifiSalt"
    private static let most = 20

    private let defaults: UserDefaults
    private let monitor = NWPathMonitor(requiredInterfaceType: .wifi)
    private var routers: [String] = []
    var onChange: () -> Void = {}

    init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    /// Once; iOS tells changes only while the app runs.
    func start() {
        monitor.pathUpdateHandler = { [weak self] path in
            let routers = path.status == .satisfied ? path.gateways.compactMap { gateway -> String? in
                if case .hostPort(let host, _) = gateway { "\(host)" } else { nil }
            } : []
            Task { @MainActor in self?.set(routers: routers) }
        }
        monitor.start(queue: DispatchQueue(label: "wifi.familiar"))
    }

    func set(routers new: [String]) {
        let new = Self.telling(new)
        guard new != routers else { return }
        routers = new
        onChange()
    }

    /// The IPv6 ones if there are any.
    static func telling(_ routers: [String]) -> [String] {
        let plain = routers.map { String($0.prefix { $0 != "%" }) }
        let six = plain.filter { $0.contains(":") }
        return Set(six.isEmpty ? plain : six).sorted()
    }

    var isFamiliar: Bool {
        let known = Set(defaults.stringArray(forKey: Self.key) ?? [])
        return routers.contains { known.contains(digest($0)) }
    }

    func learn() {
        var known = defaults.stringArray(forKey: Self.key) ?? []
        let new = routers.map(digest).filter { !known.contains($0) }
        guard !new.isEmpty else { return }
        known = Array((known + new).suffix(Self.most))
        defaults.set(known, forKey: Self.key)
    }

    func forget() {
        defaults.removeObject(forKey: Self.key)
        defaults.removeObject(forKey: Self.saltKey)
    }

    private func digest(_ router: String) -> String {
        let salt = defaults.data(forKey: Self.saltKey) ?? {
            let new = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
            defaults.set(new, forKey: Self.saltKey)
            return new
        }()
        return Data(SHA256.hash(data: salt + Data(router.utf8)).prefix(16)).base64EncodedString()
    }
}

/// None, for tests and the sample.
final class NoFamiliarNetwork: FamiliarNetwork {
    var isFamiliar = false
    var onChange: () -> Void = {}
    func learn() {}
    func forget() {}
}
