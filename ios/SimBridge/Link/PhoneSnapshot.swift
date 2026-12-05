import Foundation
import SimBridgeProtocol

/// Why calls have no sound on this iPhone: the phone's fixed words (DeviceStatus).
nonisolated enum SoundProblem: String, Sendable, CaseIterable {
    case helperOff = "helper_off"
    case helperStarting = "helper_starting"
    case noWifi = "no_wifi"
    case developerOptionsOff = "developer_options_off"
    case wirelessDebuggingOff = "wireless_debugging_off"
    case otherWifi = "other_wifi"
    case notPaired = "not_paired"
    case notConnected = "not_connected"
    /// Android 10 has no way for it.
    case oldAndroid = "old_android"

    /// Nil when it is ready. A word that this version does not know says only that it is not.
    init?(_ status: SBDeviceStatus) {
        guard !status.callAudioReady else { return nil }
        self = Self(rawValue: status.callAudioUnavailableReason) ?? .notConnected
    }

    /// It is over in a moment, by itself.
    var isPassing: Bool { self == .helperStarting }
}

/// What the phone told about itself last. Stored, so the app can show it while the phone is away.
nonisolated struct PhoneSnapshot: Codable, Equatable, Sendable {
    struct Sim: Codable, Equatable, Sendable {
        var subscriptionID: Int
        var slotIndex: Int
        var name: String
        var carrier: String
        var number: String
    }

    struct Signal: Codable, Equatable, Sendable {
        var subscriptionID: Int
        var level: Int
        var network: String
    }

    var sims: [Sim] = []
    var defaultSubscriptionID = 0
    /// 1...100; nil when the phone did not say.
    var battery: Int?
    var isCharging = false
    var signals: [Signal] = []
    var updatedAt: Date?
    /// Nil also when the phone has not said anything yet.
    var soundProblem: SoundProblem?

    /// Not the sound: it is only true for the connection that told it.
    private enum CodingKeys: CodingKey { case sims, defaultSubscriptionID, battery, isCharging, signals, updatedAt }

    mutating func apply(_ list: SBSimList) {
        sims = list.sims
            .map { Sim(subscriptionID: Int($0.subscriptionID), slotIndex: Int($0.slotIndex), name: $0.displayName, carrier: $0.carrierName, number: $0.number) }
            .sorted { ($0.slotIndex, $0.subscriptionID) < ($1.slotIndex, $1.subscriptionID) }
        defaultSubscriptionID = Int(list.defaultSmsSubscriptionID)
    }

    mutating func apply(_ status: SBDeviceStatus) {
        battery = (1...100).contains(status.batteryPercent) ? Int(status.batteryPercent) : nil
        isCharging = status.charging
        soundProblem = SoundProblem(status)
        signals = status.signals.map { Signal(subscriptionID: Int($0.subscriptionID), level: min(Int($0.level), 4), network: $0.networkType) }
    }

    /// The first two SIMs by slot are SIM 1 and SIM 2. With a single SIM the slot decides.
    func slot(for subscriptionID: Int) -> SimSlot? {
        guard let index = sims.firstIndex(where: { $0.subscriptionID == subscriptionID }) else { return nil }
        if sims.count == 1 { return sims[index].slotIndex == 1 ? .two : .one }
        return SimSlot(rawValue: index + 1)
    }

    func subscriptionID(for slot: SimSlot) -> Int? {
        sims.first { self.slot(for: $0.subscriptionID) == slot }?.subscriptionID
    }

    var defaultSlot: SimSlot? { slot(for: defaultSubscriptionID) ?? sims.first.flatMap { slot(for: $0.subscriptionID) } }

    /// The cards for the screens.
    var cards: [SimCard] {
        sims.compactMap { sim in
            guard let slot = slot(for: sim.subscriptionID) else { return nil }
            let signal = signals.first { $0.subscriptionID == sim.subscriptionID }
            return SimCard(slot: slot, carrier: sim.carrier.isEmpty ? sim.name : sim.carrier, number: sim.number, signal: signal?.level, network: signal?.network ?? "")
        }
    }
}

/// One alert when the phone's battery gets low, and the next only after it was charged.
nonisolated struct LowBatteryAlert: Sendable {
    static let threshold = 20
    private static let rearm = 30
    private(set) var isArmed = true

    /// True when the alert is due now.
    mutating func update(battery: Int?, isCharging: Bool) -> Bool {
        guard let battery else { return false }
        if battery >= Self.rearm || isCharging {
            isArmed = true
            return false
        }
        guard battery <= Self.threshold, isArmed else { return false }
        isArmed = false
        return true
    }
}
