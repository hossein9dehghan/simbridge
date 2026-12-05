import UIKit

/// Asks iOS for the time to finish something that must not stop halfway, such as storing a text that arrived
/// in the background.
enum BackgroundTime {
    static func run<Result>(_ name: String, _ body: () async -> Result) async -> Result {
        let application = UIApplication.shared
        var id = UIBackgroundTaskIdentifier.invalid
        id = application.beginBackgroundTask(withName: name) {
            application.endBackgroundTask(id)
            id = .invalid
        }
        let result = await body()
        if id != .invalid { application.endBackgroundTask(id) }
        return result
    }
}
