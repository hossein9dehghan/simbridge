@preconcurrency import CoreBluetooth
import Foundation
import SimBridgeProtocol

/// ``BLECentral`` on CoreBluetooth. Everything runs on one serial queue, which is also the actor's executor.
actor CoreBluetoothCentral: BLECentral {
    private enum Operation: Hashable { case discover, readInfo, notify, write, l2cap, signal }
    private struct Key: Hashable {
        let id: UUID
        let operation: Operation
    }
    private enum Outcome {
        case done
        case value(Data)
        case signal(Int)
        case channel(CBL2CAPChannel)
    }
    private struct Pending {
        let token: UInt64
        let continuation: CheckedContinuation<Outcome, any Error>
    }

    nonisolated let queue = DispatchSerialQueue(label: "dev.simbridge.ble")
    private var handler: @Sendable (BLEEvent) -> Void = { _ in }
    /// `handler` runs; what it causes comes after it.
    private var isHandling = false
    private var waiting: [BLEEvent] = []
    nonisolated var unownedExecutor: UnownedSerialExecutor { queue.asUnownedSerialExecutor() }

    private let restoreIdentifier: String?
    private var manager: CBCentralManager?
    private var delegate: Delegate?
    /// Peripherals must be retained while in use.
    private var peripherals: [UUID: CBPeripheral] = [:]
    private var pending: [Key: Pending] = [:]
    private var nextToken: UInt64 = 0

    private static let serviceID = CBUUID(nsuuid: BLEIdentifiers.service)
    private static let infoID = CBUUID(nsuuid: BLEIdentifiers.info)
    private static let rxID = CBUUID(nsuuid: BLEIdentifiers.rx)
    private static let txID = CBUUID(nsuuid: BLEIdentifiers.tx)

    /// - Parameter restoreIdentifier: Enables state restoration; needs the `bluetooth-central` background mode.
    init(restoreIdentifier: String?) {
        self.restoreIdentifier = restoreIdentifier
        queue.setSpecific(key: Self.mark, value: ObjectIdentifier(self))
    }

    // MARK: - BLECentral

    nonisolated func handleEvents(_ handler: @escaping @Sendable (BLEEvent) -> Void) { onQueue { $0.handler = handler } }
    nonisolated func start() { onQueue { $0.startManager() } }
    nonisolated func scan() { onQueue { $0.startScan() } }
    nonisolated func stopScan() { onQueue { $0.endScan() } }
    nonisolated func connect(_ id: UUID, delay: Duration?) { onQueue { $0.startConnect(id, delay) } }
    nonisolated func cancel(_ id: UUID) { onQueue { $0.endConnection(id) } }

    func connectedPeripherals() -> [UUID] {
        guard let manager, manager.state == .poweredOn else { return [] }
        let found = manager.retrieveConnectedPeripherals(withServices: [Self.serviceID])
        for peripheral in found { adopt(peripheral) }
        return found.map(\.identifier)
    }

    func discover(_ id: UUID) async throws {
        _ = try await perform(.discover, on: id) { $0.discoverServices([Self.serviceID]) }
    }

    func signal(_ id: UUID) async -> Int? {
        guard case .signal(let value) = try? await perform(.signal, on: id, { $0.readRSSI() }) else { return nil }
        return value
    }

    func readInfo(_ id: UUID) async throws -> Data {
        let outcome = try await perform(.readInfo, on: id) { peripheral in
            peripheral.readValue(for: try Self.characteristic(Self.infoID, of: peripheral))
        }
        guard case .value(let value) = outcome else { throw LinkError.transport }
        return value
    }

    func enableNotifications(_ id: UUID) async throws {
        _ = try await perform(.notify, on: id) { peripheral in
            peripheral.setNotifyValue(true, for: try Self.characteristic(Self.txID, of: peripheral))
        }
    }

    /// The `withResponse` maximum is always 512 because iOS would use long writes; a fragment must fit
    /// one ATT write, and that is the `withoutResponse` maximum (ATT_MTU - 3).
    func writeLimit(_ id: UUID) throws -> Int {
        guard let peripheral = peripherals[id] else { throw LinkError.transport }
        return peripheral.maximumWriteValueLength(for: .withoutResponse)
    }

    func write(_ value: Data, to id: UUID) async throws {
        _ = try await perform(.write, on: id) { peripheral in
            peripheral.writeValue(value, for: try Self.characteristic(Self.rxID, of: peripheral), type: .withResponse)
        }
    }

    func openL2CAP(_ id: UUID, psm: UInt16) async throws -> any ByteStream {
        let outcome = try await perform(.l2cap, on: id) { $0.openL2CAPChannel(CBL2CAPPSM(psm)) }
        guard case .channel(let channel) = outcome,
              let input = channel.inputStream, let output = channel.outputStream else { throw LinkError.transport }
        return StreamByteChannel(input: input, output: output, owner: channel)
    }

    // MARK: - Operations

    /// Keeps the order of calls, unlike unstructured tasks. At once when it is called on the queue, that is, from a callback:
    /// what must be asked of the system then is asked before the callback returns.
    private nonisolated func onQueue(_ body: @escaping @Sendable (isolated CoreBluetoothCentral) -> Void) {
        if DispatchQueue.getSpecific(key: Self.mark) == ObjectIdentifier(self) { return assumeIsolated { body($0) } }
        queue.async { self.assumeIsolated { body($0) } }
    }

    private nonisolated static let mark = DispatchSpecificKey<ObjectIdentifier>()

    /// On the queue.
    private func emit(_ event: BLEEvent) {
        waiting.append(event)
        guard !isHandling else { return }
        isHandling = true
        defer { isHandling = false }
        while !waiting.isEmpty { handler(waiting.removeFirst()) }
    }

    private func perform(
        _ operation: Operation,
        on id: UUID,
        _ body: (CBPeripheral) throws -> Void
    ) async throws -> Outcome {
        let key = Key(id: id, operation: operation)
        guard let peripheral = peripherals[id], peripheral.state == .connected, pending[key] == nil else {
            throw LinkError.transport
        }
        nextToken += 1
        let token = nextToken
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Outcome, any Error>) in
                pending[key] = Pending(token: token, continuation: continuation)
                do { try body(peripheral) } catch { finish(key, .failure(error)) }
            }
        } onCancel: {
            onQueue { central in
                if central.pending[key]?.token == token { central.finish(key, .failure(CancellationError())) }
            }
        }
    }

    private func finish(_ key: Key, _ result: Result<Outcome, any Error>) {
        guard let entry = pending.removeValue(forKey: key) else { return }
        entry.continuation.resume(with: result)
    }

    private func finish(_ operation: Operation, _ id: UUID, _ error: (any Error)?, _ outcome: Outcome = .done) {
        finish(Key(id: id, operation: operation), error == nil ? .success(outcome) : .failure(LinkError.transport))
    }

    private func failAll(_ id: UUID) {
        for key in pending.keys where key.id == id { finish(key, .failure(LinkError.transport)) }
    }

    private static func characteristic(_ uuid: CBUUID, of peripheral: CBPeripheral) throws -> CBCharacteristic {
        guard let service = peripheral.services?.first(where: { $0.uuid == serviceID }),
              let characteristic = service.characteristics?.first(where: { $0.uuid == uuid }) else {
            throw LinkError.transport
        }
        return characteristic
    }

    // MARK: - Manager

    private func startManager() {
        guard manager == nil else { return }
        let delegate = Delegate(central: self)
        self.delegate = delegate
        var options: [String: Any] = [CBCentralManagerOptionShowPowerAlertKey: false]
        if let restoreIdentifier { options[CBCentralManagerOptionRestoreIdentifierKey] = restoreIdentifier }
        manager = CBCentralManager(delegate: delegate, queue: queue, options: options)
    }

    private func startScan() {
        guard let manager, manager.state == .poweredOn else { return }
        manager.stopScan()
        manager.scanForPeripherals(withServices: [Self.serviceID])
    }

    private func endScan() {
        guard let manager, manager.state == .poweredOn else { return }
        manager.stopScan()
    }

    private func startConnect(_ id: UUID, _ delay: Duration?) {
        guard let manager, manager.state == .poweredOn else { return }
        guard let peripheral = peripherals[id] ?? manager.retrievePeripherals(withIdentifiers: [id]).first else {
            emit(.connectFailed(id))
            return
        }
        adopt(peripheral)
        var options: [String: Any] = [:]
        if let delay { options[CBConnectPeripheralOptionStartDelayKey] = NSNumber(value: max(1, Int((delay / .seconds(1)).rounded(.up)))) }
        manager.connect(peripheral, options: options.isEmpty ? nil : options)
    }

    private func endConnection(_ id: UUID) {
        failAll(id)
        guard let manager, manager.state == .poweredOn, let peripheral = peripherals[id] else { return }
        manager.cancelPeripheralConnection(peripheral)
    }

    private func adopt(_ peripheral: CBPeripheral) {
        peripherals[peripheral.identifier] = peripheral
        peripheral.delegate = delegate
    }

    // MARK: - Callbacks

    fileprivate func stateChanged(_ state: CBManagerState) {
        let availability: BluetoothAvailability
        switch state {
        case .poweredOn: availability = .ready
        case .poweredOff: availability = .poweredOff
        case .unauthorized: availability = .unauthorized
        case .unsupported: availability = .unsupported
        default: availability = .unknown
        }
        if state != .poweredOn {
            for key in pending.keys { finish(key, .failure(LinkError.transport)) }
            peripherals = [:]
        }
        // First, so that nobody connects to a restored peripheral before its old connection is dropped.
        if state == .poweredOn, let restored {
            emit(.restored(connected: restored.connected, connecting: restored.connecting))
            self.restored = nil
        }
        emit(.availability(availability))
    }

    private var restored: (connected: [UUID], connecting: [UUID])?

    fileprivate func willRestore(_ found: [CBPeripheral]) {
        for peripheral in found { adopt(peripheral) }
        restored = (
            found.filter { $0.state == .connected || $0.state == .disconnecting }.map(\.identifier),
            found.filter { $0.state == .connecting }.map(\.identifier)
        )
    }

    fileprivate func didDiscover(_ peripheral: CBPeripheral) {
        // Bound what strangers can make us keep.
        if peripherals.count > 256 {
            peripherals = peripherals.filter { $0.value.state != .disconnected }
        }
        adopt(peripheral)
        emit(.discovered(peripheral.identifier))
    }

    fileprivate func didConnect(_ peripheral: CBPeripheral) {
        emit(.connected(peripheral.identifier))
    }

    fileprivate func didFailToConnect(_ peripheral: CBPeripheral) {
        failAll(peripheral.identifier)
        emit(.connectFailed(peripheral.identifier))
    }

    fileprivate func didDisconnect(_ peripheral: CBPeripheral, _ error: (any Error)?) {
        failAll(peripheral.identifier)
        emit(.disconnected(peripheral.identifier, Self.reason(error)))
    }

    private static func reason(_ error: (any Error)?) -> DisconnectReason {
        guard let error else { return .local }
        switch (error as? CBError)?.code {
        case .connectionTimeout: return .timeout
        case .peripheralDisconnected: return .remote
        default: return .other
        }
    }

    fileprivate func didDiscoverServices(_ peripheral: CBPeripheral, _ error: (any Error)?) {
        guard error == nil, let service = peripheral.services?.first(where: { $0.uuid == Self.serviceID }) else {
            return finish(.discover, peripheral.identifier, LinkError.transport)
        }
        peripheral.discoverCharacteristics([Self.infoID, Self.rxID, Self.txID], for: service)
    }

    fileprivate func didDiscoverCharacteristics(_ peripheral: CBPeripheral, _ error: (any Error)?) {
        func has(_ uuid: CBUUID, _ property: CBCharacteristicProperties) -> Bool {
            (try? Self.characteristic(uuid, of: peripheral))?.properties.contains(property) ?? false
        }
        let complete = error == nil
            && has(Self.infoID, .read) && has(Self.rxID, .write) && has(Self.txID, .notify)
        finish(.discover, peripheral.identifier, complete ? nil : LinkError.transport)
    }

    fileprivate func didUpdateValue(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic, _ error: (any Error)?) {
        switch characteristic.uuid {
        case Self.infoID:
            finish(.readInfo, peripheral.identifier, error, .value(characteristic.value ?? Data()))
        case Self.txID:
            if error == nil, let value = characteristic.value {
                emit(.notification(peripheral.identifier, value))
            } else {
                endConnection(peripheral.identifier)
            }
        default:
            break
        }
    }

    fileprivate func didUpdateNotificationState(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic, _ error: (any Error)?) {
        guard characteristic.uuid == Self.txID else { return }
        let on = error == nil && characteristic.isNotifying
        finish(.notify, peripheral.identifier, on ? nil : LinkError.transport)
        if !on { endConnection(peripheral.identifier) }
    }

    fileprivate func didWrite(_ peripheral: CBPeripheral, _ characteristic: CBCharacteristic, _ error: (any Error)?) {
        guard characteristic.uuid == Self.rxID else { return }
        finish(.write, peripheral.identifier, error)
    }

    fileprivate func didModifyServices(_ peripheral: CBPeripheral, _ invalidated: [CBService]) {
        guard invalidated.contains(where: { $0.uuid == Self.serviceID }) else { return }
        endConnection(peripheral.identifier)
    }

    fileprivate func didOpen(_ peripheral: CBPeripheral, _ channel: CBL2CAPChannel?, _ error: (any Error)?) {
        guard error == nil, let channel else { return finish(.l2cap, peripheral.identifier, LinkError.transport) }
        finish(.l2cap, peripheral.identifier, nil, .channel(channel))
    }

    /// CoreBluetooth calls it on `queue`, which is the actor's executor.
    private final class Delegate: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, Sendable {
        private let central: Weak

        init(central: CoreBluetoothCentral) { self.central = Weak(central) }

        private struct Weak: Sendable {
            weak let value: CoreBluetoothCentral?
            init(_ value: CoreBluetoothCentral) { self.value = value }
        }

        private func forward(_ body: @Sendable (isolated CoreBluetoothCentral) -> Void) {
            central.value?.assumeIsolated { body($0) }
        }

        func centralManagerDidUpdateState(_ manager: CBCentralManager) {
            forward { $0.stateChanged(manager.state) }
        }

        func centralManager(_ manager: CBCentralManager, willRestoreState state: [String: Any]) {
            let found = state[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] ?? []
            forward { $0.willRestore(found) }
        }

        func centralManager(
            _ manager: CBCentralManager, didDiscover peripheral: CBPeripheral,
            advertisementData: [String: Any], rssi: NSNumber
        ) {
            forward { $0.didDiscover(peripheral) }
        }

        func centralManager(_ manager: CBCentralManager, didConnect peripheral: CBPeripheral) {
            forward { $0.didConnect(peripheral) }
        }

        func centralManager(_ manager: CBCentralManager, didFailToConnect peripheral: CBPeripheral, error: (any Error)?) {
            forward { $0.didFailToConnect(peripheral) }
        }

        func centralManager(_ manager: CBCentralManager, didDisconnectPeripheral peripheral: CBPeripheral, error: (any Error)?) {
            forward { $0.didDisconnect(peripheral, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: (any Error)?) {
            forward { $0.didDiscoverServices(peripheral, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: (any Error)?) {
            forward { $0.didDiscoverCharacteristics(peripheral, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didReadRSSI RSSI: NSNumber, error: (any Error)?) {
            let value = RSSI.intValue
            forward { $0.finish(.signal, peripheral.identifier, error, .signal(value)) }
        }

        func peripheral(_ peripheral: CBPeripheral, didUpdateValueFor characteristic: CBCharacteristic, error: (any Error)?) {
            forward { $0.didUpdateValue(peripheral, characteristic, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didUpdateNotificationStateFor characteristic: CBCharacteristic, error: (any Error)?) {
            forward { $0.didUpdateNotificationState(peripheral, characteristic, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didWriteValueFor characteristic: CBCharacteristic, error: (any Error)?) {
            forward { $0.didWrite(peripheral, characteristic, error) }
        }

        func peripheral(_ peripheral: CBPeripheral, didModifyServices invalidatedServices: [CBService]) {
            forward { $0.didModifyServices(peripheral, invalidatedServices) }
        }

        func peripheral(_ peripheral: CBPeripheral, didOpen channel: CBL2CAPChannel?, error: (any Error)?) {
            forward { $0.didOpen(peripheral, channel, error) }
        }
    }
}
