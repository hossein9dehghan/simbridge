import os
import SimBridgeProtocol

/// What went into and out of the connections since the process began, control and sound together. Counted here, not by the system: it
/// shows what this code did, and proves nothing about code that does not count.
public final class LinkBytes: Sendable {
    public struct Count: Sendable, Equatable, Codable {
        public var sent: UInt64
        public var received: UInt64

        public init(sent: UInt64 = 0, received: UInt64 = 0) {
            self.sent = sent
            self.received = received
        }
    }

    public struct Counts: Sendable, Equatable, Codable {
        /// GATT and L2CAP.
        public var bluetooth = Count()
        /// TCP in the local network.
        public var network = Count()

        public init(bluetooth: Count = Count(), network: Count = Count()) {
            self.bluetooth = bluetooth
            self.network = network
        }
    }

    public static let shared = LinkBytes()

    private let counts = OSAllocatedUnfairLock(initialState: Counts())

    public var now: Counts { counts.withLock { $0 } }

    func add(sent: Int = 0, received: Int = 0, on kind: TransportKind) {
        counts.withLock { counts in
            switch kind {
            case .ble:
                counts.bluetooth.sent += UInt64(sent)
                counts.bluetooth.received += UInt64(received)
            case .tcp:
                counts.network.sent += UInt64(sent)
                counts.network.received += UInt64(received)
            }
        }
    }
}
