import Foundation

// The lines of a backup, as JSON: one object with one member each. Unknown members are left out when read.

nonisolated struct BackupLine: Codable, Sendable {
    var head: BackupHead?
    var thread: BackupThread?
    var message: BackupMessage?
    var call: BackupCall?
    var end: BackupEnd?
}

/// The first line.
nonisolated struct BackupHead: Codable, Sendable, Equatable {
    var version = 1
    var created: Date
    /// A digest of the Android phone's identity: with the same one, its numbers of messages still mean something.
    var phone: Data?
}

nonisolated struct BackupThread: Codable, Sendable, Equatable {
    var id: UUID
    /// Empty for a group.
    var address: String
    var phoneID: Int
    var isPinned: Bool
    var isComplete: Bool
    var members: [String]?
    var isMuted: Bool?
}

nonisolated struct BackupMessage: Codable, Sendable, Equatable {
    struct MMS: Codable, Sendable, Equatable {
        var id: Int
        var dateMs: Int
        var phoneThreadID: Int
        var sender: String
        var subject: String
        var isTextCut: Bool
        var isNotDownloaded: Bool
        var parts: [MMSPart]
    }

    var thread: UUID
    var date: Date
    var order: Int
    var text: String
    var isOutgoing: Bool
    /// `MessageStatus`.
    var status: Int
    var subscription: Int
    var phoneID: Int
    var phoneDateMs: Int
    var mms: MMS?
}

nonisolated struct BackupCall: Codable, Sendable, Equatable {
    var phoneID: Int
    var dateMs: Int
    var address: String
    var seconds: Int
    /// `CallLogKind`.
    var kind: Int
    var subscription: Int
}

/// The last line: without it, or with other numbers, something is missing.
nonisolated struct BackupEnd: Codable, Sendable, Equatable {
    var threads = 0
    var messages = 0
    var calls = 0
}

nonisolated enum BackupJSON {
    static func encoder() -> JSONEncoder {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .secondsSince1970
        encoder.outputFormatting = .sortedKeys
        return encoder
    }

    static func decoder() -> JSONDecoder {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .secondsSince1970
        return decoder
    }
}
