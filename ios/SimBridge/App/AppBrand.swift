import Foundation

/// The product name is not final (D1). It is set once, as APP_DISPLAY_NAME in
/// ios/project.yml; Info.plist and the in-app copy both read it from there.
nonisolated enum AppBrand {
    static var displayName: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String ?? "SimBridge"
    }

    /// The place of the policy; nil until it is published.
    static let privacyPolicy: URL? = nil

    static var version: String { Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "" }
}
