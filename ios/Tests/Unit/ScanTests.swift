import CryptoKit
import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// Invented codes. The key is a real point, so the protocol package accepts them.
enum PairingCodes {
    static let valid = make(phone: 1, expiry: 1_900_000_000)
    static let other = make(phone: 2, expiry: 1_900_000_000)

    static func make(phone: UInt8, expiry: Int64) -> String {
        func base64url(_ data: Data) -> String {
            data.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        }
        let key = try! P256.KeyAgreement.PrivateKey(rawRepresentation: Data(repeating: phone, count: 32)).publicKey.x963Representation
        return "simbridge://pair?v=1&k=\(base64url(key))&id=\(base64url(Data(repeating: phone, count: 16)))&c=\(base64url(Data(repeating: 9, count: 16)))&e=\(expiry)"
    }
}

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct ScanTests {
    @Test func theInventedCodesAreValid() throws {
        #expect(throws: Never.self) { try PairingOffer(url: PairingCodes.valid) }
    }

    @Test func otherCodesAreRejectedAndRepeatsIgnored() {
        var filter = ScannedCodeFilter()
        func expect(_ code: String, _ verdict: ScannedCodeFilter.Verdict, sourceLocation: SourceLocation = #_sourceLocation) {
            let actual = filter.scanned(code)
            #expect(actual == verdict, sourceLocation: sourceLocation)
        }
        expect("https://example.com", .reject)
        expect("simbridge://other", .reject)
        expect("", .reject)
        expect(PairingCodes.valid, .pair(PairingCodes.valid))
        expect(PairingCodes.valid, .ignore)
        expect(PairingCodes.other, .ignore)
        filter.reset(mayRepeat: false)
        expect(PairingCodes.valid, .ignore)
        expect(PairingCodes.other, .pair(PairingCodes.other))
        filter.reset(mayRepeat: true)
        expect(PairingCodes.other, .pair(PairingCodes.other))
    }

    @Test func pairsWithTheFirstCode() async {
        var codes: [String] = []
        let scan = PairingScanModel { code throws(PairingProblem) in codes.append(code) }
        scan.cameraAccess(.allowed, hasCamera: true)
        #expect(scan.phase == .searching)
        await scan.cameraEvent(.code("https://example.com"))
        #expect(scan.phase == .searching && scan.showsWrongCode)
        await scan.cameraEvent(.code(PairingCodes.valid))
        #expect(scan.phase == .paired && !scan.showsWrongCode && codes == [PairingCodes.valid])
        await scan.cameraEvent(.code(PairingCodes.other))
        #expect(codes.count == 1)
    }

    @Test func aFailureIsShownAndScanningGoesOnWhenAsked() async {
        var problem: PairingProblem? = .notAPairingCode
        var attempts = 0
        let scan = PairingScanModel { _ throws(PairingProblem) in
            attempts += 1
            if let problem { throw problem }
        }
        scan.cameraAccess(.allowed, hasCamera: true)
        await scan.cameraEvent(.code(PairingCodes.valid))
        #expect(scan.phase == .failed(.notAPairingCode))
        await scan.cameraEvent(.code(PairingCodes.other))
        #expect(attempts == 1, "only after Scan Again")
        // Coming back from Settings does not hide the problem.
        scan.cameraAccess(.allowed, hasCamera: true)
        #expect(scan.phase == .failed(.notAPairingCode))
        scan.scanAgain()
        await scan.cameraEvent(.code(PairingCodes.valid))
        #expect(attempts == 1 && scan.phase == .searching)
        problem = nil
        await scan.cameraEvent(.code(PairingCodes.other))
        #expect(scan.phase == .paired)
    }

    @Test func cameraStates() async {
        let scan = PairingScanModel { _ throws(PairingProblem) in }
        #expect(scan.phase == .askingForCamera)
        await scan.scanned("")
        scan.cameraAccess(.denied, hasCamera: true)
        #expect(scan.phase == .cameraDenied)
        await scan.cameraEvent(.code(PairingCodes.valid))
        #expect(scan.phase == .cameraDenied)
        scan.cameraAccess(.restricted, hasCamera: true)
        #expect(scan.phase == .cameraRestricted)
        scan.cameraAccess(.allowed, hasCamera: false)
        #expect(scan.phase == .noCamera)
        scan.cameraAccess(.allowed, hasCamera: true)
        await scan.cameraEvent(.interrupted)
        #expect(scan.phase == .interrupted)
        await scan.cameraEvent(.running)
        #expect(scan.phase == .searching)
        await scan.cameraEvent(.failed)
        #expect(scan.phase == .noCamera)
    }

    @Test func problems() {
        func problem(_ error: any Error, _ bluetooth: BluetoothAvailability = .ready) -> PairingProblem {
            var status = LinkStatus()
            status.bluetooth = bluetooth
            return PairingProblem(error, status: status)
        }
        #expect(problem(LinkError.invalidPairingCode, .poweredOff) == .notAPairingCode)
        #expect(problem(LinkError.unsupportedPairingCode) == .newerApp)
        #expect(problem(LinkError.expiredPairingCode) == .expired)
        #expect(problem(LinkError.alreadyPaired) == .alreadyPaired)
        #expect(problem(LinkError.secureEnclave) == .thisPhone && problem(LinkError.storage(-1)) == .thisPhone)
        #expect(problem(LinkError.pairingFailed) == .noAnswer)
        #expect(problem(LinkError.pairingFailed, .poweredOff) == .bluetoothOff)
        #expect(problem(LinkError.pairingFailed, .unauthorized) == .bluetoothDenied)
        #expect(PairingProblem.bluetoothDenied.needsSettings && !PairingProblem.noAnswer.needsSettings)
    }
}
