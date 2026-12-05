import SwiftUI

/// Settings of the Android phone: the switches as buttons, the rest as rows.
struct ControlsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize
    @State private var asksRestart = false
    @State private var asksRestartAgain = false

    private var controls: PhoneControls { model.controls }

    var body: some View {
        ScrollViewReader { reader in
            list.onAppear {
                guard LaunchOptions.current.isAsking else { return }
                Task {
                    while controls.access == .unknown { try? await Task.sleep(for: .milliseconds(50)) }
                    try? await Task.sleep(for: .seconds(1)) // until the rows are there
                    reader.scrollTo(PhoneControls.Control.restart, anchor: .center)
                    try? await Task.sleep(for: .seconds(1))
                    asksRestart = true
                }
            }
        }
    }

    private var list: some View {
        List {
            if controls.needsUpdate {
                Text("The \(AppBrand.displayName) app on your Android phone can’t be controlled from here yet. Update it there.").foregroundStyle(Palette.textSecondary)
            } else {
                switch controls.access {
                case .allowed:
                    switches
                    sound
                    media
                    network
                    phone
                case .switchedOff: off
                case .unknown: waiting
                }
            }
        }
        .navigationTitle("Controls")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await controls.ask() }
        .task { await controls.ask() }
        .alert("Restart now?", isPresented: $asksRestartAgain) {
            Button("Cancel", role: .cancel) {}
            Button("Restart", role: .destructive) { change(.restart, 1) }
        } message: {
            Text("Until somebody unlocks it, no calls and messages reach this iPhone.")
        }
    }

    private func change(_ control: PhoneControls.Control, _ value: Int) {
        Haptics.play(.tap)
        Task { await controls.set(control, value) }
    }

    private func isDisabled(_ control: PhoneControls.Control) -> Bool {
        !model.connection.isUsable || controls.obstacle(control) != nil
    }

    // MARK: Switches

    private var switches: some View {
        Section {
            GlassGroup(spacing: Spacing.m) {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: typeSize.isAccessibilitySize ? 280 : 150), spacing: Spacing.m)], spacing: Spacing.m) {
                    ForEach(ControlTile.all.filter { controls.has($0.control) }, id: \.control) { tile in
                        TileButton(tile: tile, isOn: controls.isOn(tile.control), isBusy: controls.isBusy(tile.control), isDisabled: isDisabled(tile)) {
                            change(tile.control, controls.isOn(tile.control) ? 0 : 1)
                        }
                    }
                }
            }
            .listRowBackground(Color.clear)
            .listRowInsets(EdgeInsets())
        } footer: {
            notes(ControlTile.all.map(\.control))
        }
    }

    private func isDisabled(_ tile: ControlTile) -> Bool {
        // Over Wi-Fi it would cut the connection that asks for it.
        isDisabled(tile.control) || (tile.control == .wifi && controls.isOn(.wifi) && model.transport == .wifi)
    }

    // MARK: Sound

    @ViewBuilder private var sound: some View {
        if controls.has(.soundMode) || controls.has(.ringVolume) {
            Section {
                if controls.has(.soundMode) {
                    Picker("Ringer", selection: Binding { controls.value(.soundMode) ?? 2 } set: { change(.soundMode, $0) }) {
                        Text("Sound").tag(2)
                        Text("Vibrate").tag(1)
                        Text("Silent").tag(0)
                    }
                    .pickerStyle(.segmented)
                    .listRowSeparator(.hidden)
                    .disabled(isDisabled(.soundMode))
                    .accessibilityIdentifier("soundMode")
                }
                if let most = controls.items[.ringVolume]?.most, most > 1 {
                    VolumeRow(value: controls.value(.ringVolume) ?? 0, most: most) { change(.ringVolume, $0) }
                        .disabled(isDisabled(.ringVolume))
                }
            } header: {
                Text("Ringer")
            } footer: {
                notes([.soundMode, .ringVolume])
            }
        }
    }

    // MARK: Media

    @ViewBuilder private var media: some View {
        if controls.has(.media) {
            Section {
                GlassGroup(spacing: Spacing.l) {
                    HStack(spacing: Spacing.l) {
                        mediaButton("Previous", "backward.fill", 3)
                        mediaButton("Play or Pause", controls.items[.media]?.value == 1 ? "pause.fill" : "playpause.fill", 1)
                        mediaButton("Next", "forward.fill", 2)
                    }
                    // As on every player, in every language.
                    .environment(\.layoutDirection, .leftToRight)
                    .frame(maxWidth: .infinity)
                }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets())
            } header: {
                Text("Media")
            } footer: {
                notes([.media])
            }
        }
    }

    private func mediaButton(_ title: LocalizedStringKey, _ systemImage: String, _ value: Int) -> some View {
        Button { change(.media, value) } label: {
            Label(title, systemImage: systemImage)
                .labelStyle(.iconOnly)
                .font(.title3)
                .frame(width: 56, height: Size.minTouch)
        }
        .buttonStyle(.glass)
        .buttonBorderShape(.capsule)
        .disabled(isDisabled(.media))
    }

    // MARK: Network

    /// The SIMs whose networks can be chosen.
    private var networkSims: [SimCard] { model.device.sims.filter { (controls.items[.networkMode($0.slot)]?.options.count ?? 0) > 1 } }

    private func networkMode(_ sim: SimCard) -> some View {
        let control = PhoneControls.Control.networkMode(sim.slot)
        let value = controls.value(control) ?? 0
        return Picker(selection: Binding { value } set: { if $0 > 0 { change(control, $0) } }) {
            ForEach(controls.items[control]?.options ?? [], id: \.self) { mode in
                if let name = ControlWords.network(mode, newest: controls.items[control]?.options.max()) { name.tag(mode) }
            }
            if value == 0 { Text("Other").tag(0) }
        } label: {
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text("Network Mode")
                Group {
                    if model.device.sims.count > 1 { Text("SIM \(sim.slot.rawValue) · \(sim.carrier)") }
                    if model.connection.isUsable, !sim.network.isEmpty { Text("Now: \(ControlWords.present(sim.network))") }
                }
                .font(.caption)
                .foregroundStyle(Palette.textSecondary)
            }
        }
        .tint(Palette.textSecondary)
        .disabled(isDisabled(control) || controls.isBusy(control))
        .accessibilityIdentifier("networkMode\(sim.slot.rawValue)")
    }

    @ViewBuilder private var network: some View {
        if controls.has(.dataSim) || controls.has(.refreshNetwork) || !networkSims.isEmpty {
            Section {
                ForEach(networkSims) { networkMode($0) }
                if controls.has(.dataSim), model.device.sims.count > 1 {
                    Picker("SIM for Data", selection: Binding { controls.value(.dataSim) ?? 0 } set: { change(.dataSim, $0) }) {
                        ForEach(model.dataSims, id: \.subscription) { sim in
                            Text("SIM \(sim.card.slot.rawValue) · \(sim.card.carrier)").tag(sim.subscription)
                        }
                    }
                    .tint(Palette.textSecondary)
                    .disabled(isDisabled(.dataSim))
                }
                if controls.has(.refreshNetwork) {
                    Button { change(.refreshNetwork, 1) } label: {
                        HStack {
                            Text("Refresh Network")
                            Spacer()
                            if controls.isBusy(.refreshNetwork) { ProgressView() }
                        }
                    }
                    .disabled(isDisabled(.refreshNetwork) || controls.isBusy(.refreshNetwork) || controls.isOn(.airplaneMode))
                    .accessibilityIdentifier("refreshNetwork")
                }
            } header: {
                Text("Mobile Network")
            } footer: {
                VStack(alignment: .leading, spacing: Spacing.s) {
                    if controls.has(.refreshNetwork) { Text("Refreshing switches airplane mode on for five seconds, so that the phone looks for its network again.") }
                    if !networkSims.isEmpty { Text("The network mode is the newest network that the SIM may use. If it finds none within two minutes, the phone sets the old one again.") }
                    notes([.networkMode1, .networkMode2, .dataSim, .refreshNetwork])
                }
            }
        }
    }

    // MARK: Phone

    private var phone: some View {
        Section {
            if controls.has(.screen) {
                Button("Turn Screen Off") { change(.screen, 0) }
                    .disabled(isDisabled(.screen) || controls.isBusy(.screen))
            }
            Button(role: .destructive) { asksRestart = true } label: {
                HStack {
                    Text(controls.isBusy(.restart) ? "Restarting…" : "Restart…").foregroundStyle(isDisabled(.restart) ? Palette.textTertiary : Palette.danger)
                    Spacer()
                    if controls.isBusy(.restart) { ProgressView() }
                }
            }
            .disabled(isDisabled(.restart) || controls.isBusy(.restart))
            .accessibilityIdentifier("restart")
            .id(PhoneControls.Control.restart)
            .confirmationDialog("Restart the Android phone?", isPresented: $asksRestart, titleVisibility: .visible) {
                Button("Continue") { asksRestartAgain = true }
            } message: {
                Text("After it, the phone must be unlocked once on the phone itself before it is connected again. For the sound of calls it may have to join Wi‑Fi once.")
            }
        } header: {
            Text("Phone")
        } footer: {
            VStack(alignment: .leading, spacing: Spacing.s) {
                notes([.screen, .restart])
                Text("The phone can’t be unlocked or switched off from here.")
            }
        }
    }

    // MARK: Nothing to change

    private var off: some View {
        Section {
            EmptyStateView(
                systemImage: "switch.2",
                title: "Switched off on the Android phone",
                message: "Open \(AppBrand.displayName) on your Android phone, then Controls from the iPhone, and allow it there. This page follows by itself."
            )
        }
        .listRowBackground(Color.clear)
    }

    private var waiting: some View {
        Section {
            if model.connection.isUsable, controls.problem == nil {
                HStack(spacing: Spacing.s) {
                    ProgressView()
                    Text("Asking the Android phone…").foregroundStyle(Palette.textSecondary)
                }
            } else {
                Text("The Android phone is not connected.").foregroundStyle(Palette.textSecondary)
                Button("Connection") { model.isShowingConnection = true }
            }
        }
    }

    /// What went wrong last, and then what stands in the way: each once.
    @ViewBuilder private func notes(_ of: [PhoneControls.Control]) -> some View {
        let troubles = of.compactMap { control in controls.problems[control].map { (control, ControlWords.problem($0)) } }
        let reasons = of.filter { controls.has($0) }.compactMap { controls.obstacle($0) }
        let shown = reasons.reduce(into: [PhoneControls.Reason]()) { if !$0.contains($1) { $0.append($1) } }
        if !troubles.isEmpty || !shown.isEmpty || needsBluetooth(of) {
            VStack(alignment: .leading, spacing: Spacing.s) {
                ForEach(troubles, id: \.0) { control, words in
                    Text("\(Text(ControlWords.name(control))): \(Text(words))").foregroundStyle(Palette.danger)
                }
                ForEach(shown, id: \.self) { Text(ControlWords.reason($0)) }
                if needsBluetooth(of) { Text(ControlWords.reason(.needsBluetooth)) }
            }
        }
    }

    private func needsBluetooth(_ of: [PhoneControls.Control]) -> Bool {
        of.contains(.wifi) && controls.has(.wifi) && controls.obstacle(.wifi) == nil && controls.isOn(.wifi) && model.transport == .wifi && model.connection.isUsable
    }
}

/// A switch of the phone as a button.
struct ControlTile {
    let control: PhoneControls.Control
    let title: LocalizedStringKey
    let systemImage: String

    static let all = [
        ControlTile(control: .airplaneMode, title: "Airplane Mode", systemImage: "airplane"),
        ControlTile(control: .mobileData, title: "Mobile Data", systemImage: "antenna.radiowaves.left.and.right"),
        ControlTile(control: .wifi, title: "Wi‑Fi", systemImage: "wifi"),
        ControlTile(control: .doNotDisturb, title: "Do Not Disturb", systemImage: "moon.fill"),
        ControlTile(control: .flashlight, title: "Flashlight", systemImage: "flashlight.on.fill"),
        ControlTile(control: .batterySaver, title: "Battery Saver", systemImage: "battery.25percent"),
        ControlTile(control: .location, title: "Location", systemImage: "location.fill"),
        ControlTile(control: .dataRoaming, title: "Data Roaming", systemImage: "globe"),
    ]
}

private struct TileButton: View {
    let tile: ControlTile
    let isOn: Bool
    let isBusy: Bool
    let isDisabled: Bool
    let action: () -> Void
    @Environment(\.dynamicTypeSize) private var typeSize

    var body: some View {
        Group {
            if isOn {
                Button(action: action) { label }.buttonStyle(.glassProminent).tint(Palette.brandFill)
            } else {
                Button(action: action) { label }.buttonStyle(.glass)
            }
        }
        .buttonBorderShape(.roundedRectangle(radius: Radius.xl))
        .disabled(isDisabled || isBusy)
        .accessibilityLabel(Text(tile.title))
        .accessibilityValue(isBusy ? Text("Changing…") : isOn ? Text("On") : Text("Off"))
        .accessibilityAddTraits(.isToggle)
        .accessibilityIdentifier("tile-\(tile.systemImage)")
    }

    private var label: some View {
        HStack(spacing: Spacing.s) {
            Image(systemName: tile.systemImage)
                .font(.title3)
                .frame(minWidth: 30)
            VStack(alignment: .leading, spacing: 0) {
                Text(tile.title).font(.subheadline.weight(.semibold)).lineLimit(typeSize.isAccessibilitySize ? 3 : 1).minimumScaleFactor(0.7)
                Group { if isBusy { Text("Changing…") } else if isOn { Text("On") } else { Text("Off") } }
                    .font(.caption)
                    .opacity(0.8)
            }
            .multilineTextAlignment(.leading)
            Spacer(minLength: 0)
        }
        .foregroundStyle(isOn ? Palette.onBrand : Palette.textPrimary)
        .opacity(isDisabled ? 0.45 : 1)
        .frame(maxWidth: .infinity, minHeight: 48)
        .contentShape(Rectangle())
    }
}

/// Sent when the finger has left the slider.
private struct VolumeRow: View {
    let value: Int
    let most: Int
    let onChange: (Int) -> Void
    @State private var moving: Double?

    var body: some View {
        Slider(value: Binding { moving ?? Double(value) } set: { moving = $0 }, in: 0...Double(most)) {
            Text("Ring Volume")
        } minimumValueLabel: {
            Image(systemName: "speaker.fill").foregroundStyle(Palette.textSecondary)
        } maximumValueLabel: {
            Image(systemName: "speaker.wave.3.fill").foregroundStyle(Palette.textSecondary)
        } onEditingChanged: { isEditing in
            if !isEditing, let moved = moving {
                moving = nil
                // Without a sound is the picker's.
                onChange(max(1, Int(moved.rounded())))
            }
        }
        .tint(Palette.textPrimary)
        .accessibilityIdentifier("ringVolume")
    }
}

enum ControlWords {
    static func name(_ control: PhoneControls.Control) -> LocalizedStringKey {
        switch control {
        case .airplaneMode: "Airplane Mode"
        case .refreshNetwork: "Refresh Network"
        case .mobileData: "Mobile Data"
        case .dataSim: "SIM for Data"
        case .dataRoaming: "Data Roaming"
        case .wifi: "Wi‑Fi"
        case .doNotDisturb: "Do Not Disturb"
        case .soundMode: "Ringer"
        case .ringVolume: "Ring Volume"
        case .flashlight: "Flashlight"
        case .batterySaver: "Battery Saver"
        case .location: "Location"
        case .screen: "Screen"
        case .media: "Media"
        case .restart: "Restart"
        case .networkMode1, .networkMode2: "Network Mode"
        }
    }

    /// Nil: one that this version does not know. [newest]: what this phone has.
    static func network(_ mode: Int, newest: Int?) -> Text? {
        guard (2...5).contains(mode) else { return nil }
        return mode == newest ? Text("Automatic (\("\(mode)G"))") : Text(verbatim: "\(mode)G")
    }

    /// As people know it, or what the phone called it.
    static func present(_ network: String) -> String {
        switch network {
        case "NR": "5G"
        case "LTE": "4G"
        case "HSPA", "UMTS": "3G"
        case "EDGE", "GSM": "2G"
        default: network
        }
    }

    static func problem(_ problem: PhoneControls.Problem) -> LocalizedStringKey {
        switch problem {
        case .reason(let reason): self.reason(reason)
        case .request(.busy): "That was too often. Try again later."
        case .request(.notConnected): "The Android phone is not connected."
        case .request(.noAnswer): "The Android phone did not answer. What is shown here may have changed."
        case .request(.needsUpdate): "The \(AppBrand.displayName) app on your Android phone can’t be controlled from here yet. Update it there."
        case .request: "It didn’t work."
        }
    }

    static func reason(_ reason: PhoneControls.Reason) -> LocalizedStringKey {
        switch reason {
        case .needsHelper: "The helper on the Android phone is not running. Open \(AppBrand.displayName) there and start it."
        case .notOnThisPhone: "This Android phone doesn’t have it, or it can’t be switched there."
        case .inACall: "Not during a call."
        case .notAllowed: "Android doesn’t allow it: the phone’s maker, its administrator or a setting forbids it."
        case .needsBluetooth: "Wi‑Fi can only be switched off while this iPhone is connected over Bluetooth."
        case .needsUSBDebugging: "Wi‑Fi can only be switched off while USB debugging is on there: without it, the helper would stop."
        case .charging: "Battery saver can’t be switched on while the phone is charging."
        case .failed, .other: "It didn’t work. The phone says it is as before."
        case .noService: "The SIM found no network with it. The phone set the old one again."
        case .undone: "The phone took it back, because it did not hear from this iPhone afterwards."
        }
    }
}
