import Foundation
import Testing
@testable import SimBridgeProtocol

/// A model of a BLE connection that carries sound in an L2CAP channel, in virtual time. It is a model: connection interval,
/// losses and pauses of real phones have to be measured on them. It answers one question: which buffer sizes are sensible
/// for links of this kind.
struct AirModel: Sendable, CustomTestStringConvertible {
    var name: String
    /// iOS grants 15 ms at best and 30 ms usually.
    var interval = 30.0
    /// Link layer packets in one connection event.
    var packets = 4
    /// Of one link layer packet; the rest then waits for the next event.
    var loss = 0.0
    /// With the data length extension 251, without it 27.
    var payload = 251
    /// The radio is needed elsewhere (Wi-Fi, a headset): no events for `length` ms every `every` ms.
    var pause: (every: Double, length: Double)?
    /// Largest L2CAP PDU payload.
    var mtu = 185

    var testDescription: String { name }

    /// Bytes of one 20 ms frame on the stream: length, record header, tag, MEDIA header, Opus.
    static let record = 4 + 9 + 16 + 5 + 60

    /// When each record, given to the radio at `sent`, has arrived. In ms, in order.
    func deliver(_ sent: [Double], bytes: Int = AirModel.record, seed: UInt64 = 1) -> [Double] {
        var dice = Dice(seed)
        // L2CAP: 4 bytes of header for each PDU, 2 bytes of length for each SDU.
        let pdus = (bytes + 2 + mtu - 1) / mtu
        let perRecord = (0..<pdus).reduce(0) { $0 + ((min(mtu, bytes + 2 - $1 * mtu) + 4) + payload - 1) / payload }
        var arrived: [Double] = []
        var left = perRecord
        var time = 0.0
        while arrived.count < sent.count {
            time += interval
            if let pause, time.truncatingRemainder(dividingBy: pause.every) < pause.length { continue }
            for _ in 0..<packets {
                guard arrived.count < sent.count, sent[arrived.count] <= time else { break }
                if Double.random(in: 0..<1, using: &dice) < loss { break }
                left -= 1
                if left == 0 {
                    arrived.append(time)
                    left = perRecord
                }
            }
        }
        return arrived
    }

    /// kbit/s of records the model can carry.
    var capacity: Double {
        let count = 2000
        let arrived = deliver([Double](repeating: 0, count: count))
        return Double(count * Self.record * 8) / arrived.last!
    }

    static let all = [
        AirModel(name: "good, 15 ms", interval: 15),
        AirModel(name: "good, 30 ms"),
        AirModel(name: "45 ms", interval: 45),
        AirModel(name: "30 ms, 10 % loss", loss: 0.1),
        AirModel(name: "30 ms, 30 % loss", loss: 0.3),
        AirModel(name: "30 ms, pauses of 60 ms", loss: 0.05, pause: (500, 60)),
        AirModel(name: "30 ms, pauses of 120 ms", loss: 0.05, pause: (2000, 120)),
        AirModel(name: "30 ms, pauses of 200 ms", loss: 0.1, pause: (5000, 200)),
        AirModel(name: "small packets", interval: 15, packets: 6, loss: 0.05, payload: 27, mtu: 23),
        AirModel(name: "small packets, 30 ms", packets: 8, loss: 0.05, payload: 27, mtu: 23),
    ]
}

/// What somebody hears over an ``AirModel``.
struct Heard {
    var underruns = 0, gaps = 0, skipped = 0, late = 0, silent = 0
    /// Mean, from the capture of a frame to its playing.
    var delay = 0.0
    var worst = 0.0
    var target = 0

    /// - Parameter burst: Frames that the capture gives at once: three on the test phone.
    init(_ air: AirModel, frames: Int = 15_000, burst: Int = 3, seed: UInt64 = 1) {
        // Frame i exists at the end of its burst.
        let captured = (0..<frames).map { Double(($0 / burst + 1) * burst * 20) }
        let arrived = air.deliver(captured, seed: seed)
        var buffer = JitterBuffer()
        var next = 0
        var delays: [Double] = []
        for tick in 0..<frames {
            let now = Double(tick * 20)
            while next < frames, arrived[next] <= now {
                buffer.insert(Data([UInt8(next >> 8), UInt8(next & 0xff)]), index: UInt32(next), now: .milliseconds(arrived[next]))
                next += 1
            }
            switch buffer.pull() {
            case .frame(let data):
                // From the moment the sound was spoken, not from the end of its burst.
                let index = Int(data[0]) << 8 | Int(data[1])
                delays.append(now + 20 - Double((index + 1) * 20))
            case .gap, .empty: silent += 1
            }
        }
        let statistics = buffer.statistics
        (underruns, gaps, skipped, late) = (statistics.underruns, statistics.gaps, statistics.skipped, statistics.late)
        delay = delays.reduce(0, +) / Double(max(1, delays.count))
        worst = delays.max() ?? 0
        target = buffer.target
    }
}
