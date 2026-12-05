import Foundation
import SwiftProtobuf

/// Recognizes SmsReceived and SmsStatus messages that the phone sends again (transport.md, "Session rules"):
/// SmsReceived by `SmsMessage.id` and `date_ms` (Android may reuse the id of a deleted message), SmsStatus by its content.
///
/// The phone repeats what was not acknowledged when the session that carried it closed. An Ack is due only
/// after the app has stored the message, so a repeat can arrive before that: it is dropped, and the later Ack
/// goes to every place the message came from. Kept in memory only; the app must store messages by id and date anyway.
public struct RepeatFilter<Origin: Sendable>: Sendable {
    /// Identifies one message.
    public enum Key: Sendable, Hashable {
        case received(id: Int64, dateMs: UInt64 = 0)
        case status(content: Data)
        /// SmsReceived without an id (0 = not set): treating 0 as an id would lose messages.
        case receivedWithoutID(content: Data)
    }

    public enum Verdict: Sendable, Equatable {
        /// Not a message that is acknowledged. Deliver it.
        case ordinary
        /// New. Deliver it; ``acknowledge(_:)`` when it is stored.
        case new(Key)
        /// A repeat that is not stored yet. Drop it.
        case waiting
        /// A repeat that is stored already. Drop it and acknowledge it now.
        case stored
    }

    private enum Entry: Sendable {
        case waiting([Origin])
        case stored
    }

    private let capacity: Int
    private var entries: [Key: Entry] = [:]
    /// Keys from oldest to newest.
    private var order: [Key] = []

    public init(capacity: Int = 1024) { self.capacity = max(capacity, 1) }

    /// - Parameter origin: Where an Ack for this copy must go.
    public mutating func receive(_ envelope: SBEnvelope, from origin: Origin) -> Verdict {
        let key: Key
        switch envelope.payload {
        case .smsReceived(let sms):
            key = sms.message.id != 0
                ? .received(id: sms.message.id, dateMs: sms.message.dateMs)
                : .receivedWithoutID(content: Self.content(sms))
        case .smsStatus(let status):
            key = .status(content: Self.content(status))
        default:
            return .ordinary
        }
        switch entries[key] {
        case .waiting(let origins):
            entries[key] = .waiting(origins + [origin])
            return .waiting
        case .stored:
            return .stored
        case nil:
            if order.count >= capacity { entries[order.removeFirst()] = nil }
            entries[key] = .waiting([origin])
            order.append(key)
            return .new(key)
        }
    }

    private static func content(_ message: any SwiftProtobuf.Message) -> Data {
        var options = BinaryEncodingOptions()
        options.useDeterministicOrdering = true
        // Proto3 messages have no required fields, so serializing a received one cannot fail.
        return (try? message.serializedBytes(options: options)) ?? Data()
    }

    /// The message is stored. Returns where to send the Acks; empty when that was done before.
    public mutating func acknowledge(_ key: Key) -> [Origin] {
        guard case .waiting(let origins) = entries[key] else { return [] }
        entries[key] = .stored
        return origins
    }
}
