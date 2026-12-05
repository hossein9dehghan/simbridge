import Foundation

/// The codecs of audio.md.
public enum AudioCodec: UInt8, Sendable, CaseIterable {
    /// 16 kHz mono signed 16 bit little-endian. Only over TCP.
    case pcm = 0x00
    /// Opus, 16 kHz mono, 20 ms. Only over BLE in v1.
    case opus = 0x01

    /// The lengths one frame may have.
    public var frameLength: ClosedRange<Int> {
        switch self {
        case .pcm: PCM.bytesPerFrame...PCM.bytesPerFrame
        case .opus: 1...1275
        }
    }
}

/// Violations of audio.md. For tests only; on the wire the connection just closes.
public enum AudioError: Error, Sendable, Equatable {
    case unknownKind
    case wrongLength
    case unknownCodec
    case badCallID
    /// The START of the other side is not the one this side sent, or it came twice.
    case wrongStart
    /// MEDIA before both STARTs.
    case mediaBeforeStart
    /// An index that does not increase.
    case indexNotIncreasing
    /// Anything after STOP.
    case afterStop
}

/// The plaintext of one audio record.
public enum AudioMessage: Sendable, Equatable, CustomReflectable, CustomStringConvertible {
    case start(AudioCodec, callID: String)
    case media(index: UInt32, frame: Data)
    case stop
    /// START for a second connection that carries the same sound (audio.md, "Two ways").
    case join(AudioCodec, callID: String)
    /// I to R: whether R sends on this connection.
    case flow(Bool)
    case report(AudioReport)

    private enum Kind {
        static let start: UInt8 = 0x01
        static let media: UInt8 = 0x02
        static let stop: UInt8 = 0x03
        static let join: UInt8 = 0x04
        static let flow: UInt8 = 0x05
        static let report: UInt8 = 0x06
    }

    private static let mediaHeader = 1 + 4
    static let callIDLength = 1...64

    /// Parses strictly. The length of a MEDIA frame depends on the codec and is checked by ``AudioExchange``.
    public init(plaintext: Data) throws {
        guard let kind = plaintext.first else { throw AudioError.wrongLength }
        switch kind {
        case Kind.start, Kind.join:
            guard plaintext.count > 2 else { throw AudioError.wrongLength }
            guard let codec = AudioCodec(rawValue: plaintext.byte(at: 1)) else { throw AudioError.unknownCodec }
            let id = plaintext.bytes(from: 2)
            guard Self.callIDLength.contains(id.count), let callID = String(bytes: id, encoding: .utf8) else { throw AudioError.badCallID }
            self = kind == Kind.start ? .start(codec, callID: callID) : .join(codec, callID: callID)
        case Kind.flow:
            guard plaintext.count == 2, plaintext.byte(at: 1) <= 1 else { throw AudioError.wrongLength }
            self = .flow(plaintext.byte(at: 1) == 1)
        case Kind.report:
            guard plaintext.count == 13 else { throw AudioError.wrongLength }
            let last = UInt32(plaintext.readBigEndian(offset: 1, length: 4))
            self = .report(AudioReport(
                last: last == .max ? nil : last,
                received: UInt32(plaintext.readBigEndian(offset: 5, length: 4)), late: UInt32(plaintext.readBigEndian(offset: 9, length: 4))
            ))
        case Kind.media:
            guard plaintext.count > Self.mediaHeader else { throw AudioError.wrongLength }
            self = .media(index: UInt32(plaintext.readBigEndian(offset: 1, length: 4)), frame: plaintext.bytes(from: Self.mediaHeader))
        case Kind.stop:
            guard plaintext.count == 1 else { throw AudioError.wrongLength }
            self = .stop
        default:
            throw AudioError.unknownKind
        }
    }

    /// Throws ``AudioError/badCallID`` for a call id that is not 1 to 64 bytes.
    public func encoded() throws -> Data {
        switch self {
        case .start(let codec, let callID), .join(let codec, let callID):
            let id = Data(callID.utf8)
            guard Self.callIDLength.contains(id.count) else { throw AudioError.badCallID }
            let kind = if case .join = self { Kind.join } else { Kind.start }
            return Data([kind, codec.rawValue]) + id
        case .flow(let on):
            return Data([Kind.flow, on ? 1 : 0])
        case .report(let report):
            var data = Data([Kind.report])
            for value in [report.last ?? .max, report.received, report.late] { withUnsafeBytes(of: value.bigEndian) { data.append(contentsOf: $0) } }
            return data
        case .media(let index, let frame):
            var data = Data(capacity: Self.mediaHeader + frame.count)
            data.append(Kind.media)
            withUnsafeBytes(of: index.bigEndian) { data.append(contentsOf: $0) }
            data.append(frame)
            return data
        case .stop:
            return Data([Kind.stop])
        }
    }

    // Sound and call ids never reach a log.
    public var description: String { "AudioMessage(redacted)" }
    public var customMirror: Mirror { Mirror(self, children: [:]) }
}

/// What R says about the sound that came to it on one connection, since that connection opened. The counters wrap around.
public struct AudioReport: Sendable, Equatable {
    /// The index of the newest frame; nil before the first.
    public var last: UInt32?
    public var received: UInt32
    /// Came after their turn, whether or not another connection had them in time.
    public var late: UInt32

    public init(last: UInt32?, received: UInt32, late: UInt32) {
        self.last = last
        self.received = received
        self.late = late
    }
}

/// The rules of one audio connection as I sees them. Pure; a thrown error means that the connection must be closed.
public struct AudioExchange: Sendable {
    public enum Event: Sendable, Equatable {
        /// R sent the same START: MEDIA may flow.
        case started
        case media(index: UInt32, frame: Data)
        case stopped
        case report(AudioReport)
    }

    public let codec: AudioCodec
    public let callID: String
    /// A second connection for sound that another one carries.
    public let joins: Bool
    public private(set) var isStarted = false
    private var isStopped = false
    private var lastIndex: UInt32?

    public init(codec: AudioCodec, callID: String, joins: Bool = false) {
        self.codec = codec
        self.callID = callID
        self.joins = joins
    }

    /// The first record to send.
    public func start() throws -> Data { try (joins ? AudioMessage.join(codec, callID: callID) : .start(codec, callID: callID)).encoded() }

    public mutating func receive(_ plaintext: Data) throws -> Event {
        guard !isStopped else { throw AudioError.afterStop }
        let message = try AudioMessage(plaintext: plaintext)
        switch message {
        case .start(let codec, let callID), .join(let codec, let callID):
            let isJoin = if case .join = message { true } else { false }
            guard !isStarted, isJoin == joins, codec == self.codec, callID.utf8.elementsEqual(self.callID.utf8) else { throw AudioError.wrongStart }
            isStarted = true
            return .started
        case .media(let index, let frame):
            guard isStarted else { throw AudioError.mediaBeforeStart }
            guard codec.frameLength.contains(frame.count) else { throw AudioError.wrongLength }
            if let lastIndex, index <= lastIndex { throw AudioError.indexNotIncreasing }
            lastIndex = index
            return .media(index: index, frame: frame)
        case .stop:
            isStopped = true
            return .stopped
        case .report(let report):
            guard isStarted else { throw AudioError.mediaBeforeStart }
            return .report(report)
        case .flow:
            throw AudioError.unknownKind
        }
    }
}

/// The index of outgoing frames: it counts 20 ms steps of media time, also while nothing is sent.
public struct OutgoingIndex: Sendable {
    /// A pause longer than this is real (no microphone), shorter ones are only jitter of the capture.
    private static let pause: Duration = .milliseconds(200)
    private var next: UInt32 = 0
    private var last: Duration?

    public init() {}

    /// The index of the frame that was captured now, muted or not. Nil when the counter is used up (years).
    public mutating func advance(now: Duration) -> UInt32? {
        if let last, now - last > Self.pause {
            let missed = (now - last) / PCM.frameDuration - 1
            next = UInt32(clamping: UInt64(next) + UInt64(max(0, missed)))
        }
        last = now
        guard next < .max else { return nil }
        defer { next += 1 }
        return next
    }
}

/// What a sender keeps while the network is slow: a few frames, the newest ones.
///
/// It holds sound, not packets: what is dropped was never encoded, so the encoder's state stays the one the other side has.
public struct AudioSendQueue: Sendable {
    public struct Frame: Sendable, Equatable {
        public let index: UInt32
        public let samples: [Int16]
        var isRecent = false

        public init(index: UInt32, samples: [Int16]) {
            self.index = index
            self.samples = samples
        }
    }

    /// audio.md.
    public static var limit: Int { 5 }
    /// What a way that begins to carry gets first: the other one may have lost it (audio.md, "Two ways").
    public static var recent: Int { 8 }
    private var frames: [Frame] = []
    public private(set) var dropped = 0

    public init() {}

    /// - Parameter isRecent: One of the first of a way that begins.
    public mutating func append(_ frame: Frame, isRecent: Bool = false) {
        var frame = frame
        frame.isRecent = isRecent
        frames.append(frame)
        while frames.count > (isRecent || frames[0].isRecent ? Self.recent : Self.limit) {
            frames.removeFirst()
            dropped += 1
        }
    }

    public mutating func popFirst() -> Frame? { frames.isEmpty ? nil : frames.removeFirst() }
    public mutating func removeAll() { frames = [] }
    public var count: Int { frames.count }
}

/// Encodes frames in order for one audio connection. Used by one task at a time.
package final class AudioPacker {
    /// 200 ms: the other side has stopped concealing, so its decoder remembers nothing that helps.
    private static let longPause = OpusDecoder.longestConcealment
    private let encoder: any SoundEncoder
    private var last: UInt32?

    package init(codec: AudioCodec) { encoder = codec.makeEncoder() }

    /// The plaintext of a MEDIA record.
    package func pack(_ frame: AudioSendQueue.Frame) -> Data? {
        if let last, frame.index > last, frame.index - last > Self.longPause { encoder.reset() }
        last = frame.index
        guard let data = encoder.encode(frame.samples) else { return nil }
        return try? AudioMessage.media(index: frame.index, frame: data).encoded()
    }
}
