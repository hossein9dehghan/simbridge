import CoreImage.CIFilterBuiltins
import SwiftUI

/// Internet of the Android phone, over its hotspot and over Bluetooth: the switches, how to join, its VPN, and what it costs.
struct InternetSharingView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.scenePhase) private var scenePhase
    @State private var showsPassword = false
    @State private var code: Code?
    @State private var copied: String?

    private var sharing: InternetSharing { model.sharing }

    var body: some View {
        List {
            switchSection
            if let state = sharing.state, state.phase == .on { network(state) }
            if sharing.state?.phase == .on || sharing.state?.phase == .starting { joining }
            if let bluetooth = sharing.state?.bluetooth {
                bluetoothSection(bluetooth)
                if bluetooth.phase.isOn { pairing(bluetooth) }
            }
            if let vpn = sharing.state?.vpn { vpnSection(vpn) }
            notes
        }
        .navigationTitle("Internet Sharing")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { sharing.opened() }
        .onAppear { sharing.opened() }
        .onDisappear { sharing.closed() }
        .onChange(of: scenePhase) {
            if scenePhase != .active {
                showsPassword = false
                code = nil
            } else {
                sharing.opened()
            }
        }
        .sheet(item: $code) { CodeSheet(code: $0).softEdges() }
    }

    // MARK: The switch

    @ViewBuilder private var switchSection: some View {
        Section {
            if sharing.problem == .needsUpdate {
                Text("The \(AppBrand.displayName) app on your Android phone can’t share its internet from here yet. Update it there.")
                    .foregroundStyle(Palette.textSecondary)
            } else if let state = sharing.state, state.phase != .unsupported {
                Toggle(isOn: Binding { state.isOn } set: { isOn in
                    Haptics.play(.tap)
                    Task { await sharing.set(isOn) }
                }) {
                    HStack(spacing: Spacing.s) {
                        Text("Share Internet")
                        if state.isBusy || sharing.isAsking { ProgressView().controlSize(.small) }
                    }
                }
                .tint(.green)
                .disabled(!model.connection.isUsable || sharing.isAsking || (state.phase == .needsServer))
                .accessibilityIdentifier("sharing")
                LabeledContent("Status") { Text(words(state)) }
                if state.phase == .on {
                    if let devices = state.devices { LabeledContent("Connected devices") { Text(devices, format: .number) } }
                    if let endsIn = state.endsIn {
                        LabeledContent("Switches off in") { Text(verbatim: endsIn.formatted(.units(allowed: [.hours, .minutes], width: .abbreviated))) }
                    }
                }
            } else if sharing.state?.phase == .unsupported {
                Text("This Android phone can’t be switched from here.").foregroundStyle(Palette.textSecondary)
            } else if model.connection.isUsable, sharing.problem == nil {
                HStack(spacing: Spacing.s) {
                    ProgressView()
                    Text("Asking the Android phone…").foregroundStyle(Palette.textSecondary)
                }
            } else {
                Text("The Android phone is not connected.").foregroundStyle(Palette.textSecondary)
                Button("Connection") { model.isShowingConnection = true }
            }
        } footer: {
            VStack(alignment: .leading, spacing: Spacing.s) {
                Text("Your Android phone becomes a Wi‑Fi network that this iPhone and other devices can join.")
                if let problem { Text(problem).foregroundStyle(Palette.danger) }
            }
        }
    }

    private func words(_ state: InternetSharing.State) -> LocalizedStringKey {
        switch state.phase {
        case .off, .failed: "Off"
        case .starting: "Turning on…"
        case .on: state.internet == .offline ? "On, without internet" : "On"
        case .stopping: "Turning off…"
        case .unsupported: "Not possible"
        case .needsServer: "Not ready"
        }
    }

    private var problem: LocalizedStringKey? {
        switch sharing.problem {
        // Without a state the row above says it.
        case .notConnected: return sharing.state == nil ? nil : "The Android phone is not connected."
        case .noAnswer: return "The Android phone did not answer. What is shown here may have changed."
        case .tooOften: return "That was too often. Wait a minute and try again."
        case .stillOn: return "It did not go off. Switch it off on the Android phone: Settings, Hotspot and tethering."
        case .needsUpdate: return nil
        case nil: break
        }
        return switch sharing.state?.phase {
        case .failed:
            switch sharing.state?.failure {
            case .notAllowed: "Android doesn’t allow it: the phone’s maker, its administrator or a setting forbids sharing."
            case .carrier: "Your carrier doesn’t allow sharing with this SIM, or could not be asked."
            case .wifi: "The Wi‑Fi of the Android phone did not start. Turn its Wi‑Fi off and on and try again."
            case .timeout: "Android did not say whether it worked. Look at the Android phone."
            default: "It didn’t start. Try again, or switch it on on the Android phone."
            }
        case .needsServer: "The helper on the Android phone is not running. Open \(AppBrand.displayName) there and start it, or switch the hotspot on by hand: Settings, Hotspot and tethering."
        case .unsupported: "Switch it on by hand on the Android phone: Settings, Hotspot and tethering."
        default: nil
        }
    }

    // MARK: The network

    @ViewBuilder private func network(_ state: InternetSharing.State) -> some View {
        Section {
            if state.isNetworkUnknown || state.name.isEmpty {
                Text("Android doesn’t tell the network’s name and password. They are on the Android phone: Settings, Hotspot and tethering.")
                    .foregroundStyle(Palette.textSecondary)
            } else {
                copyRow("Network name", shown: state.name, value: state.name)
                if state.isOpen || state.password.isEmpty {
                    LabeledContent("Password") { Text("None") }
                } else {
                    Button { withMotion(Motion.snappy) { showsPassword.toggle() } } label: {
                        LabeledContent {
                            Text(verbatim: showsPassword ? BidiText.isolatedLTR(state.password) : "••••••••")
                                .monospaced()
                                .privacySensitive()
                        } label: {
                            Text("Password").foregroundStyle(Palette.textPrimary)
                        }
                    }
                    .accessibilityHint(showsPassword ? Text("Hides the password") : Text("Shows the password"))
                    .accessibilityIdentifier("password")
                    Button(copied == "password" ? "Copied" : "Copy Password", systemImage: copied == "password" ? "checkmark" : "doc.on.doc") {
                        copy(state.password, "password")
                    }
                }
                Button("Show QR Code", systemImage: "qrcode") { code = .network(state) }
                if let joiner = AppFeatures.hotspotJoiner {
                    Button("Join Network", systemImage: "wifi") { Task { try? await joiner.join(name: state.name, password: state.password) } }
                }
            }
        } header: {
            Text("Network")
        } footer: {
            Text("Name and password are the ones set on the Android phone. They are not kept on this iPhone.")
        }
    }

    private func copyRow(_ title: LocalizedStringKey, shown: String, value: String) -> some View {
        Button { copy(value, "name") } label: {
            LabeledContent {
                HStack(spacing: Spacing.s) {
                    Text(verbatim: shown)
                    Image(systemName: copied == "name" ? "checkmark" : "doc.on.doc").accessibilityHidden(true)
                }
            } label: {
                Text(title).foregroundStyle(Palette.textPrimary)
            }
        }
        .accessibilityHint(Text("Copies it"))
    }

    private func copy(_ text: String, _ what: String) {
        Pasteboard.copy(text, for: 180)
        Haptics.play(.tap)
        copied = what
    }

    private var joining: some View {
        Section {
            step(1, "On this iPhone, open Settings and tap Wi‑Fi.")
            step(2, "Choose the network of your Android phone. It can take half a minute to show up.")
            step(3, "Enter the password. This iPhone joins by itself the next time.")
        } header: {
            Text("How to join")
        } footer: {
            Text("Other devices can scan the QR code with their camera.")
        }
    }

    private func step(_ number: Int, _ text: LocalizedStringKey) -> some View {
        Label { Text(text) } icon: { Image(systemName: "\(number).circle.fill").foregroundStyle(Palette.textPrimary) }
    }

    // MARK: Bluetooth

    private func bluetoothSection(_ bluetooth: InternetSharing.State.Bluetooth) -> some View {
        Section {
            if bluetooth.phase == .unsupported {
                Text("This Android phone can’t be switched from here.").foregroundStyle(Palette.textSecondary)
            } else {
                Toggle(isOn: Binding { bluetooth.phase.isOn } set: { isOn in
                    Haptics.play(.tap)
                    Task { await sharing.setBluetooth(isOn) }
                }) {
                    HStack(spacing: Spacing.s) {
                        Text("Share over Bluetooth")
                        if bluetooth.phase.isBusy || sharing.isAskingBluetooth { ProgressView().controlSize(.small) }
                    }
                }
                .tint(.green)
                .disabled(!model.connection.isUsable || sharing.isAskingBluetooth || bluetooth.phase == .needsServer)
                .accessibilityIdentifier("bluetoothSharing")
                if bluetooth.phase == .on {
                    if let devices = bluetooth.devices { LabeledContent("Connected devices") { Text(devices, format: .number) } }
                    if let endsIn = bluetooth.endsIn {
                        LabeledContent("Switches off in") { Text(verbatim: endsIn.formatted(.units(allowed: [.hours, .minutes], width: .abbreviated))) }
                    }
                }
            }
        } header: {
            Text("Bluetooth")
        } footer: {
            VStack(alignment: .leading, spacing: Spacing.s) {
                Text("Slower than the Wi‑Fi network and much easier on both batteries. Both can be on.")
                if let problem = bluetoothProblem(bluetooth) { Text(problem).foregroundStyle(Palette.danger) }
            }
        }
    }

    private func bluetoothProblem(_ bluetooth: InternetSharing.State.Bluetooth) -> LocalizedStringKey? {
        switch sharing.bluetoothProblem {
        case .notConnected: return "The Android phone is not connected."
        case .noAnswer: return "The Android phone did not answer. What is shown here may have changed."
        case .tooOften: return "That was too often. Wait a minute and try again."
        case .stillOn: return "It did not go off. Switch it off on the Android phone: Settings, Hotspot and tethering."
        case .needsUpdate: return "The \(AppBrand.displayName) app on your Android phone can’t do it yet. Update it there."
        case nil: break
        }
        return switch bluetooth.phase {
        case .failed:
            switch bluetooth.failure {
            case .notAllowed: "Android doesn’t allow it: the phone’s maker, its administrator or a setting forbids sharing."
            case .carrier: "Your carrier doesn’t allow sharing with this SIM, or could not be asked."
            case .bluetooth: "The Bluetooth of the Android phone did not start it. Is it on there?"
            case .undone: "The phone switched it off again, because it did not hear from this iPhone afterwards."
            case .timeout: "Android did not say whether it worked. Look at the Android phone."
            default: "It didn’t start. Try again, or switch it on on the Android phone."
            }
        case .needsServer: "The helper on the Android phone is not running. Open \(AppBrand.displayName) there and start it, or switch it on by hand: Settings, Hotspot and tethering."
        case .unsupported: "Switch it on by hand on the Android phone: Settings, Hotspot and tethering."
        default: nil
        }
    }

    private func pairing(_ bluetooth: InternetSharing.State.Bluetooth) -> some View {
        Section {
            step(1, "Once: on the Android phone, open Settings, Bluetooth, and leave the page open.")
            if bluetooth.name.isEmpty {
                step(2, "On this iPhone, open Settings, tap Bluetooth and choose your Android phone.")
            } else {
                step(2, "On this iPhone, open Settings, tap Bluetooth and choose “\(BidiText.isolated(bluetooth.name))”.")
            }
            step(3, "Accept on both phones. Later, tap its name there to use its internet.")
        } header: {
            Text("How to use it")
        } footer: {
            Text("iOS lets no app do this. \(AppBrand.displayName) itself needs no pairing: if it does not come back over Bluetooth afterwards, tap Forget This Device in Settings, Bluetooth, and remove the pairing on the Android phone too.")
        }
    }

    // MARK: VPN

    private func vpnSection(_ vpn: InternetSharing.State.VPN) -> some View {
        Section {
            LabeledContent("Status") { Text(words(vpn)) }
            if let address = vpn.address {
                Button { copy(address, "address") } label: {
                    LabeledContent {
                        HStack(spacing: Spacing.s) {
                            Text(verbatim: BidiText.isolatedLTR(address))
                            Image(systemName: copied == "address" ? "checkmark" : "doc.on.doc").accessibilityHidden(true)
                        }
                    } label: {
                        Text("Address").foregroundStyle(Palette.textPrimary)
                    }
                }
                .accessibilityHint(Text("Copies it"))
                .accessibilityIdentifier("proxyAddress")
                Button("Show QR Code", systemImage: "qrcode") { code = .proxy(address) }
                step(1, "Join the network of the Android phone, and open Settings, Wi‑Fi.")
                step(2, "Tap the ⓘ next to the network, then Configure Proxy, and choose Automatic.")
                step(3, "Paste the address as URL and tap Save. It may change when the hotspot is switched on again.")
            }
        } header: {
            Text("VPN of the Android phone")
        } footer: {
            VStack(alignment: .leading, spacing: Spacing.s) {
                switch vpn.phase {
                case .notAllowed: Text("Devices that use its internet don’t use its VPN. To change that, open \(AppBrand.displayName) on the Android phone, Internet sharing, and allow it there.")
                case .notShared: Text("It begins with sharing.")
                case .noVPN: Text("With this address nothing loads until a VPN is on there, so that nothing goes out without it.").foregroundStyle(Palette.warning)
                case .failed: Text("It could not start on the Android phone. Switch sharing off and on.").foregroundStyle(Palette.danger)
                case .on: Text("Web pages and most apps then use the VPN. What ignores the proxy goes out without it.")
                }
                if vpn.phase != .notAllowed { Text("Use it only with a VPN that you may use and share. To use this network without it, set Configure Proxy to Off.") }
            }
        }
    }

    private func words(_ vpn: InternetSharing.State.VPN) -> LocalizedStringKey {
        switch vpn.phase {
        case .notAllowed: "Off"
        case .notShared: "Ready"
        case .noVPN: "No VPN is on"
        case .on: "On"
        case .failed: "Not possible"
        }
    }

    private var notes: some View {
        Section {
            Label("Sharing uses the Android phone’s battery and its mobile data.", systemImage: "battery.50percent")
            if sharing.state?.mayDropWifi == true || sharing.state == nil {
                Label(
                    model.connectionMode == .wifiOnly
                        ? "The Android phone may leave its Wi‑Fi. The connection is set to Wi‑Fi only, so it may be lost until both are on the same network again."
                        : "The Android phone may leave its Wi‑Fi. The connection to this iPhone then moves to Bluetooth, and back when you join.",
                    systemImage: "dot.radiowaves.left.and.right"
                )
            }
            if sharing.state?.internet == .offline {
                Label("The Android phone has no internet itself right now.", systemImage: "wifi.exclamationmark").foregroundStyle(Palette.warning)
            }
        } header: {
            Text("Good to know")
        }
        .font(.subheadline)
    }
}

/// What a camera reads. The one of the network holds its password.
private struct Code: Identifiable {
    let text: String
    let title: String
    let label: LocalizedStringKey
    let hint: LocalizedStringKey
    var id: String { title }

    static func network(_ state: InternetSharing.State) -> Code {
        Code(
            text: WifiCode.text(name: state.name, password: state.password, isOpen: state.isOpen), title: state.name,
            label: "QR code of the network \(state.name)", hint: "Scan it with the camera of another device to join."
        )
    }

    static func proxy(_ address: String) -> Code {
        Code(
            text: address, title: BidiText.isolatedLTR(address),
            label: "QR code of the proxy’s address", hint: "Scan it with another device on this network, and enter it there as the address of its automatic proxy."
        )
    }
}

/// Shown on demand.
private struct CodeSheet: View {
    let code: Code
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: Spacing.xl) {
                if let image = Self.image(code.text) {
                    Image(decorative: image, scale: 1)
                        .interpolation(.none)
                        .resizable()
                        .aspectRatio(1, contentMode: .fit)
                        .frame(maxWidth: 260)
                        .padding(Spacing.l)
                        .background(.white, in: RoundedRectangle.card(Radius.l))
                        .privacySensitive()
                        .accessibilityElement()
                        .accessibilityLabel(Text(code.label))
                }
                Text(verbatim: code.title).font(.headline).multilineTextAlignment(.center)
                Text(code.hint)
                    .font(.subheadline)
                    .foregroundStyle(Palette.textSecondary)
                    .multilineTextAlignment(.center)
            }
            .padding(Spacing.xl)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }

    private static func image(_ text: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        return CIContext().createCGImage(output, from: output.extent)
    }
}
