import CryptoKit
import Foundation

/// The files of transfers on this iPhone. What is under way is protected and in no backup; only a whole and checked file goes to the folder
/// that the Files app shows.
actor FileDisk {
    nonisolated let directory: URL
    nonisolated let documents: URL
    private let freeSpace: @Sendable () -> Int64?

    static let protection = FileProtectionType.completeUntilFirstUserAuthentication
    private static let piece = 1 << 20

    init(directory: URL, documents: URL, freeSpace: (@Sendable () -> Int64?)? = nil) {
        self.directory = directory
        self.documents = documents
        self.freeSpace = freeSpace ?? {
            try? documents.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey]).volumeAvailableCapacityForImportantUsage
        }
    }

    static var standard: FileDisk {
        FileDisk(directory: URL.applicationSupportDirectory.appending(path: "Files", directoryHint: .isDirectory), documents: URL.documentsDirectory)
    }

    /// For tests and the sample mode.
    static var temporary: FileDisk {
        let folder = URL.temporaryDirectory.appending(path: "files-" + UUID().uuidString, directoryHint: .isDirectory)
        return FileDisk(directory: folder.appending(path: "work"), documents: folder.appending(path: "documents"))
    }

    private var index: URL { directory.appending(path: "transfers.json") }
    private func copy(_ id: String) -> URL { directory.appending(path: id + ".send") }
    private func part(_ id: String) -> URL { directory.appending(path: id + ".part") }
    nonisolated func saved(_ name: String) -> URL { documents.appending(path: name) }

    private func prepare() throws {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.protectionKey: Self.protection])
        var url = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try url.setResourceValues(values)
    }

    // MARK: - The list

    /// Throws before the first unlock after a restart. Empty when there is none.
    func load() throws -> [FileTransfer] {
        guard FileManager.default.fileExists(atPath: index.path) else { return [] }
        return try JSONDecoder().decode([FileTransfer].self, from: Data(contentsOf: index))
    }

    func save(_ transfers: [FileTransfer]) throws {
        try prepare()
        try JSONEncoder().encode(transfers).write(to: index, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
    }

    /// What belongs to no transfer.
    func sweep(keeping ids: Set<String>) {
        for file in (try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: nil)) ?? []
        where ["send", "part"].contains(file.pathExtension) && !ids.contains(file.deletingPathExtension().lastPathComponent) {
            try? FileManager.default.removeItem(at: file)
        }
    }

    func eraseAll() { try? FileManager.default.removeItem(at: directory) }

    // MARK: - To the phone

    enum Taken: Sendable, Equatable {
        case ok(size: Int64, sha256: Data)
        case tooLarge, empty, unreadable, noSpace
    }

    /// Our own copy, so that the original may go away meanwhile.
    func take(_ source: URL, as id: String, moving: Bool) -> Taken {
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }
        guard let values = try? source.resourceValues(forKeys: [.fileSizeKey, .isDirectoryKey]), values.isDirectory != true else { return .unreadable }
        let size = Int64(values.fileSize ?? 0)
        if size > FileRules.largest { return .tooLarge }
        if size == 0 { return .empty }
        if !moving, let free = freeSpace(), free < size + FileRules.spare { return .noSpace }
        do {
            try prepare()
            let target = copy(id)
            try? FileManager.default.removeItem(at: target)
            if moving { try FileManager.default.moveItem(at: source, to: target) } else { try FileManager.default.copyItem(at: source, to: target) }
            try FileManager.default.setAttributes([.protectionKey: Self.protection], ofItemAtPath: target.path)
            let (length, sha) = try Self.hash(target)
            guard length > 0, length <= FileRules.largest else {
                try? FileManager.default.removeItem(at: target)
                return length == 0 ? .empty : .tooLarge
            }
            return .ok(size: length, sha256: sha)
        } catch {
            try? FileManager.default.removeItem(at: copy(id))
            return .unreadable
        }
    }

    /// Nil: our copy is gone.
    func read(_ id: String, offset: Int64, length: Int) -> Data? {
        guard let handle = try? FileHandle(forReadingFrom: copy(id)) else { return nil }
        defer { try? handle.close() }
        guard (try? handle.seek(toOffset: UInt64(offset))) != nil else { return nil }
        return try? handle.read(upToCount: length) ?? Data()
    }

    func drop(_ id: String) {
        try? FileManager.default.removeItem(at: copy(id))
        try? FileManager.default.removeItem(at: part(id))
    }

    // MARK: - From the phone

    func hasRoom(for size: Int64) -> Bool { freeSpace().map { $0 >= size + FileRules.spare } ?? true }

    /// How much of it is here.
    func received(_ id: String) -> Int64 {
        Int64((try? FileManager.default.attributesOfItem(atPath: part(id).path)[.size] as? NSNumber)??.int64Value ?? 0)
    }

    struct WrongPlace: Error {}

    func append(_ data: Data, to id: String, at offset: Int64) throws {
        try prepare()
        let url = part(id)
        if offset == 0, !FileManager.default.fileExists(atPath: url.path) {
            try data.write(to: url, options: [.completeFileProtectionUntilFirstUserAuthentication])
            return
        }
        let handle = try FileHandle(forWritingTo: url)
        defer { try? handle.close() }
        guard try handle.seekToEnd() == UInt64(offset) else { throw WrongPlace() }
        try handle.write(contentsOf: data)
    }

    enum Published: Sendable, Equatable { case saved(String), damaged, failed }

    /// Compares the whole file with what was offered, then puts it where the user sees it.
    func publish(_ id: String, name: String, size: Int64, sha256: Data) -> Published {
        guard let (length, sha) = try? Self.hash(part(id)) else { return .failed }
        guard length == size, sha == sha256 else {
            drop(id)
            return .damaged
        }
        let safe = FileRules.safeName(name)
        try? FileManager.default.createDirectory(at: documents, withIntermediateDirectories: true)
        for number in 1...999 {
            let candidate = FileRules.numbered(safe, number)
            guard !FileManager.default.fileExists(atPath: saved(candidate).path) else { continue }
            do {
                try FileManager.default.moveItem(at: part(id), to: saved(candidate))
                return .saved(candidate)
            } catch CocoaError.fileWriteFileExists {
                continue
            } catch {
                return .failed
            }
        }
        return .failed
    }

    nonisolated func exists(_ name: String) -> Bool { FileManager.default.fileExists(atPath: saved(name).path) }

    private static func hash(_ url: URL) throws -> (Int64, Data) {
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var sha = SHA256()
        var length: Int64 = 0
        while true {
            let more = try autoreleasepool { () -> Bool in
                guard let data = try handle.read(upToCount: piece), !data.isEmpty else { return false }
                sha.update(data: data)
                length += Int64(data.count)
                return true
            }
            if !more { break }
        }
        return (length, Data(sha.finalize()))
    }
}
