import Foundation

/// What iOS calls itself and this model: the build of the system ("23B85") and the model ("iPhone18,4"). Neither says whose iPhone it is.
nonisolated enum SystemNames {
    static var now: (build: String, device: String) {
        var info = utsname()
        uname(&info)
        let machine = withUnsafeBytes(of: &info.machine) { bytes in String(decoding: bytes.prefix { $0 != 0 }, as: UTF8.self) }
        return (build(ProcessInfo.processInfo.operatingSystemVersionString), machine)
    }

    /// Of "Version 26.1 (Build 23B85)".
    static func build(_ version: String) -> String {
        guard let found = version.range(of: #"\d{2}[A-Z]\d{1,5}[a-z]?"#, options: .regularExpression) else { return "" }
        return String(version[found])
    }
}
