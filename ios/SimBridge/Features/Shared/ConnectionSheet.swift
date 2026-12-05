import SimBridgeProtocol
import SwiftUI

/// Opened from the connection symbol.
struct ConnectionSheet: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ConnectionView()
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) { Button(role: .close) { dismiss() } }
                }
        }
        .presentationDetents([.large])
    }
}

/// The state in plain words and the step that fixes it, the Android phone, and how the phones may be connected.
struct ConnectionView: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        List {
            Section {
                VStack(alignment: .leading, spacing: Spacing.s) {
                    HStack(spacing: Spacing.m) {
                        ConnectionSymbol(state: model.connection).font(.title2)
                        model.connectionSummary.font(.headline)
                    }
                    Text(model.connection.guidance(model.connectionMode))
                        .font(.subheadline)
                        .foregroundStyle(Palette.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .padding(.vertical, Spacing.xs)
                .accessibilityElement(children: .combine)
                if model.connection == .bluetoothDenied || model.connection == .wifiDenied || (model.connection.isUsable && showsWifiDenied) {
                    Button("Open Settings", action: openAppSettings)
                } else if model.connection == .connecting {
                    HStack(spacing: Spacing.s) {
                        ProgressView()
                        Text("Reconnecting…").foregroundStyle(Palette.textSecondary)
                    }
                } else if model.connection.canRetry {
                    Button("Try Again") { model.reconnect() }
                }
            }

            if !hints.isEmpty {
                Section {
                    ForEach(hints) { CheckRow(hint: $0) }
                }
            }

            PhoneSection()

            Section {
                NavigationLink { ModeList() } label: {
                    LabeledContent("Connect with") { Text(model.connectionMode.title) }
                }
                .accessibilityIdentifier("connectWith")
            } footer: {
                Text("The phones talk to each other directly. No servers in between.")
            }
        }
        .navigationTitle("Connection")
        .navigationBarTitleDisplayMode(.inline)
    }

    private var showsWifiDenied: Bool { model.isWifiDenied && model.connectionMode.allows(.tcp) }

    private var hints: [Hint] {
        var hints: [Hint] = []
        let wifiDenied = Hint(
            systemImage: "wifi.slash", title: "Local network is off",
            detail: "Without it only Bluetooth is used. Allow the local network for \(AppBrand.displayName) in Settings to use Wi‑Fi too."
        )
        if let problem = model.soundProblem {
            hints.append(Hint(systemImage: "speaker.slash", title: "Calls have no sound on this iPhone", detail: "\(problem.adviceText)"))
        }
        if model.connection.isUsable, showsWifiDenied { hints.append(wifiDenied) }
        if let problem = model.shownWifiProblem {
            hints.append(Hint(systemImage: "wifi.exclamationmark", title: problem.title, detail: problem.detail))
            if model.connection.isUsable {
                hints.append(Hint(systemImage: "dot.radiowaves.left.and.right", title: "Bluetooth is used instead", detail: "Wi‑Fi is tried again by itself."))
            }
            if model.isVPNOn, problem.canBeVPN {
                hints.append(Hint(
                    systemImage: "network.badge.shield.half.filled", title: "A VPN is on",
                    detail: "Some VPNs block the local network. If Wi‑Fi should be used, allow the local network in the VPN or turn it off."
                ))
            }
        }
        guard !model.connection.isUsable else { return hints }
        let mode = model.connectionMode
        if mode.allows(.ble) {
            hints.append(Hint(
                systemImage: "iphone.radiowaves.left.and.right", title: "Keep both phones close",
                detail: mode.allows(.tcp) ? "Distance and walls weaken Bluetooth. The same Wi‑Fi network can help." : "Distance and walls weaken Bluetooth."
            ))
        }
        hints.append(Hint(systemImage: "power", title: "Check that the Android phone is on", detail: "After a restart, unlock it and open \(AppBrand.displayName) there."))
        if mode.allows(.ble) {
            hints.append(Hint(systemImage: "antenna.radiowaves.left.and.right", title: "Keep Bluetooth on", detail: "Turn it on on both phones."))
        }
        if mode != .automatic {
            hints.append(Hint(
                systemImage: mode.symbol, title: "The connection is limited",
                detail: mode == .wifiOnly ? "It is set to Wi‑Fi only in Settings. With Automatic, Bluetooth helps out." : "It is set to Bluetooth only in Settings. With Automatic, Wi‑Fi helps out."
            ))
        }
        if showsWifiDenied, mode.allows(.ble) { hints.append(wifiDenied) }
        return hints
    }
}

/// What is known about the Android phone.
struct PhoneSection: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        let device = model.device
        Section {
            if let battery = device.battery {
                LabeledContent {
                    HStack(spacing: Spacing.xs) {
                        Text(battery, format: .percent.precision(.fractionLength(0)))
                        Image(systemName: Self.symbol(battery, isCharging: device.isCharging))
                            .foregroundStyle(battery <= 0.2 && !device.isCharging ? Palette.danger : Palette.textSecondary)
                            .accessibilityHidden(true)
                    }
                } label: { Text("Battery") }
            }
            ForEach(device.sims) { sim in
                LabeledContent {
                    HStack(spacing: Spacing.s) {
                        if model.connection.isUsable {
                            Text(verbatim: sim.network)
                            if let level = sim.signal {
                                Image(systemName: "cellularbars", variableValue: Double(level) / 4)
                                    .environment(\.layoutDirection, .leftToRight)
                                    .accessibilityLabel(Text("Signal"))
                                    .accessibilityValue(Text("\(level) of 4 bars"))
                            }
                        }
                    }
                } label: {
                    VStack(alignment: .leading, spacing: Spacing.xxs) {
                        HStack(spacing: Spacing.s) {
                            SimBadge(slot: sim.slot)
                            Text(verbatim: sim.carrier)
                        }
                        if !sim.number.isEmpty { PhoneNumberText(number: sim.number).font(.footnote).foregroundStyle(Palette.textSecondary) }
                    }
                }
            }
            if let lastSync = device.lastSync {
                LabeledContent("Last update") { Text(lastSync, format: .relative(presentation: .named)) }
            }
        } header: {
            if device.battery != nil || !device.sims.isEmpty { Text(verbatim: device.name) }
        }
    }

    static func symbol(_ level: Double, isCharging: Bool) -> String {
        if isCharging { return "battery.100percent.bolt" }
        return switch level {
        case ..<0.13: "battery.0percent"
        case ..<0.38: "battery.25percent"
        case ..<0.63: "battery.50percent"
        case ..<0.88: "battery.75percent"
        default: "battery.100percent"
        }
    }
}

/// A page of its own: a choice changes what is said about the connection, and the rows must not move under the finger.
private struct ModeList: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        List {
            ForEach(ConnectionMode.allCases, id: \.self) { mode in
                ModeRow(mode: mode, isChosen: model.connectionMode == mode) {
                    Haptics.play(.selection)
                    model.setConnectionMode(mode)
                }
            }
        }
        .navigationTitle("Connect with")
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// One way to connect, with what follows from it. The chosen one has the check mark.
private struct ModeRow: View {
    let mode: ConnectionMode
    let isChosen: Bool
    let choose: () -> Void

    var body: some View {
        Button(action: choose) {
            HStack(spacing: Spacing.m) {
                VStack(alignment: .leading, spacing: Spacing.xxs) {
                    Text(mode.title).foregroundStyle(Palette.textPrimary)
                    Text(mode.consequence)
                        .font(.footnote)
                        .foregroundStyle(Palette.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: Spacing.s)
                Image(systemName: "checkmark")
                    .fontWeight(.semibold)
                    .opacity(isChosen ? 1 : 0)
                    .accessibilityHidden(true)
            }
            .contentShape(Rectangle())
        }
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(isChosen ? .isSelected : [])
        .accessibilityIdentifier("mode.\(mode.rawValue)")
    }
}

private struct Hint: Identifiable {
    let systemImage: String
    let title: LocalizedStringKey
    let detail: LocalizedStringKey
    var id: String { systemImage }
}

private struct CheckRow: View {
    let hint: Hint

    var body: some View {
        Label {
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(hint.title)
                Text(hint.detail).font(.footnote).foregroundStyle(Palette.textSecondary)
            }
            .fixedSize(horizontal: false, vertical: true)
        } icon: {
            Image(systemName: hint.systemImage).foregroundStyle(Palette.textPrimary)
        }
        .accessibilityElement(children: .combine)
    }
}
