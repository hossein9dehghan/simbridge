import Foundation
import ImageIO
import Observation
import SimBridgeProtocol
import UIKit
import UniformTypeIdentifiers

/// Thumbnails and originals of MMS, fetched when they are looked at (mms.md).
@Observable
final class MMSMedia {
    enum Fetch: Equatable, Sendable {
        case loading(Double?)
        case needsWifi
        /// The phone has deleted it.
        case gone
        case tooLarge
        case failed
    }

    /// Over Bluetooth; larger ones are not given there.
    static let largestOverBluetooth = 300 << 10
    static let largest = 10 << 20
    static let largestThumbnail = 64 << 10

    /// What is being fetched, or why it is not here.
    private(set) var fetches: [String: Fetch] = [:]
    /// Grows when what failed may be tried again.
    private(set) var session = 0

    @ObservationIgnored private let gate: PullGate
    @ObservationIgnored let pictures: PictureStore
    @ObservationIgnored private let cache = NSCache<NSString, UIImage>()
    @ObservationIgnored private var thumbnails: [String: Task<UIImage?, Never>] = [:]
    @ObservationIgnored private var missing: Set<String> = []
    @ObservationIgnored private let pause: Duration

    init(gate: PullGate, pictures: PictureStore, pause: Duration = .seconds(2)) {
        self.gate = gate
        self.pictures = pictures
        self.pause = pause
        cache.countLimit = 200
    }

    /// A new session, or a call is over.
    func tryAgain() {
        missing = []
        fetches = fetches.filter { if case .loading = $0.value { true } else { $0.value == .gone || $0.value == .tooLarge } }
        session += 1
    }

    func cached(_ key: String) -> UIImage? { cache.object(forKey: key as NSString) }

    /// Nil: not now.
    func thumbnail(_ part: MMSPart, _ key: String) async -> UIImage? {
        if let known = cached(key) { return known }
        if let data = await pictures.thumbnail(key), let image = await Self.decode(data) {
            cache.setObject(image, forKey: key as NSString)
            return image
        }
        guard part.hasThumbnail, !missing.contains(key) else { return nil }
        if let running = thumbnails[key] { return await running.value }
        let task = Task { () -> UIImage? in
            var pull = SBFilePull()
            pull.mmsPartID = Int64(part.id)
            pull.thumbnail = true
            for _ in 0..<5 {
                do throws(PullGate.Problem) {
                    let chunk = try await gate.pull(pull, isWhole: true)
                    guard !chunk.data.isEmpty, chunk.data.count <= Self.largestThumbnail, let image = await Self.decode(chunk.data) else { break }
                    await pictures.keep(chunk.data, key)
                    cache.setObject(image, forKey: key as NSString)
                    return image
                } catch {
                    guard error == .busy else { break }
                    try? await Task.sleep(for: pause)
                }
            }
            missing.insert(key)
            return nil
        }
        thumbnails[key] = task
        let image = await task.value
        thumbnails[key] = nil
        return image
    }

    /// The whole, as a file with a name that says what it is.
    func original(_ part: MMSPart, _ key: String) async -> URL? {
        if let known = await pictures.original(key) { return known }
        guard await fetch(part, key) else { return nil }
        let name = Self.fileName(part)
        fetches[key] = nil
        if let url = try? await pictures.finish(key, name: name) { return url }
        fetches[key] = .failed
        return nil
    }

    /// The text of a message that came cut.
    func text(_ part: MMSPart, _ key: String) async -> String? {
        guard await fetch(part, key) else { return nil }
        fetches[key] = nil
        return await pictures.text(key)
    }

    private func fetch(_ part: MMSPart, _ key: String) async -> Bool {
        if case .loading = fetches[key] { return false }
        if part.size > Self.largest { return set(.tooLarge, key) }
        if gate.session != nil, gate.transport == .bluetooth, part.size > Self.largestOverBluetooth { return set(.needsWifi, key) }
        fetches[key] = .loading(nil)
        await pictures.begin(key)
        var offset: Int64 = 0, total: Int64?, refusals = 0
        while true {
            var pull = SBFilePull()
            pull.mmsPartID = Int64(part.id)
            pull.offset = UInt64(offset)
            pull.length = UInt32(gate.pieceLimit)
            do throws(PullGate.Problem) {
                let chunk = try await gate.pull(pull)
                let whole = Int64(clamping: chunk.total)
                guard whole > 0, whole <= Self.largest, total == nil || total == whole, !chunk.data.isEmpty, offset + Int64(chunk.data.count) <= whole else {
                    return set(whole > Self.largest ? .tooLarge : .failed, key)
                }
                total = whole
                guard (try? await pictures.append(chunk.data, key, at: offset)) != nil else { return set(.failed, key) }
                offset += Int64(chunk.data.count)
                fetches[key] = .loading(Double(offset) / Double(whole))
                if offset == whole { return true }
            } catch {
                switch error {
                case .busy where gate.transport == .bluetooth && !gate.isInCall: return set(.needsWifi, key)
                case .busy where refusals < 10:
                    refusals += 1
                    try? await Task.sleep(for: pause)
                case .gone: return set(.gone, key)
                default: return set(.failed, key)
                }
            }
        }
    }

    private func set(_ fetch: Fetch, _ key: String) -> Bool {
        fetches[key] = fetch
        return false
    }

    func forget(_ keys: [String]) {
        for key in keys { cache.removeObject(forKey: key as NSString) }
        Task { await pictures.remove(keys) }
    }

    func reset() {
        cache.removeAllObjects()
        fetches = [:]
        missing = []
        Task { await pictures.eraseAll() }
    }

    /// The ending follows the type; the name's own ending could say something else.
    nonisolated static func fileName(_ part: MMSPart) -> String {
        let type = UTType(mimeType: part.type.lowercased())
        let given = FileRules.safeName(part.name)
        let base = part.name.isEmpty ? (part.isPicture ? "Photo" : part.isMovie ? "Video" : part.isSound ? "Audio" : "File") : (given as NSString).deletingPathExtension
        guard let ending = type?.preferredFilenameExtension else { return part.name.isEmpty ? base : given }
        return "\(base.isEmpty ? "File" : base).\(ending)"
    }

    /// Never larger than it should be, whatever the bytes say.
    @concurrent
    nonisolated static func decode(_ data: Data, pixels: Int = 720) async -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: pixels,
            kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceShouldCacheImmediately: true,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary).map { UIImage(cgImage: $0) }
    }
}
