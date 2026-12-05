import Foundation

/// The adaptive jitter buffer of audio.md, in 20 ms frames of any codec. Pure: the caller passes the time in.
///
/// Playing starts, and starts again after it ran empty, once the buffer holds its target. The target follows how
/// unevenly frames arrive. More than that is never kept for long: after a stall the oldest frames go at once, and a
/// buffer that stays too full for two seconds loses one frame at a time.
///
/// The same sound may come on two ways (audio.md, "Two ways"): the first copy of an index is enough, and while both bring
/// some, the buffer grows until the slower one also comes in time. Then either can go without a hole.
public struct JitterBuffer: Sendable {
    /// One frame as it came on one way.
    public struct Copy: Sendable, Equatable {
        public var way: Int
        public var frame: Data

        public init(way: Int, frame: Data) {
            self.way = way
            self.frame = frame
        }
    }

    public enum Output: Sendable, Equatable {
        case frame(Data)
        /// A frame is missing here; later ones are there already. Or the buffer waits for the slower way.
        case gap
        /// Nothing has arrived: it ran empty, or is filling up.
        case empty
    }

    public struct Statistics: Sendable, Equatable {
        public var played = 0
        public var gaps = 0
        /// Pulls that found nothing while playing.
        public var underruns = 0
        /// Came after their turn.
        public var late = 0
        /// Thrown away to keep the delay short.
        public var skipped = 0
        /// Frames made up to wait for the slower way.
        public var stretched = 0
        /// Second copies.
        public var twice = 0

        public init() {}
    }

    /// audio.md, in frames: 100 ms at the start, between 60 and 250 ms. The same over BLE: in the model of `BLEAudioTests` 80 ms
    /// ran empty more often and 120 ms only added delay, and the target then follows the link by itself.
    public static let startTarget = 5
    public static let targets = 3...12
    /// With two ways that are both bad.
    public static let patientTarget = 20
    /// 2 s.
    private static let catchUpAfter = 100
    /// Until then too little has arrived to judge.
    private static let learningFrames = 50
    /// A way that brought nothing for 300 ms is not waited for, and at most every 100 ms one frame is made up for it.
    private static let bothFor = 15
    private static let stretchGap = 5

    /// One way: until when (in pulls) it counts as bringing something, and by how little its frames came before their turn.
    private struct Way: Sendable {
        var until = 0
        var margin = Int.max
    }

    private var frames: [Int: [Copy]] = [:]
    private var ways: [Int: Way] = [:]
    private var pulls = 0
    private var lastStretch = 0
    /// Which of the 64 indices before `next` were played; bit 0 is `next - 1`.
    private var heard: UInt64 = 0
    private var newest = 0
    /// What plays next.
    private var next = 0
    private var isPlaying = false
    private var hasPlayed = false
    private var received = 0
    /// The smallest delay seen lately, and how much later than that frames came lately.
    private var base: Duration?
    private var spread: Duration = .zero
    /// Pulls in a row that found more than the target.
    private var fullPulls = 0

    public private(set) var target = JitterBuffer.startTarget
    public private(set) var statistics = Statistics()
    /// Both ways are bad: more delay is better than holes.
    public var isPatient = false

    public init() {}

    /// Frames of media time from what plays next to the newest one.
    public var depth: Int { frames.isEmpty ? 0 : newest - first + 1 }

    private var first: Int { isPlaying ? next : frames.keys.min() ?? 0 }
    private var largest: Int { isPatient ? Self.patientTarget : Self.targets.upperBound }

    /// False: it came after its turn.
    /// - Parameter index: Larger than every one before on the same way.
    @discardableResult
    public mutating func insert(_ frame: Data, index: UInt32, way: Int = 0, now: Duration) -> Bool {
        let index = Int(index)
        // From a way that is hopelessly behind: nothing is to be learnt, and it is not waited for.
        if hasPlayed, next - index > largest, ways.keys.contains(where: { $0 != way }) {
            if wasHeard(index) { statistics.twice += 1 } else { statistics.late += 1 }
            return false
        }
        adapt(index, now)
        ways[way, default: Way()].until = pulls + Self.bothFor
        if isPlaying { ways[way]!.margin = min(ways[way]!.margin, index - next) }
        if hasPlayed, index < next {
            // Of no harm when the other way had it.
            if ways.count > 1, wasHeard(index) { statistics.twice += 1 } else { statistics.late += 1 }
            return false
        }
        if let there = frames[index] {
            if there.allSatisfy({ $0.way != way }) {
                statistics.twice += 1
                frames[index]!.append(Copy(way: way, frame: frame))
            }
            return true
        }
        frames[index] = [Copy(way: way, frame: frame)]
        newest = frames.count == 1 ? index : max(newest, index)
        // Never more than the largest target, also when nobody pulls.
        if depth > largest { skip(to: newest - target + 1) }
        return true
    }

    public mutating func pull() -> Output { pullCopies().output }

    /// Every copy that has come of what plays now, the first one first.
    public mutating func pullCopies() -> (output: Output, copies: [Copy]) {
        pulls += 1
        if !isPlaying {
            guard !frames.isEmpty, depth >= target else { return (.empty, []) }
            isPlaying = true
            hasPlayed = true
            advance(to: frames.keys.min() ?? newest)
            if depth > target { skip(to: newest - target + 1) }
        }
        guard !frames.isEmpty else {
            statistics.underruns += 1
            isPlaying = false
            fullPulls = 0
            return (.empty, [])
        }
        if stretches() {
            statistics.stretched += 1
            return (.gap, [])
        }
        if depth > target, !isTwoWays {
            fullPulls += 1
            if fullPulls >= Self.catchUpAfter {
                fullPulls = 0
                skip(to: next + 1)
            }
        } else {
            fullPulls = 0
        }
        let copies = frames.removeValue(forKey: next)
        advance(to: next + 1)
        guard let copies else {
            statistics.gaps += 1
            return (.gap, [])
        }
        heard |= 1
        statistics.played += 1
        return (.frame(copies[0].frame), copies)
    }

    private mutating func skip(to index: Int) {
        for key in frames.keys where key < index {
            frames[key] = nil
            statistics.skipped += 1
        }
        if isPlaying { advance(to: max(next, index)) }
    }

    private mutating func advance(to index: Int) {
        let by = index - next
        guard by > 0 else { return }
        next = index
        heard = by >= 64 ? 0 : heard << by
    }

    private func wasHeard(_ index: Int) -> Bool {
        let back = next - 1 - index
        return (0..<64).contains(back) && (heard >> back) & 1 == 1
    }

    private var isTwoWays: Bool { ways.count > 1 && ways.values.count { $0.until >= pulls } > 1 }

    /// Waits one frame longer: what is heard is made up, and every frame after it has more time.
    private mutating func stretches() -> Bool {
        guard isTwoWays, pulls - lastStretch >= Self.stretchGap, depth < largest - 1 else { return false }
        guard ways.values.contains(where: { $0.until >= pulls && $0.margin < 0 }) else { return false }
        lastStretch = pulls
        for key in ways.keys { ways[key]!.margin = .max }
        target = min(target + 1, largest)
        return true
    }

    private mutating func adapt(_ index: Int, _ now: Duration) {
        received += 1
        let delay = now - .milliseconds(20) * index
        guard let base else {
            self.base = delay
            return
        }
        // The base rises slowly, so that a clock that runs differently, or a route that got longer, is forgotten.
        let risen = min(base + .microseconds(200), delay)
        self.base = risen
        spread = max(delay - risen, spread - .microseconds(500))
        // One frame is being played, and one more must be there when a group of frames comes a little later than usual.
        let needed = Int((spread / .milliseconds(20)).rounded(.up)) + 2
        let bounded = min(max(needed, Self.targets.lowerBound), largest)
        target = received < Self.learningFrames ? max(bounded, Self.startTarget) : bounded
    }
}

/// What the speaker gets: a jitter buffer, the decoders and the concealment. The owner lets one thread at a time use it.
///
/// Each way has its own decoder, because an Opus packet builds on the one before it on the same way; a change of way is faded
/// over, so that it makes no click.
public struct AudioPlayout: @unchecked Sendable {
    private var buffer = JitterBuffer()
    private var decoders: [Int: any SoundDecoder]
    /// What is heard now.
    private var current: Int
    /// Frames that were no frames of the codec: concealed like missing ones.
    public private(set) var undecodable = 0

    public init(codec: AudioCodec = .pcm, way: Int = 0) {
        decoders = [way: codec.makeDecoder()]
        current = way
    }

    public var statistics: JitterBuffer.Statistics { buffer.statistics }
    public var target: Int { buffer.target }
    public var isPatient: Bool {
        get { buffer.isPatient }
        set { buffer.isPatient = newValue }
    }

    /// A connection begins on this way: its first packet builds on nothing.
    public mutating func add(way: Int, codec: AudioCodec) { decoders[way] = codec.makeDecoder() }

    /// False: it came after its turn.
    @discardableResult
    public mutating func insert(_ frame: Data, index: UInt32, way: Int = 0, now: Duration) -> Bool {
        buffer.insert(frame, index: index, way: way, now: now)
    }

    /// The next 20 ms, always ``PCM/samplesPerFrame`` samples.
    public mutating func pull() -> [Int16] {
        let copies = buffer.pullCopies().copies
        // Every copy is decoded: the other way may be the only one a moment later.
        var sounds: [(way: Int, samples: [Int16])] = []
        for copy in copies {
            guard let samples = decoders[copy.way]?.decode(copy.frame) else {
                undecodable += 1
                continue
            }
            sounds.append((copy.way, samples))
        }
        // No change without a need.
        if let same = sounds.first(where: { $0.way == current }) { return same.samples }
        guard let new = sounds.first else { return decoders[current]?.conceal() ?? PCMConcealer.silence }
        let old = buffer.statistics.played > 1 ? decoders[current]?.conceal() : nil
        current = new.way
        return old.map { Self.fade($0, new.samples) } ?? new.samples
    }

    /// 10 ms.
    private static let fadeSamples = 160

    static func fade(_ old: [Int16], _ new: [Int16]) -> [Int16] {
        var mixed = new
        for i in 0..<min(fadeSamples, old.count, new.count) {
            mixed[i] = Int16(Int(old[i]) + (Int(new[i]) - Int(old[i])) * (i + 1) / (fadeSamples + 1))
        }
        return mixed
    }
}
