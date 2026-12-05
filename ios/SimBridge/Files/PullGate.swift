import Foundation
import SimBridgeLink
import SimBridgeProtocol

/// Asks the phone for pieces of files, pictures and icons, within the limits of files.md: so many at once as the transport allows, nothing over
/// Bluetooth during a call, and little over Wi-Fi.
final class PullGate {
    struct Timing: Sendable {
        var busy: Duration = .seconds(2)
        /// During a call, between an answer and the next question.
        var callGap: Duration = .milliseconds(100)
        var answer: Duration = .seconds(30)
    }

    enum Problem: Error, Equatable {
        /// No session now.
        case notConnected
        /// Over Bluetooth, and a call is live.
        case call
        /// The session went away under it, or did not answer: again on the next one.
        case interrupted
        /// Not now: again in a moment or over Wi-Fi.
        case busy
        case gone
        case notAllowed
        /// The phone does not know it yet.
        case needsUpdate
        /// Not what was asked for.
        case wrong
    }

    private let link: any LinkService
    private let timing: Timing
    /// The one for files: Wi-Fi if it is open, also while messages are on Bluetooth, otherwise the active one.
    private(set) var session: UInt64?
    private(set) var transport = Transport.bluetooth
    var isInCall = false { didSet { if oldValue != isInCall { wake() } } }

    private var running = 0
    private var waiting: [CheckedContinuation<Void, Never>] = []
    private var notBefore = ContinuousClock.now

    init(link: any LinkService, timing: Timing = Timing()) {
        self.link = link
        self.timing = timing
    }

    func opened(_ session: UInt64, _ transport: Transport) {
        self.session = session
        self.transport = transport
        notBefore = .now
        wake()
    }

    func closed() {
        session = nil
        wake()
    }

    /// The most that may be asked for at once.
    var pieceLimit: Int { isInCall ? min(FileRules.pieceLimit(transport), FileRules.pieceInCall) : FileRules.pieceLimit(transport) }
    var window: Int { transport == .wifi && !isInCall ? 2 : 1 }

    var isBlockedByCall: Bool { isInCall && transport == .bluetooth }

    /// - Parameter isWhole: A thumbnail or an icon: all of it comes in one answer.
    func pull(_ pull: SBFilePull, isWhole: Bool = false) async throws(Problem) -> SBFileChunk {
        try await enter()
        defer { leave() }
        guard let session else { throw .notConnected }
        if isBlockedByCall { throw .call }
        var pull = pull
        if !isWhole { pull.length = UInt32(min(Int(pull.length), pieceLimit)) }
        var envelope = SBEnvelope()
        envelope.filePull = pull
        let answer: SBEnvelope
        do {
            answer = try await link.request(envelope, onOpen: session, timeout: timing.answer)
        } catch {
            if isInCall { notBefore = .now + timing.callGap }
            switch error {
            case LinkError.remote(.busy):
                notBefore = .now + timing.busy
                throw .busy
            case LinkError.remote(.notFound): throw .gone
            case LinkError.remote(.unsupported): throw .needsUpdate
            case LinkError.remote(.permissionDenied): throw .notAllowed
            case LinkError.remote: throw .wrong
            case LinkError.notConnected: throw .notConnected
            default: throw .interrupted
            }
        }
        if isInCall { notBefore = .now + timing.callGap }
        guard case .fileChunk(let chunk) = answer.payload, chunk.offset == pull.offset, isWhole || chunk.data.count <= Int(pull.length) else { throw .wrong }
        return chunk
    }

    private func enter() async throws(Problem) {
        while true {
            guard session != nil else { throw .notConnected }
            if isBlockedByCall { throw .call }
            if running < window {
                running += 1
                let until = notBefore
                if until > .now { try? await Task.sleep(until: until) }
                return
            }
            await withCheckedContinuation { waiting.append($0) }
        }
    }

    private func leave() {
        running -= 1
        wake()
    }

    private func wake() {
        let all = waiting
        waiting = []
        all.forEach { $0.resume() }
    }
}
