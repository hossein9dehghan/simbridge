import Foundation

/// The PCM format of audio.md: 16 kHz mono signed 16 bit, 20 ms frames.
public enum PCM {
    public static let sampleRate = 16_000
    public static let samplesPerFrame = 320
    public static let bytesPerFrame = 640
    public static let frameDuration: Duration = .milliseconds(20)

    /// Little-endian, as on the wire.
    public static func data(_ samples: [Int16]) -> Data {
        var data = Data(capacity: samples.count * 2)
        for sample in samples { withUnsafeBytes(of: sample.littleEndian) { data.append(contentsOf: $0) } }
        return data
    }

    public static func samples(_ data: Data) -> [Int16] {
        data.withUnsafeBytes { bytes in
            (0..<bytes.count / 2).map { Int16(littleEndian: bytes.loadUnaligned(fromByteOffset: $0 * 2, as: Int16.self)) }
        }
    }
}

/// Fills gaps without Opus: the last frame again, quieter each time, then silence.
public struct PCMConcealer: Sendable {
    private static let gains = [0.7, 0.4, 0.15]
    private var last: [Int16] = []
    private var repeats = 0

    public init() {}

    public mutating func play(_ frame: [Int16]) -> [Int16] {
        last = frame
        repeats = 0
        return frame
    }

    public mutating func conceal() -> [Int16] {
        guard repeats < Self.gains.count, !last.isEmpty else { return Self.silence }
        let gain = Self.gains[repeats]
        repeats += 1
        return last.map { Int16(Double($0) * gain) }
    }

    /// Nothing was said: what comes next has nothing to repeat.
    public mutating func reset() {
        last = []
        repeats = 0
    }

    public static let silence = [Int16](repeating: 0, count: PCM.samplesPerFrame)
}
