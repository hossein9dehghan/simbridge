import Foundation
import SimBridgeProtocol

nonisolated extension FileRules {
    static func pieceLimit(_ transport: Transport) -> Int { transport == .wifi ? 64 << 10 : 4 << 10 }
}

/// One file on its way between the phones, or just arrived.
nonisolated struct FileTransfer: Identifiable, Codable, Equatable, Sendable {
    enum Direction: String, Codable, Sendable { case toPhone, fromPhone }

    enum State: String, Codable, Sendable {
        /// To the phone: not offered there yet.
        case queued
        case asking, waitingForWifi, running, done, refused, cancelled, failed, expired

        var isOver: Bool {
            switch self {
            case .queued, .asking, .waitingForWifi, .running: false
            case .done, .refused, .cancelled, .failed, .expired: true
            }
        }
    }

    enum Failure: String, Codable, Sendable { case tooLarge, noSpace, damaged, sourceGone, storage, tooMany, other }

    let id: String
    let direction: Direction
    var name: String
    var type: String
    var size: Int64
    var sha256: Data
    var state: State
    var failure: Failure?
    var received: Int64 = 0
    var createdAt: Date
    var movedAt: Date
    /// In the folder that the Files app shows.
    var savedName: String?
    /// The end has not been told to the phone yet.
    var needsTelling = false

    var isOver: Bool { state.isOver }
    var isIncoming: Bool { direction == .fromPhone }
    var fraction: Double { size > 0 ? min(1, Double(received) / Double(size)) : 0 }
}

nonisolated extension FileTransfer.State {
    init?(_ state: SBFileState.State) {
        switch state {
        case .asking: self = .asking
        case .waitingForWifi: self = .waitingForWifi
        case .running: self = .running
        case .done: self = .done
        case .refused: self = .refused
        case .cancelled: self = .cancelled
        case .failed: self = .failed
        case .expired: self = .expired
        default: return nil
        }
    }

    var message: SBFileState.State {
        switch self {
        case .queued, .asking: .asking
        case .waitingForWifi: .waitingForWifi
        case .running: .running
        case .done: .done
        case .refused: .refused
        case .cancelled: .cancelled
        case .failed: .failed
        case .expired: .expired
        }
    }
}

nonisolated extension FileTransfer.Failure {
    init(_ failure: SBFileState.Failure) {
        self = switch failure {
        case .tooLarge: .tooLarge
        case .noSpace: .noSpace
        case .damaged: .damaged
        case .sourceGone: .sourceGone
        case .storage: .storage
        case .tooMany: .tooMany
        default: .other
        }
    }

    var message: SBFileState.Failure {
        switch self {
        case .tooLarge: .tooLarge
        case .noSpace: .noSpace
        case .damaged: .damaged
        case .sourceGone: .sourceGone
        case .storage: .storage
        case .tooMany: .tooMany
        case .other: .unspecified
        }
    }
}
