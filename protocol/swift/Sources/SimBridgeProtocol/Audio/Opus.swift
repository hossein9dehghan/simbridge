import COpus
import Foundation

/// Opus as audio.md wants it: 16 kHz mono, 20 ms, VOIP, 24 kbit/s constrained VBR, no FEC, no DTX.
public enum Opus {
    public static let bitrate: Int32 = 24_000
    public static let maximumPacket = 1275
    public static var version: String { String(cString: sb_opus_version()) }
}

/// One direction of one audio connection. Used by one task at a time.
final class OpusEncoder: SoundEncoder {
    private let encoder: OpaquePointer

    init() {
        // 25 kB of memory; without it nothing else would work either.
        guard let encoder = sb_opus_encoder_create(Opus.bitrate) else { fatalError("out of memory") }
        self.encoder = encoder
    }

    deinit { sb_opus_encoder_destroy(encoder) }

    /// What the encoder adds to the delay.
    var lookahead: Duration { .microseconds(Int(sb_opus_encoder_lookahead(encoder)) * 1_000_000 / PCM.sampleRate) }

    func encode(_ samples: [Int16]) -> Data? {
        guard samples.count == PCM.samplesPerFrame else { return nil }
        return withUnsafeTemporaryAllocation(of: UInt8.self, capacity: Opus.maximumPacket) { packet in
            let length = sb_opus_encode(encoder, samples, Int32(samples.count), packet.baseAddress, Int32(packet.count))
            return length > 0 ? Data(packet[0..<Int(length)]) : nil
        }
    }

    func reset() { sb_opus_encoder_reset(encoder) }
}

/// Whatever bytes the other side sends: a wrong packet is refused and changes nothing that is heard later.
final class OpusDecoder: SoundDecoder {
    private let decoder: OpaquePointer
    private var hasDecoded = false
    private var concealed = 0

    /// 200 ms. libopus has faded to silence by then; whoever has not come back is muted or gone.
    static let longestConcealment = 10

    init() {
        guard let decoder = sb_opus_decoder_create() else { fatalError("out of memory") }
        self.decoder = decoder
    }

    deinit { sb_opus_decoder_destroy(decoder) }

    func decode(_ frame: Data) -> [Int16]? {
        guard AudioCodec.opus.frameLength.contains(frame.count) else { return nil }
        let samples: [Int16]? = frame.withUnsafeBytes { bytes in
            let packet = bytes.bindMemory(to: UInt8.self).baseAddress, length = Int32(bytes.count)
            // audio.md: one frame is 20 ms.
            guard sb_opus_packet_samples(packet, length) == PCM.samplesPerFrame else { return nil }
            return Self.make { sb_opus_decode(decoder, packet, length, $0, $1) }
        }
        guard let samples else { return nil }
        hasDecoded = true
        concealed = 0
        return samples
    }

    func conceal() -> [Int16] {
        guard hasDecoded, concealed < Self.longestConcealment else { return PCMConcealer.silence }
        concealed += 1
        return Self.make { sb_opus_conceal(decoder, $0, $1) } ?? PCMConcealer.silence
    }

    private static func make(_ body: (UnsafeMutablePointer<Int16>?, Int32) -> Int32) -> [Int16]? {
        var count: Int32 = 0
        let samples = [Int16](unsafeUninitializedCapacity: PCM.samplesPerFrame) { buffer, initialized in
            count = body(buffer.baseAddress, Int32(PCM.samplesPerFrame))
            initialized = min(max(0, Int(count)), PCM.samplesPerFrame)
        }
        return count == PCM.samplesPerFrame ? samples : nil
    }
}
