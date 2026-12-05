import ImageIO
import SwiftUI

/// Pictures of contacts, read when they are drawn. A few hundred small ones in memory, none on disk outside the store.
final class PhotoCache {
    private let read: @MainActor (String) async -> Data?
    private let cache = NSCache<NSString, UIImage>()

    init(read: @escaping @MainActor (String) async -> Data?) {
        self.read = read
        cache.countLimit = 300
    }

    func cached(_ key: String) -> UIImage? { cache.object(forKey: key as NSString) }

    func image(_ key: String) async -> UIImage? {
        if let known = cached(key) { return known }
        guard let data = await read(key), let image = Self.decode(data) else { return nil }
        cache.setObject(image, forKey: key as NSString)
        return image
    }

    /// A contact may have another picture now.
    func forget() { cache.removeAllObjects() }

    /// Never larger than it should be, whatever the bytes say.
    nonisolated static func decode(_ data: Data) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceThumbnailMaxPixelSize: 192,
            kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceShouldCacheImmediately: true,
        ]
        return CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary).map { UIImage(cgImage: $0) }
    }
}
