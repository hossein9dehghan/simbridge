import AVFAudio
import Foundation

/// Where a call can be heard.
nonisolated struct SoundOutput: Hashable, Identifiable, Sendable {
    enum Kind: Hashable, Sendable { case iPhone, speaker, bluetooth, wired, usb, car, hearing, other }

    /// The system's, for an accessory.
    let id: String
    let kind: Kind
    /// The accessory's own name; empty for this iPhone.
    var name = ""

    static let iPhone = SoundOutput(id: "iphone", kind: .iPhone)
    static let speaker = SoundOutput(id: "speaker", kind: .speaker)

    var isAccessory: Bool { kind != .iPhone && kind != .speaker }
    /// The ear is at the screen: only then may the proximity sensor turn it off.
    var isAtEar: Bool { kind == .iPhone }
}

/// What a call can be heard with now, and what it is heard with. The system's own facts go in, so that the rules can be tested.
nonisolated struct SoundOutputs: Hashable, Sendable {
    /// One port of the audio session.
    struct Port: Hashable, Sendable {
        let type: AVAudioSession.Port
        let uid: String
        let name: String
    }

    /// In the order of the menu: this iPhone, its speaker, the accessories.
    private(set) var all: [SoundOutput] = []
    private(set) var current: SoundOutput?

    /// Something besides this iPhone itself: a menu instead of the speaker button.
    var hasAccessory: Bool { all.contains(where: \.isAccessory) }

    static let none = SoundOutputs()

    init() {}

    /// - Parameters:
    ///   - plugged: What was heard through a plug before the speaker took over; nil when nothing is plugged in.
    ///   - hasEarpiece: An iPad has only its speaker.
    init(inputs: [Port], outputs: [Port], plugged: Port?, hasEarpiece: Bool = true) {
        var accessories: [SoundOutput] = []
        // A headset has both; the way in is what can be chosen. Headphones without a microphone only play.
        for port in inputs + outputs + [plugged].compactMap(\.self) {
            guard let found = Self.accessory(port), !accessories.contains(where: { $0.matches(found) }) else { continue }
            accessories.append(found)
        }
        // What is plugged in has the place of the earpiece: iOS gives apps no way past it.
        let isPlugged = accessories.contains { $0.kind == .wired || $0.kind == .usb }
        all = (isPlugged || !hasEarpiece ? [] : [.iPhone]) + [.speaker] + accessories
        current = outputs.first.flatMap { port in
            switch port.type {
            case .builtInSpeaker: .speaker
            case .builtInReceiver: .iPhone
            default: Self.accessory(port).map { found in accessories.first { $0.matches(found) } ?? found }
            }
        }
    }

    /// Nil: this iPhone itself.
    static func accessory(_ port: Port) -> SoundOutput? {
        let kind: SoundOutput.Kind? = switch port.type {
        case .builtInMic, .builtInReceiver, .builtInSpeaker: nil
        case .bluetoothHFP, .bluetoothA2DP: .bluetooth
        case .bluetoothLE: .hearing
        case .headphones, .headsetMic, .lineOut, .lineIn: .wired
        case .usbAudio: .usb
        case .carAudio: .car
        default: .other
        }
        return kind.map { SoundOutput(id: port.uid, kind: $0, name: port.name) }
    }

    /// Whether the port is heard through a plug: while the speaker is on, nothing else tells that it is there.
    static func isPlug(_ port: Port) -> Bool { [.headphones, .lineOut].contains(port.type) }
}

nonisolated extension SoundOutput {
    /// The two directions of one accessory have ids of their own, with the same device in front ("AA:BB:CC:DD:EE:FF-tsco").
    fileprivate func matches(_ other: SoundOutput) -> Bool {
        guard kind == other.kind else { return false }
        // There is one socket.
        if kind == .wired { return true }
        return id == other.id || id.split(separator: "-").first == other.id.split(separator: "-").first || (kind != .bluetooth && name == other.name)
    }

    var symbol: String {
        switch kind {
        case .iPhone: "iphone"
        case .speaker: "speaker.wave.3.fill"
        case .bluetooth: name.localizedCaseInsensitiveContains("airpods") ? "airpods" : "headphones"
        case .wired: "headphones"
        case .usb: "cable.connector"
        case .car: "car.fill"
        case .hearing: "ear"
        case .other: "hifispeaker.fill"
        }
    }
}

/// When sound that stands still is started again. Starting it can itself move the route, which can make it stand still: a unit that
/// was started over and over never ran (2026-11-23). So each further start waits longer, until it has run for a while or the user has
/// another accessory.
nonisolated struct RestartGate {
    static let first: Duration = .seconds(2)
    static let most: Duration = .seconds(32)
    /// A start that held for so long was a good one.
    static let steady: Duration = .seconds(30)
    /// A new way needs a moment before it gives sound: Bluetooth opens its voice link first.
    static let settle: Duration = .seconds(3)

    private var wait = first
    private var last: ContinuousClock.Instant?
    private var quietUntil: ContinuousClock.Instant?

    /// The hardware stands still. True: start it again now.
    mutating func mayRestart(_ now: ContinuousClock.Instant) -> Bool {
        if let quietUntil, now < quietUntil { return false }
        if let last {
            if now - last >= max(Self.steady, wait * 2) { wait = Self.first } else if now - last < wait { return false } else { wait = min(wait * 2, Self.most) }
        }
        last = now
        return true
    }

    /// Another accessory, or none. `isOurs`: our own start moved it, which must not open the gate again.
    mutating func routeChanged(_ now: ContinuousClock.Instant, isOurs: Bool) {
        quietUntil = now + Self.settle
        guard !isOurs else { return }
        wait = Self.first
        last = nil
    }
}
