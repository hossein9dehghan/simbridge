import AVFAudio
import Foundation

/// The two tones of each key, made here. Never during a call: its sound belongs to the call.
nonisolated final class KeypadTones: @unchecked Sendable {
    static let key = "keypadTones"
    static let shared = KeypadTones()

    private static let rows: [Double] = [697, 770, 852, 941]
    private static let columns: [Double] = [1209, 1336, 1477]
    private static let layout = ["123", "456", "789", "*0#"]
    private static let rate = 16_000

    /// The players and the session's category are only touched here: the first start of the audio system takes a while.
    private let queue = DispatchQueue(label: "dev.simbridge.ios.tones", qos: .userInteractive)
    private var players: [Character: AVAudioPlayer] = [:]

    static var isOn: Bool { UserDefaults.standard.object(forKey: key) as? Bool ?? true }

    /// Silent with the Ring switch, and other apps' music goes on.
    func play(_ key: Character) {
        guard Self.isOn else { return }
        queue.async { [self] in
            let session = AVAudioSession.sharedInstance()
            if session.category != .ambient { try? session.setCategory(.ambient) }
            if players[key] == nil, let sound = Self.wave(key) { players[key] = try? AVAudioPlayer(data: sound) }
            guard let player = players[key] else { return }
            player.currentTime = 0
            player.volume = 0.35
            player.play()
        }
    }

    /// 16-bit mono, 130 ms, with soft edges.
    static func wave(_ key: Character) -> Data? {
        guard let row = layout.firstIndex(where: { $0.contains(key) }), let column = layout[row].firstIndex(of: key) else { return nil }
        let low = rows[row], high = columns[layout[row].distance(from: layout[row].startIndex, to: column)]
        let count = rate * 130 / 1000, edge = rate * 6 / 1000
        var samples = Data(capacity: count * 2)
        for index in 0..<count {
            let time = Double(index) / Double(rate)
            let fade = min(1, Double(min(index, count - 1 - index)) / Double(edge))
            let value = (sin(2 * .pi * low * time) + sin(2 * .pi * high * time)) / 2 * fade
            withUnsafeBytes(of: Int16(value * 30_000).littleEndian) { samples.append(contentsOf: $0) }
        }
        var data = Data("RIFF".utf8)
        func add(_ value: UInt32) { withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) } }
        func add(_ value: UInt16) { withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) } }
        add(UInt32(36 + samples.count))
        data.append(Data("WAVEfmt ".utf8))
        add(UInt32(16)); add(UInt16(1)); add(UInt16(1))
        add(UInt32(rate)); add(UInt32(rate * 2)); add(UInt16(2)); add(UInt16(16))
        data.append(Data("data".utf8))
        add(UInt32(samples.count))
        return data + samples
    }
}
