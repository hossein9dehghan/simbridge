import SimBridgeLink
import UIKit
import UserNotifications

/// Puts the app together, once per launch.
final class AppServices {
    let model: AppModel
    private let controller: LinkController
    private let calls: CallCenter
    private let notifier = SystemNotifier()
    private let isLive: Bool
    private let familiar = RouterNetwork()
    /// Widgets, Live Activity and Siri; nil in tests and in the sample mode.
    private var glances: Glances?

    init() {
        #if DEBUG
        if LaunchOptions.current.isSample || LaunchOptions.isTesting {
            let options = LaunchOptions.current
            let sample = LaunchOptions.isTesting ? nil : MockData.forCurrentLanguage()
            let link = SampleLink(isConnected: options.connection ?? .connected == .connected, transport: options.transport ?? .bluetooth)
            controller = LinkController(link: link, notifier: SilentNotifier(), settings: { NotificationSettings() }, defaults: UserDefaults(suiteName: "sample") ?? .standard) {
                let store = try await MessageStore.inMemory()
                if !options.isEmpty { await sample?.fill(store, isLong: options.isLong) }
                return store
            }
            calls = CallCenter(link: link, system: LoopbackCallSystem(), runTime: NoRunTime(), audio: CallAudio(link: link, device: ToneAudioDevice()))
            controller.calls = calls
            model = AppModel(controller: controller, calls: calls, notifier: SilentNotifier(), book: NoContactBook(state: options.isBookAsked ? .full : .notAsked), defaults: UserDefaults(suiteName: "sample") ?? .standard)
            isLive = false
            if let sample { model.useSample(sample, isEmpty: options.isEmpty) }
            return
        }
        #endif
        // CallKit first: a call may be the reason why iOS started the app.
        let own = InAppCallSystem()
        let link = LiveLink(client: LinkClient(configuration: .init(mode: ConnectionSetting.load(.standard))))
        #if DEBUG
        let system: any CallSystem = LaunchOptions.isLoopbackCalls ? LoopbackCallSystem() : Self.callSystem(own)
        let device: any AudioDevice = LaunchOptions.isLoopbackCalls && !LaunchOptions.isRealAudio ? ToneAudioDevice() : EngineAudioDevice()
        #else
        let system = Self.callSystem(own)
        let device = EngineAudioDevice()
        #endif
        calls = CallCenter(link: link, system: system, runTime: BackgroundRunTime(), audio: CallAudio(link: link, device: device))
        controller = LinkController(
            link: link, notifier: notifier, settings: { NotificationSettings(.standard) }, history: ConnectionHistory(file: ConnectionHistory.standard),
            disk: .standard, inbox: .standard, pictures: .standard, blocksFile: BlockList.standard,
            familiar: familiar
        ) {
            try await MessageStore.open { try StoreLocation.standard.makeContainer() }
        }
        controller.calls = calls
        model = AppModel(controller: controller, calls: calls, notifier: notifier, book: SystemContactBook())
        own.onRinging = { [weak calls] in calls?.onChange() }
        isLive = true
        SecondLine.current = SecondLine(model: model)
    }

    /// An iPad has other rules for CallKit than an iPhone, where it is always there.
    private static func callSystem(_ own: InAppCallSystem) -> any CallSystem {
        guard ThisDevice.isPad else { return CallKitSystem() }
        return FallbackCallSystem(kit: FallbackCallSystem.mayUseCallKit(region: Locale.current.region) ? CallKitSystem() : nil, own: own)
    }

    /// The user swiped the app away, or iOS ends it.
    func terminate() {
        calls.terminate()
        glances?.terminate()
    }

    /// In `didFinishLaunching`, also when iOS starts the app in the background for Bluetooth.
    func launch() {
        guard isLive else { return controller.launch() }
        BackgroundRefresh.register { [controller] in await controller.backgroundRefresh() }
        Task { [controller, inBackground = UIApplication.shared.applicationState == .background] in
            await controller.history.add(.launched(inBackground: inBackground))
        }
        notifier.registerCategories()
        familiar.start()
        let marker = InstallMarker.standard
        // A new installation starts on an unlocked iPhone. A launch before the first unlock is never one.
        let isFresh = !marker.exists && UIApplication.shared.isProtectedDataAvailable
        if UIApplication.shared.applicationState == .background {
            // Started for Bluetooth: no Wi-Fi now.
            Task { await controller.setForeground(false) }
        }
        controller.launch(isFreshInstall: isFresh) { try? marker.create() }
        Task { await LineFocusFilter.refresh(.standard) }
        // After everything a ringing call needs.
        Task {
            glances = Glances(model: model, feed: WidgetFeed(file: .shared), activities: CallActivityCenter(host: SystemActivityHost()))
            glances?.start()
        }
    }
}

#if DEBUG
nonisolated final class SilentNotifier: Notifier {
    func access() async -> NotificationAccess { .allowed }
    func requestAccess() async -> NotificationAccess { .allowed }
    func post(_ content: NotificationContent) async {}
    func schedule(_ content: NotificationContent, after delay: TimeInterval) async {}
    func unschedule(_ identifier: String) async {}
    func clear(thread: String) async {}
    func clear(identifier: String) async {}
    func clearAll() async {}
    func setBadge(_ count: Int) async {}
    func offer(rejectTexts: [String]) {}
}
#endif

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    let services = AppServices()

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        services.launch()
        return true
    }

    func applicationWillTerminate(_ application: UIApplication) { services.terminate() }

    // Not the async variants: those call UIKit's completion handler on a background thread, and it aborts the app.

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter, willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping @Sendable (UNNotificationPresentationOptions) -> Void
    ) {
        let thread = notification.request.content.threadIdentifier
        MainCompletion.run({ self.services.model.isReading(thread) ? [] : [.banner, .list, .sound] }, then: completionHandler)
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping @Sendable () -> Void
    ) {
        let content = response.notification.request.content
        let parsed = NotificationResponse(
            action: response.actionIdentifier, thread: content.threadIdentifier, identifier: response.notification.request.identifier,
            text: (response as? UNTextInputNotificationResponse)?.userText
        )
        MainCompletion.run({ if let parsed { await self.services.model.handle(parsed) } }, then: { completionHandler() })
    }
}

/// Runs async work for an Objective-C callback and always finishes it on the main thread.
nonisolated enum MainCompletion {
    static func run<Result: Sendable>(_ work: @escaping @MainActor @Sendable () async -> Result, then done: @escaping @Sendable (Result) -> Void) {
        Task { @MainActor in
            let result = await work()
            done(result)
        }
    }
}
