import BackgroundTasks
import Foundation

/// iOS runs the app now and then in the background (when it likes, at most about every 15 minutes). A suspended app cannot
/// notice that the phone has ended a session without a word on a connection that is still up; on 2026-11-23 that went unnoticed for
/// 89 minutes. Here it is noticed and repaired. It is the last net: a reset by the phone, and the system's Bluetooth callbacks, come
/// first, and iOS may never run this (Low Power Mode, or the user switched background refresh off).
enum BackgroundRefresh {
    static let identifier = "dev.simbridge.ios.refresh"
    private static let interval: TimeInterval = 15 * 60
    /// iOS allows about 30 s.
    static let time: Duration = .seconds(20)
    private static var isRegistered = false

    /// In `didFinishLaunching`, before it returns.
    static func register(_ run: @escaping @MainActor () async -> Void) {
        isRegistered = BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: .main) { task in
            nonisolated(unsafe) let task = task
            MainActor.assumeIsolated {
                schedule()
                let work = Task {
                    await run()
                    task.setTaskCompleted(success: true)
                }
                task.expirationHandler = { @Sendable in work.cancel() }
            }
        }
    }

    /// Also when one is scheduled already: it replaces that one.
    static func schedule() {
        // The system ends an app that submits what it has not registered (tests, the sample mode).
        guard isRegistered else { return }
        let request = BGAppRefreshTaskRequest(identifier: identifier)
        request.earliestBeginDate = Date(timeIntervalSinceNow: interval)
        // Not in the simulator, and not when the user switched it off.
        try? BGTaskScheduler.shared.submit(request)
    }
}
