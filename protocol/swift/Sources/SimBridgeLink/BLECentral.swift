import Foundation

/// Why a connection ended, as far as the system says.
public enum DisconnectReason: String, Sendable, Codable {
    /// This side asked for it.
    case local
    /// Nothing was heard for the supervision timeout: out of range, or the radio of the other side is off.
    case timeout
    /// The other side disconnected.
    case remote
    /// Bluetooth was turned off here.
    case bluetoothOff
    case other
}

/// What CoreBluetooth reports, in order.
enum BLEEvent: Sendable {
    case availability(BluetoothAvailability)
    /// iOS relaunched the app and these peripherals were connected, or connecting. Comes before `availability(.ready)`.
    case restored(connected: [UUID], connecting: [UUID])
    case discovered(UUID)
    case connected(UUID)
    case connectFailed(UUID)
    /// Also sent for every known connection when Bluetooth turns off.
    case disconnected(UUID, DisconnectReason = .other)
    /// A value of TX.
    case notification(UUID, Data)
}

/// A bidirectional byte stream (an L2CAP channel).
protocol ByteStream: Sendable {
    func receive() async throws -> Data?
    func write(_ data: Data) async throws
    func close()
}

/// The part of a BLE central that SimBridge uses. ``CoreBluetoothCentral`` is the real one.
///
/// Async operations fail when the peripheral disconnects, on ``cancel(_:)`` and on task cancellation.
protocol BLECentral: Sendable {
    /// Where events are handled, and what ``BLEConnector`` runs on: it acts inside the system's callback, because an app that
    /// was woken for it may be suspended soon after.
    var queue: DispatchSerialQueue { get }
    /// Called once, before ``start()``. `handler` is called on ``queue``, in order, and never while it runs.
    func handleEvents(_ handler: @escaping @Sendable (BLEEvent) -> Void)
    /// Creates the manager. The system may ask for Bluetooth permission now.
    func start()
    /// Scans for the SimBridge service. Calling it again begins a new scan, which reports known peripherals again: iOS reports
    /// each one once in a scan.
    func scan()
    func stopScan()
    /// Peripherals that are connected to this device already, with whatever app.
    func connectedPeripherals() async -> [UUID]
    /// Never times out; ends in `connected` or `connectFailed`. Goes on while the app is suspended.
    /// - Parameter delay: The system waits this long before it begins, also while the app is suspended.
    func connect(_ id: UUID, delay: Duration?)
    /// Drops a connection, or stops connecting.
    func cancel(_ id: UUID)
    /// Finds the service and its three characteristics and checks their properties.
    func discover(_ id: UUID) async throws
    func readInfo(_ id: UUID) async throws -> Data
    func enableNotifications(_ id: UUID) async throws
    /// Largest value that fits in one ATT write.
    func writeLimit(_ id: UUID) async throws -> Int
    /// Write with response on RX. Begins on the caller's executor: between the caller's look at the connection and the write
    /// there must be no room for the next connection.
    nonisolated(nonsending) func write(_ value: Data, to id: UUID) async throws
    /// In dBm; nil when it cannot be read.
    func signal(_ id: UUID) async -> Int?
    func openL2CAP(_ id: UUID, psm: UInt16) async throws -> any ByteStream
}

extension BLECentral {
    func signal(_ id: UUID) async -> Int? { nil }
}
