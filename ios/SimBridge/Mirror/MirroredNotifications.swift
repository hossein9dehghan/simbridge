import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol
import UIKit

/// What chosen apps of the Android phone show there (notifications.md). Read only, off until the user switches it on here too, and kept in
/// memory only. Nothing here logs: not a text, not the name of an app.
@Observable
final class MirroredNotifications {
    /// What the phone says about its own side.
    enum PhoneState: Equatable, Sendable { case unknown, off, notAllowed, on }

    /// The user's choice for one app, on this iPhone.
    enum AppChoice: String, Codable, Sendable, CaseIterable { case notify, listOnly, off }

    struct Item: Identifiable, Equatable, Sendable {
        /// The phone's, opaque.
        let id: String
        var appID: String
        var appName: String
        var title: String
        var text: String
        var date: Date
        /// The phone left title and text out.
        var isHidden: Bool
    }

    static let enabledKey = "mirrorNotifications"
    private static let choicesKey = "mirrorApps"
    static let maximum = 50
    private static let largestIcon = 8 << 10

    private(set) var phoneState = PhoneState.unknown
    /// How many apps were chosen on the Android phone.
    private(set) var apps = 0
    /// Newest first; without those of apps that are off here.
    var items: [Item] { all.filter { choice($0.appName) != .off } }
    private var all: [Item] = []
    private(set) var needsUpdate = false
    private(set) var isEnabled: Bool
    private(set) var choices: [String: AppChoice] = [:]
    /// By the phone's id of the app, for this session.
    private(set) var icons: [String: UIImage] = [:]

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let gate: PullGate
    @ObservationIgnored private let notifier: any Notifier
    @ObservationIgnored private let settings: () -> NotificationSettings
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let store: () async -> MessageStore?
    @ObservationIgnored var isForeground: () -> Bool = { true }
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var posted: Set<String> = []
    @ObservationIgnored private var loadingIcons: Set<String> = []
    @ObservationIgnored private var isLoaded = false

    init(
        link: any LinkService, gate: PullGate, notifier: any Notifier, settings: @escaping () -> NotificationSettings, defaults: UserDefaults,
        store: @escaping () async -> MessageStore?
    ) {
        self.link = link
        self.gate = gate
        self.notifier = notifier
        self.settings = settings
        self.defaults = defaults
        self.store = store
        isEnabled = defaults.bool(forKey: Self.enabledKey)
    }

    /// Names of apps, and what the user chose for them here.
    var knownApps: [String] { Set(all.map(\.appName)).union(choices.keys).sorted { $0.localizedStandardCompare($1) == .orderedAscending } }
    func choice(_ app: String) -> AppChoice { choices[app] ?? .notify }

    func set(_ choice: AppChoice, for app: String) {
        choices[app] = choice == .notify ? nil : choice
        if choice != .notify { for item in all where item.appName == app { clear(item.id) } }
        Task { await save() }
    }

    func setEnabled(_ enabled: Bool) {
        guard enabled != isEnabled else { return }
        isEnabled = enabled
        defaults.set(enabled, forKey: Self.enabledKey)
        if enabled {
            Task { await ask() }
        } else {
            forget()
            Task {
                var envelope = SBEnvelope()
                envelope.mirrorRequest.stop = true
                _ = try? await link.request(envelope)
            }
        }
    }

    // MARK: - The phone

    func connected() {
        icons = [:]
        loadingIcons = []
        guard isEnabled else { return }
        Task { await ask() }
    }

    func ask() async {
        await load()
        guard isEnabled else { return }
        var envelope = SBEnvelope()
        envelope.mirrorRequest = SBMirrorRequest()
        do {
            guard case .mirrorState(let state) = try await link.request(envelope).payload, isEnabled else { return }
            needsUpdate = false
            apply(state, isWhole: true)
        } catch LinkError.remote(.unsupported) {
            needsUpdate = true
        } catch {}
    }

    func receive(_ change: SBMirrorChange, session: UInt64) {
        guard isEnabled, session >= self.session else { return }
        self.session = session
        if change.hasState { apply(change.state, isWhole: false) }
        for key in change.removed.prefix(500) {
            all.removeAll { $0.id == key }
            clear(key)
        }
        for notification in change.posted.prefix(500) {
            guard let item = Item(notification) else { continue }
            let isNew = !all.contains { $0.id == item.id && $0.title == item.title && $0.text == item.text }
            all.removeAll { $0.id == item.id }
            all.append(item)
            if isNew { announce(item) }
        }
        sort()
    }

    private func apply(_ state: SBMirrorState, isWhole: Bool) {
        phoneState = switch state.state {
        case .off: .off
        case .notAllowed: .notAllowed
        case .on: .on
        default: .unknown
        }
        apps = Int(state.apps)
        if isWhole {
            all = state.notifications.compactMap(Item.init)
            // What is gone there is gone here.
            for key in posted where !all.contains(where: { $0.id == key }) { clear(key) }
        } else if phoneState != .on {
            all = []
            for key in posted { clear(key) }
        }
        sort()
    }

    private func sort() {
        all.sort { $0.date > $1.date }
        if all.count > Self.maximum { all.removeLast(all.count - Self.maximum) }
    }

    /// Quietly, and not while the app is open.
    private func announce(_ item: Item) {
        guard !isForeground(), choice(item.appName) == .notify, settings().focus.allowsMirrored else { return }
        posted.insert(item.id)
        Task { await notifier.post(NotificationBuilder.mirrored(item, settings: settings())) }
    }

    private func clear(_ key: String) {
        guard posted.remove(key) != nil else { return }
        Task { await notifier.clear(identifier: NotificationBuilder.mirrorIdentifier(key)) }
    }

    /// PNG, kept for the session.
    func loadIcon(_ appID: String) async {
        guard icons[appID] == nil, !appID.isEmpty, loadingIcons.insert(appID).inserted else { return }
        var pull = SBFilePull()
        pull.appID = appID
        guard let chunk = try? await gate.pull(pull, isWhole: true), chunk.data.count <= Self.largestIcon, let image = await MMSMedia.decode(chunk.data, pixels: 64) else { return }
        icons[appID] = image
    }

    // MARK: - Kept

    private func load() async {
        guard !isLoaded, let store = await store(), !isLoaded else { return }
        isLoaded = true
        choices = (try? await store.value(Self.choicesKey)).flatMap { $0 }.flatMap { try? JSONDecoder().decode([String: AppChoice].self, from: $0) } ?? [:]
    }

    private func save() async {
        guard let store = await store(), let data = try? JSONEncoder().encode(choices) else { return }
        try? await store.setValue(data, Self.choicesKey)
    }

    private func forget() {
        all = []
        icons = [:]
        loadingIcons = []
        phoneState = .unknown
        for key in posted { clear(key) }
    }

    /// The pairing is over.
    func reset() {
        forget()
        choices = [:]
        isLoaded = false
        needsUpdate = false
        guard isEnabled else { return }
        // Another phone is another decision.
        isEnabled = false
        defaults.removeObject(forKey: Self.enabledKey)
        Task { await save() }
    }

    #if DEBUG
    func useSample(_ sample: [Item]) {
        isEnabled = true
        phoneState = .on
        apps = 3
        isLoaded = true
        all = sample
    }
    #endif
}

nonisolated extension MirroredNotifications.Item {
    init?(_ notification: SBMirroredNotification) {
        guard !notification.key.isEmpty, notification.key.count <= 200 else { return nil }
        self.init(
            id: notification.key, appID: String(notification.appID.prefix(200)), appName: String(notification.appName.prefix(60)),
            title: notification.hidden ? "" : String(notification.title.prefix(120)), text: notification.hidden ? "" : String(notification.text.prefix(1000)),
            date: Date(timeIntervalSince1970: Double(notification.postedMs) / 1000), isHidden: notification.hidden
        )
    }
}
