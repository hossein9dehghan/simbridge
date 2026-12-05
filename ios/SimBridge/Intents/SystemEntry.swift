import Foundation

/// Ways into the app from the rest of iOS.
extension AppModel {
    /// INStartCallIntent: an entry of the Phone app's Recents, also when it starts the app. Never carries a call without a phone.
    func callFromRecents(_ activity: NSUserActivity) { callFromRecents(number: StartCall.number(in: activity)) }

    func callFromRecents(number: String?) {
        // Without this a screen of a call would stand over the onboarding until the call gives up.
        guard controller.status.isPaired != false else { return callProblem = .notConnected }
        guard activeCall == nil else { return callProblem = .busy }
        placeCallFromRecents(number)
    }

    /// A tap on a widget or the Live Activity, or a link that asks for a call.
    func open(_ url: URL) {
        switch DialLink(url) {
        case .number(let number): return ask(.link, [number])
        case .refused(let problem): return callProblem = problem
        case nil: break
        }
        guard !showsOnboarding, let link = GlanceLink(url) else { return }
        switch link {
        case .messages: selectedTab = .messages
        case .calls: selectedTab = .calls
        case .thread(let id):
            Task {
                // The widget may be older than the list.
                if (try? await controller.openedStore().thread(id: id)) != nil { showThread(id) } else { selectedTab = .messages }
            }
        }
    }
}
