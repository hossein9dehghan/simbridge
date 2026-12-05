import SimBridgeProtocol
import SwiftUI

enum SettingsPage: Hashable { case connection, controls, sharing, files, scheduled, rejectTexts, blocked, mirror, privacy, backup, bothPhones, ring, checkup, soundTest, report, notifications, diagnostics, licences }

struct SettingsView: View {
    private typealias Page = SettingsPage

    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @AppStorage(KeypadTones.key) private var keypadTones = true
    @State private var confirmsUnpair = false
    @State private var isUnpairing = false
    @State private var unpairFailed = false

    var body: some View {
        @Bindable var model = model
        SplitPage(
            path: $model.settingsPath,
            placeholder: EmptyStateView(systemImage: "gearshape", title: "Settings", message: "Choose a page from the list.")
        ) {
            List(selection: $model.settingsPath.selection(isWide: isWide)) {
                Section {
                    NavigationLink(value: Page.connection) { PhoneRow() }
                        .accessibilityIdentifier("connection")
                    if !model.controls.needsUpdate {
                        NavigationLink(value: Page.controls) { SettingsLabel(systemImage: "switch.2", title: "Controls") }
                            .accessibilityIdentifier("controlsPage")
                    }
                    NavigationLink(value: Page.sharing) {
                        LabeledContent {
                            if model.sharing.state?.phase == .on || model.sharing.state?.bluetooth?.phase == .on { Text("On") }
                        } label: { SettingsLabel(systemImage: "personalhotspot", title: "Internet Sharing") }
                    }
                    .accessibilityIdentifier("sharingPage")
                    if !model.files.needsUpdate {
                        NavigationLink(value: Page.files) { SettingsLabel(systemImage: "folder.fill", title: "Files") }
                            .badge(model.files.waiting.count)
                            .accessibilityIdentifier("filesPage")
                    }
                    if !model.scheduled.needsUpdate {
                        NavigationLink(value: Page.scheduled) { SettingsLabel(systemImage: "clock.fill", title: "Scheduled Texts") }
                            .badge(model.scheduled.texts.count)
                            .accessibilityIdentifier("scheduledPage")
                    }
                    if model.ringer.problem != .needsUpdate {
                        NavigationLink(value: Page.ring) { SettingsLabel(systemImage: "bell.and.waves.left.and.right.fill", title: "Ring Android Phone") }
                            .accessibilityIdentifier("ringPage")
                    }
                    if model.checkup.problem != .needsUpdate {
                        NavigationLink(value: Page.checkup) { SettingsLabel(systemImage: "checklist", title: "Check-up") }
                            .accessibilityIdentifier("checkupPage")
                    }
                }

                Section {
                    NavigationLink(value: Page.notifications) {
                        LabeledContent {
                            switch model.notificationAccess {
                            case .allowed: EmptyView()
                            case .denied, .notAsked: Text("Off")
                            }
                        } label: { SettingsLabel(systemImage: "bell.fill", title: "Notifications") }
                    }
                    if !model.rows.needsUpdate {
                        NavigationLink(value: Page.bothPhones) { SettingsLabel(systemImage: "checkmark.message.fill", title: "Reading and Deleting") }
                            .accessibilityIdentifier("bothPhonesPage")
                    }
                    if !model.mirror.needsUpdate {
                        NavigationLink(value: Page.mirror) { SettingsLabel(systemImage: "app.badge.fill", title: "Android Notifications") }
                            .accessibilityIdentifier("mirrorPage")
                    }
                    NavigationLink(value: Page.rejectTexts) { SettingsLabel(systemImage: "phone.down.fill", title: "Reject with a Text") }
                        .accessibilityIdentifier("rejectTextsPage")
                    NavigationLink(value: Page.blocked) { SettingsLabel(systemImage: "hand.raised.fill", title: "Blocked") }
                        .badge(model.blocks.rules.count)
                        .accessibilityIdentifier("blockedPage")
                }

                Section {
                    if !model.device.sims.isEmpty {
                        Picker(selection: $model.defaultSim) {
                            ForEach(model.device.sims) { sim in
                                // The same carrier twice needs the number of the SIM.
                                Text("SIM \(sim.slot.rawValue) · \(sim.carrier)").tag(sim.slot)
                            }
                        } label: {
                            SettingsLabel(systemImage: "simcard.fill", title: "Default SIM")
                        }
                        .tint(Palette.textSecondary)
                    }
                    Toggle(isOn: $keypadTones) { SettingsLabel(systemImage: "circle.grid.3x3.fill", title: "Keypad tones") }
                        .tint(.green)
                } footer: {
                    if !model.device.sims.isEmpty {
                        Text("The default SIM is used for new conversations and the keypad. Replies stay on the SIM that received the message.")
                    }
                }

                Section {
                    NavigationLink(value: Page.privacy) { SettingsLabel(systemImage: "lock.fill", title: "Privacy") }
                        .accessibilityIdentifier("privacyPage")
                    NavigationLink(value: Page.backup) { SettingsLabel(systemImage: "externaldrive.fill", title: "Backup") }
                        .accessibilityIdentifier("backupPage")
                    NavigationLink(value: Page.diagnostics) { SettingsLabel(systemImage: "stethoscope", title: "Diagnostics") }
                        .accessibilityIdentifier("diagnostics")
                    NavigationLink(value: Page.report) { SettingsLabel(systemImage: "exclamationmark.bubble.fill", title: "Send a Problem Report") }
                        .accessibilityIdentifier("reportPage")
                    NavigationLink(value: Page.licences) { SettingsLabel(systemImage: "doc.text.fill", title: "Licences") }
                        .accessibilityIdentifier("licences")
                    LabeledContent {
                        Text(verbatim: BidiText.isolatedLTR(Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""))
                    } label: {
                        SettingsLabel(systemImage: "info", title: "Version")
                    }
                }

                Section {
                    Button("Unpair Android Phone", role: .destructive) { confirmsUnpair = true }
                        .foregroundStyle(Palette.danger)
                        .frame(maxWidth: .infinity)
                        .disabled(isUnpairing)
                }
            }
            // As everywhere; a sidebar would have another one.
            .listStyle(.insetGrouped)
            .navigationTitle("Settings")
            .confirmationDialog("Unpair this phone?", isPresented: $confirmsUnpair, titleVisibility: .visible) {
                Button("Unpair", role: .destructive) {
                    Haptics.play(.warning)
                    isUnpairing = true
                    Task {
                        unpairFailed = !(await model.unpair())
                        isUnpairing = false
                    }
                }
            } message: {
                Text("The messages are removed from this iPhone and stay on your Android phone. You’ll need to scan a new pairing code to connect again.")
            }
            .alert("Couldn’t unpair", isPresented: $unpairFailed) {
                Button("OK", role: .cancel) {}
            } message: {
                Text("This iPhone couldn’t delete its key. Restart it and try again.")
            }
        } detail: { page in
            switch page {
            case .connection: ConnectionView()
            case .controls: ControlsView()
            case .sharing: InternetSharingView()
            case .files: FilesView()
            case .scheduled: ScheduledTextsView()
            case .rejectTexts: RejectTextsView()
            case .blocked: BlockedView()
            case .mirror: MirrorView()
            case .privacy: PrivacyView()
            case .backup: BackupView()
            case .bothPhones: BothPhonesView()
            case .ring: RingPhoneView()
            case .checkup: CheckupView()
            case .soundTest: SoundTestView()
            case .report: ProblemReportView()
            case .notifications: NotificationSettingsView()
            case .diagnostics: DiagnosticsView()
            case .licences: LicencesView()
            }
        }
        .onAppear {
            switch LaunchOptions.current.screen {
            case .notifications: model.settingsPath = [.notifications]
            case .controls: model.settingsPath = [.controls]
            case .sharing: model.settingsPath = [.sharing]
            case .files: model.settingsPath = [.files]
            case .scheduled: model.settingsPath = [.scheduled]
            case .mirror: model.settingsPath = [.mirror]
            case .privacy: model.settingsPath = [.privacy]
            case .backup: model.settingsPath = [.backup]
            case .blocked: model.settingsPath = [.blocked]
            case .bothPhones: model.settingsPath = [.bothPhones]
            case .rejectTexts: model.settingsPath = [.rejectTexts]
            case .ring: model.settingsPath = [.ring]
            case .checkup: model.settingsPath = [.checkup]
            case .soundTest: model.settingsPath = [.checkup, .soundTest]
            case .report: model.settingsPath = [.report]
            default: break
            }
        }
    }
}

/// The Android phone at the top, where an iPhone's Settings has its owner.
private struct PhoneRow: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(spacing: Spacing.m) {
            Image(systemName: "smartphone")
                .font(.system(size: 28))
                .foregroundStyle(.white)
                .frame(width: 60, height: 60)
                .background(Color("IconTile"), in: Circle())
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(verbatim: model.device.name).font(.title3).foregroundStyle(Palette.textPrimary)
                model.connectionSummary
                    .font(.subheadline)
                    .foregroundStyle(model.connection.isUsable ? Palette.textSecondary : model.connection.tint)
                if let problem = model.shownWifiProblem {
                    Text(problem.title).font(.footnote).foregroundStyle(Palette.textSecondary)
                }
            }
        }
        .padding(.vertical, Spacing.xs)
        .accessibilityElement(children: .combine)
    }
}

private struct NotificationSettingsView: View {
    @Environment(AppModel.self) private var model
    @AppStorage(NotificationSettings.notifyKey) private var notifyMessages = true
    @AppStorage(NotificationSettings.previewsKey) private var showPreviews = true
    @AppStorage(NotificationSettings.missedKey) private var notifyMissedCalls = true
    @AppStorage(NotificationSettings.lowBatteryKey) private var lowBatteryAlert = true
    @AppStorage(LeftBehindSettings.onKey) private var leftBehind = true
    @AppStorage(LeftBehindSettings.minutesKey) private var minutes = LeftBehindSettings.defaultMinutes
    @AppStorage(LeftBehindSettings.wifiKey) private var quietOnWifi = true
    @AppStorage(LeftBehindSettings.nightKey) private var quietAtNight = false
    @AppStorage(LeftBehindSettings.nightFromKey) private var nightFrom = LeftBehindSettings.defaultNightFrom
    @AppStorage(LeftBehindSettings.nightToKey) private var nightTo = LeftBehindSettings.defaultNightTo

    var body: some View {
        List {
            switch model.notificationAccess {
            case .denied:
                Section {
                    Button("Open Settings", action: openAppSettings)
                } footer: {
                    Text("Notifications are off")
                }
            case .notAsked:
                Section { Button("Turn On", action: model.askForNotifications) }
            case .allowed:
                Section {
                    Toggle("Message notifications", isOn: $notifyMessages)
                    Toggle("Missed calls", isOn: $notifyMissedCalls)
                    Toggle("Low Android battery", isOn: $lowBatteryAlert)
                }
                .tint(.green)
                Section {
                    Toggle("Android phone left behind", isOn: $leftBehind)
                        .accessibilityIdentifier("leftBehind")
                    if leftBehind {
                        Picker("After", selection: $minutes) {
                            ForEach(LeftBehindSettings.choices, id: \.self) { Text(Duration.seconds($0 * 60).formatted(.units(allowed: [.hours, .minutes], width: .wide))).tag($0) }
                        }
                        .tint(Palette.textSecondary)
                        Toggle("Quiet on familiar Wi-Fi", isOn: $quietOnWifi)
                        Toggle("Quiet at night", isOn: $quietAtNight)
                        if quietAtNight {
                            DatePicker("From", selection: time($nightFrom), displayedComponents: .hourAndMinute)
                            DatePicker("To", selection: time($nightTo), displayedComponents: .hourAndMinute)
                        }
                    }
                } footer: {
                    if leftBehind {
                        Text("Tells you once when the Android phone has been out of reach. Familiar is a Wi-Fi where both phones have been connected; it is recognized by its router. Nothing can be told while Bluetooth is off or after you swipe the app away, and leaving a familiar Wi-Fi may be noticed late.")
                    }
                }
                .tint(.green)
                .onChange(of: [leftBehind, quietOnWifi, quietAtNight]) { model.controller.leftBehind.settingsChanged() }
                .onChange(of: [minutes, nightFrom, nightTo]) { model.controller.leftBehind.settingsChanged() }
                Section {
                    Toggle("Show previews", isOn: $showPreviews).disabled(!notifyMessages && !notifyMissedCalls)
                } footer: {
                    Text("Without previews, a notification shows neither the sender nor the text.")
                }
                .tint(.green)
            }
        }
        .navigationTitle("Notifications")
        .navigationBarTitleDisplayMode(.inline)
    }

    /// Minutes of the day as a time of today.
    private func time(_ minutes: Binding<Int>) -> Binding<Date> {
        Binding {
            Calendar.current.date(bySettingHour: minutes.wrappedValue / 60 % 24, minute: minutes.wrappedValue % 60, second: 0, of: .now) ?? .now
        } set: {
            let parts = Calendar.current.dateComponents([.hour, .minute], from: $0)
            minutes.wrappedValue = (parts.hour ?? 0) * 60 + (parts.minute ?? 0)
        }
    }
}
