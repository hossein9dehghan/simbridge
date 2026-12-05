import Foundation
import SwiftData

/// Where the messages are, and how the files are protected.
nonisolated struct StoreLocation: Sendable {
    let directory: URL

    static var standard: StoreLocation {
        StoreLocation(directory: URL.applicationSupportDirectory.appending(path: "Messages", directoryHint: .isDirectory))
    }

    /// Encrypted until the first unlock after a restart, then readable: a text that arrives while the iPhone
    /// is locked must be stored.
    static let protection = FileProtectionType.completeUntilFirstUserAuthentication

    var storeURL: URL { directory.appending(path: "messages.store") }
    private var files: [URL] { ["", "-wal", "-shm"].map { directory.appending(path: "messages.store\($0)") } }

    /// Creates the folder first, so that new files inherit its protection. Not in backups: the messages are on
    /// the Android phone.
    func prepare() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: Self.protection])
        try FileManager.default.setAttributes([.protectionKey: Self.protection], ofItemAtPath: directory.path)
        var url = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try url.setResourceValues(values)
    }

    /// Also for files that an earlier version or the system created differently.
    func protectFiles() throws {
        for file in files where FileManager.default.fileExists(atPath: file.path) {
            try FileManager.default.setAttributes([.protectionKey: Self.protection], ofItemAtPath: file.path)
        }
    }

    func makeContainer() throws -> ModelContainer {
        try prepare()
        let container = try MessageStore.container(ModelConfiguration(url: storeURL, cloudKitDatabase: .none))
        try protectFiles()
        return container
    }
}

/// Whether this copy of the app has run before. The Keychain outlives the app, so a new installation may find
/// the keys of an old one; the file does not.
nonisolated struct InstallMarker: Sendable {
    let url: URL

    static var standard: InstallMarker {
        InstallMarker(url: URL.applicationSupportDirectory.appending(path: "installed"))
    }

    var exists: Bool { FileManager.default.fileExists(atPath: url.path) }

    /// Without protection: it has to be visible before the first unlock too, and it holds nothing.
    func create() throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data().write(to: url, options: [.noFileProtection])
    }
}
