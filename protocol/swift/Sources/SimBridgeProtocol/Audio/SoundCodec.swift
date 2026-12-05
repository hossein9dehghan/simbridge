import Foundation

/// Turns 20 ms of sound into a frame of the codec. Used by one task at a time.
protocol SoundEncoder: AnyObject {
    /// Nil when it cannot be encoded: the frame is then skipped.
    func encode(_ samples: [Int16]) -> Data?
    /// The other side did not hear what came before: what follows must not build on it.
    func reset()
}

/// Turns frames into sound, and fills in for frames that are missing. Used by one thread at a time.
protocol SoundDecoder: AnyObject {
    /// ``PCM/samplesPerFrame`` samples; nil when the bytes are no frame of the codec.
    func decode(_ frame: Data) -> [Int16]?
    /// In place of a frame that is missing.
    func conceal() -> [Int16]
}

public extension AudioCodec {
    /// The codec of a call over this transport (audio.md): Opus only over BLE, PCM only over TCP.
    init(for transport: TransportKind) { self = transport == .ble ? .opus : .pcm }
}

extension AudioCodec {
    func makeEncoder() -> any SoundEncoder { self == .opus ? OpusEncoder() : PCMEncoder() }
    func makeDecoder() -> any SoundDecoder { self == .opus ? OpusDecoder() : PCMDecoder() }
}

final class PCMEncoder: SoundEncoder {
    func encode(_ samples: [Int16]) -> Data? { PCM.data(samples) }
    func reset() {}
}

final class PCMDecoder: SoundDecoder {
    private var concealer = PCMConcealer()

    func decode(_ frame: Data) -> [Int16]? {
        frame.count == PCM.bytesPerFrame ? concealer.play(PCM.samples(frame)) : nil
    }
    func conceal() -> [Int16] { concealer.conceal() }
}
