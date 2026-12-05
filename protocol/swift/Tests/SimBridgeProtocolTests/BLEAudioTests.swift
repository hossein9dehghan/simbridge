import Foundation
import Testing
@testable import SimBridgeProtocol

/// What the jitter buffer makes of links like BLE, with the test phone's bursts of three frames, five minutes each.
@Suite("Sound over BLE, in a model", .timeLimit(.minutes(2)))
struct BLEAudioTests {
    /// Opus, and its records: the link must carry this each way.
    @Test func rate() {
        #expect(AirModel.record * 8 * 50 == 37_600)
        for air in AirModel.all { print("AIR \(air.name): can carry \(Int(air.capacity)) kbit/s") }
    }

    @Test(arguments: zip(AirModel.all, [
        // Mean delay in ms, times it ran empty in 5 minutes, frames without sound.
        (110.0, 0, 10), (110, 0, 10), (130, 0, 10), (180, 6, 40), (290, 80, 800), (230, 4, 30), (240, 4, 30), (260, 60, 400), (150, 2, 15),
        (.infinity, .max, .max),
    ]))
    func delayAndHoles(air: AirModel, limits: (delay: Double, underruns: Int, silent: Int)) {
        for seed: UInt64 in 1...3 {
            let heard = Heard(air, seed: seed)
            print("AIR \(air.name): delay \(Int(heard.delay)) ms, at most \(Int(heard.worst)); ran empty \(heard.underruns)x, \(heard.silent) frames concealed, \(heard.skipped) skipped")
            #expect(heard.delay < limits.delay && heard.underruns <= limits.underruns && heard.silent <= limits.silent)
            #expect(heard.gaps == 0 && heard.late <= heard.skipped + 5, "reliable transport")
        }
    }

    /// The phone's bursts alone cost 60 ms; without them it is shorter.
    @Test func burstsAreTheLargestPart() {
        let air = AirModel(name: "good, 30 ms")
        #expect(Heard(air, burst: 1).delay <= 90)
        #expect(Heard(air, burst: 3).delay <= 110)
    }
}
