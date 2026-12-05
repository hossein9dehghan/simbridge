import Foundation

/// Pictures and files of MMS on this iPhone: thumbnails, and what the user has opened. Protected, in no backup, and gone with the pairing.
actor PictureStore {
    nonisolated let directory: URL
    /// The oldest originals go first.
    private let limit: Int64

    init(directory: URL, limit: Int64 = 200 << 20) {
        self.directory = directory
        self.limit = limit
    }

    static var standard: PictureStore {
        PictureStore(directory: URL.applicationSupportDirectory.appending(path: "Pictures", directoryHint: .isDirectory))
    }
    static var temporary: PictureStore {
        PictureStore(directory: URL.temporaryDirectory.appending(path: "pictures-" + UUID().uuidString, directoryHint: .isDirectory))
    }

    private func thumbnailURL(_ key: String) -> URL { directory.appending(path: key + ".thumb") }
    private func partURL(_ key: String) -> URL { directory.appending(path: key + ".part") }
    /// A folder of its own, so that the file can have its own name.
    private func folder(_ key: String) -> URL { directory.appending(path: key, directoryHint: .isDirectory) }

    private func prepare() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: FileDisk.protection])
        var url = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try url.setResourceValues(values)
    }

    func thumbnail(_ key: String) -> Data? { try? Data(contentsOf: thumbnailURL(key)) }

    func keep(_ thumbnail: Data, _ key: String) {
        guard (try? prepare()) != nil else { return }
        try? thumbnail.write(to: thumbnailURL(key), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    func original(_ key: String) -> URL? {
        (try? FileManager.default.contentsOfDirectory(at: folder(key), includingPropertiesForKeys: nil))?.first
    }

    /// How much of it is here.
    func received(_ key: String) -> Int64 {
        Int64((try? FileManager.default.attributesOfItem(atPath: partURL(key).path)[.size] as? NSNumber)??.int64Value ?? 0)
    }

    func begin(_ key: String) { try? FileManager.default.removeItem(at: partURL(key)) }

    func append(_ data: Data, _ key: String, at offset: Int64) throws {
        try prepare()
        guard received(key) == offset else { throw FileDisk.WrongPlace() }
        if offset == 0 { return try data.write(to: partURL(key), options: [.completeFileProtectionUntilFirstUserAuthentication]) }
        let handle = try FileHandle(forWritingTo: partURL(key))
        defer { try? handle.close() }
        try handle.seekToEnd()
        try handle.write(contentsOf: data)
    }

    func text(_ key: String) -> String? {
        guard let data = try? Data(contentsOf: partURL(key)) else { return nil }
        begin(key)
        return String(decoding: data, as: UTF8.self)
    }

    /// The whole is here: it gets its name.
    func finish(_ key: String, name: String) throws -> URL {
        try? FileManager.default.removeItem(at: folder(key))
        try FileManager.default.createDirectory(at: folder(key), withIntermediateDirectories: true, attributes: [.protectionKey: FileDisk.protection])
        let url = folder(key).appending(path: name)
        try FileManager.default.moveItem(at: partURL(key), to: url)
        prune()
        return url
    }

    private func prune() {
        let folders = (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.isDirectoryKey, .creationDateKey])) ?? []
        var originals = folders.compactMap { folder -> (url: URL, date: Date, size: Int64)? in
            guard let values = try? folder.resourceValues(forKeys: [.isDirectoryKey, .creationDateKey]), values.isDirectory == true,
                  let file = (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: [.fileSizeKey]))?.first else { return nil }
            return (folder, values.creationDate ?? .distantPast, Int64((try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0))
        }.sorted { $0.date > $1.date }
        var total = originals.reduce(0) { $0 + $1.size }
        // Never the one that was just fetched.
        while total > limit, originals.count > 1 {
            let oldest = originals.removeLast()
            try? FileManager.default.removeItem(at: oldest.url)
            total -= oldest.size
        }
    }

    func remove(_ keys: [String]) {
        for key in keys { for url in [thumbnailURL(key), partURL(key), folder(key)] { try? FileManager.default.removeItem(at: url) } }
    }

    func eraseAll() { try? FileManager.default.removeItem(at: directory) }
}
