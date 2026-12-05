import Foundation
import Observation
import SimBridgeLink
import UIKit

/// What is seen of the app outside of it: the widgets, the Live Activity, and the people Siri knows. Watches the model; the model
/// does not know about it.
final class Glances {
    private let model: AppModel
    private let feed: WidgetFeed
    private let activities: CallActivityCenter
    private let showsPreviews: () -> Bool
    private let suggestionsChanged: () -> Void
    private var suggestions: [RecipientEntity]?
    private var isDue = false
    private var isStarted = false
    private var observers: [any NSObjectProtocol] = []

    init(
        model: AppModel, feed: WidgetFeed, activities: CallActivityCenter,
        showsPreviews: @escaping () -> Bool = { NotificationSettings(.standard).showsPreviews },
        suggestionsChanged: @escaping () -> Void = { SecondLineShortcuts.updateAppShortcutParameters() }
    ) {
        self.model = model
        self.feed = feed
        self.activities = activities
        self.showsPreviews = showsPreviews
        self.suggestionsChanged = suggestionsChanged
    }

    /// Once, in `didFinishLaunching`.
    func start() {
        guard !isStarted else { return }
        isStarted = true
        let onStatus = model.controller.onStatus
        model.controller.onStatus = { [weak self] in
            onStatus()
            self?.changed()
        }
        let onCalls = model.callCenter.onChange
        model.callCenter.onChange = { [weak self] in
            onCalls()
            self?.changed()
        }
        // The setting for previews, and coming back to the app, where a Live Activity may start.
        for name in [UserDefaults.didChangeNotification, UIApplication.didBecomeActiveNotification, UIApplication.didEnterBackgroundNotification] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { @Sendable [weak self] _ in
                MainActor.assumeIsolated { self?.changed() }
            })
        }
        PhoneCallControl.end = { [weak self] in await self?.endCall($0) }
        observe()
        changed()
    }

    func terminate() {
        activities.terminate()
        feed.terminate()
    }

    private func observe() {
        withObservationTracking {
            _ = (model.threads, model.unreadCount, model.isLoading, model.connection, model.activeCall, model.phoneCalls, model.device, model.showsOnboarding)
        } onChange: { @Sendable [weak self] in
            Task { @MainActor in
                self?.observe()
                self?.changed()
            }
        }
    }

    /// Several changes in one turn are looked at once.
    private func changed() {
        guard !isDue else { return }
        isDue = true
        Task {
            isDue = false
            look()
        }
    }

    private func look() {
        let status = model.controller.status
        // While pairing it is not settled yet whether the messages here belong to the new phone.
        let isPaired = status.isPaired == true && model.showsOnboarding ? nil : status.isPaired
        feed.update(WidgetFeed.Input(
            isPaired: isPaired, isConnected: model.connection == .connected,
            messages: model.isLoading ? nil : .init(model.threads, unread: model.unreadCount, showsPreviews: showsPreviews())
        ))
        let state = isPaired == false ? nil : CallActivityCenter.state(
            active: model.activeCall, phoneCalls: model.phoneCalls,
            phoneID: { [model] id in model.callCenter.calls.first { $0.id == id }?.callID },
            route: model.connection.isUsable ? model.transport : nil, showsNames: showsPreviews(), previous: activities.shown
        )
        let isOpen = UIApplication.shared.applicationState != .background
        activities.show(state, isWakeable: isOpen || status.transport == .bluetooth || model.activeCall?.audio.isActive == true)
        updateSuggestions(isPaired)
    }

    /// Siri learns names from here, and forgets them when the phones are unpaired.
    private func updateSuggestions(_ isPaired: Bool?) {
        guard let isPaired, !isPaired || !model.isLoading else { return }
        let people = isPaired ? SecondLine(model: model).suggested() : []
        guard people != suggestions else { return }
        suggestions = people
        suggestionsChanged()
    }

    /// The app may have been started for the button: then the phone tells about the call in a moment.
    private func endCall(_ callID: String) async {
        Task { await model.controller.verify() }
        let deadline = ContinuousClock.now + .seconds(10)
        while true {
            if let call = model.callCenter.calls.first(where: { $0.callID == callID }) { return model.callCenter.end(call.id) }
            guard ContinuousClock.now < deadline else { return }
            try? await Task.sleep(for: .milliseconds(100))
        }
    }
}
