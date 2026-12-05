import SimBridgeProtocol
import SwiftUI

/// What SimBridge on the Android phone lacks, what does not work because of it, and where to fix it. Nothing is fixed from here.
struct CheckupView: View {
    @Environment(AppModel.self) private var model

    private var checkup: Checkup { model.checkup }

    var body: some View {
        List {
            if let report = checkup.report {
                Section {
                    ForEach(report.attention) { CheckupRow(item: $0) }
                    Label {
                        Text(report.attention.isEmpty ? "Everything is fine." : "All the rest is fine.")
                    } icon: {
                        Image(systemName: "checkmark.circle.fill").foregroundStyle(Palette.success)
                    }
                } footer: {
                    if !report.attention.isEmpty { Text("Fix it on the Android phone: \(AppBrand.displayName) there has the same list with the buttons.") }
                }
                testCall
                Section {
                    if model.soundTest.problem != .needsUpdate {
                        NavigationLink(value: SettingsPage.soundTest) { Text("Test Call Sound") }
                            .accessibilityIdentifier("soundTestPage")
                    }
                    NavigationLink(value: SettingsPage.report) { Text("Send a Problem Report") }
                }
                Section {
                    LabeledContent("Phone") { Text(verbatim: BidiText.isolatedLTR(report.phone)) }
                    LabeledContent("Android version") { Text(verbatim: BidiText.isolatedLTR(report.android)) }
                    LabeledContent("App on the Android phone") { Text(verbatim: BidiText.isolatedLTR(report.app)) }
                }
            } else if let problem = checkup.problem {
                Section {
                    Text(problem == .needsUpdate
                        ? "The \(AppBrand.displayName) app on your Android phone has no check-up yet. Update it there."
                        : "The Android phone can’t be asked now. Connect it and try again.")
                        .foregroundStyle(Palette.textSecondary)
                    if problem != .needsUpdate { Button("Try Again") { Task { await checkup.ask() } } }
                }
            } else {
                HStack(spacing: Spacing.s) {
                    ProgressView()
                    Text("Asking the Android phone…").foregroundStyle(Palette.textSecondary)
                }
            }
        }
        .navigationTitle("Check-up")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await checkup.ask() }
        .task { await checkup.opened() }
        .onDisappear { checkup.closed() }
    }

    private var testCall: some View {
        Section {
            ForEach(Array(steps.enumerated()), id: \.offset) { index, step in
                Label { Text(step) } icon: { Image(systemName: "\(index + 1).circle.fill").foregroundStyle(Palette.textPrimary) }
            }
        } header: {
            Text("Try a call")
        }
        .font(.subheadline)
    }

    private var steps: [LocalizedStringKey] {
        [
            "Call the number of the Android phone from a third phone.",
            "Answer on this iPhone.",
            "Speak and listen in both directions.",
            "Come back here and pull down: the report now knows more.",
        ]
    }
}

private struct CheckupRow: View {
    let item: Checkup.Item

    var body: some View {
        Label {
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(item.title)
                Text(item.detail).font(.subheadline).foregroundStyle(Palette.textSecondary)
            }
            .fixedSize(horizontal: false, vertical: true)
        } icon: {
            Image(systemName: symbol).foregroundStyle(tint).accessibilityLabel(severity)
        }
        .accessibilityElement(children: .combine)
    }

    private var symbol: String {
        switch item.severity {
        case .problem: "xmark.octagon.fill"
        case .warning: "exclamationmark.triangle.fill"
        case .note, .ok: "info.circle"
        }
    }

    private var tint: Color {
        switch item.severity {
        case .problem: Palette.danger
        case .warning: Palette.warning
        case .note, .ok: Palette.textSecondary
        }
    }

    private var severity: Text {
        switch item.severity {
        case .problem: Text("Problem")
        case .warning: Text("Warning")
        case .note, .ok: Text("Note")
        }
    }
}

extension Checkup.Item {
    /// What it is about.
    var title: LocalizedStringKey {
        switch check {
        case .link: "The connection is switched off"
        case .bluetooth: "Bluetooth"
        case .wifi: "Wi‑Fi"
        case .battery: "Running while the phone sleeps"
        case .sim: "SIM card"
        case .permissionBluetooth: "Permission: nearby devices"
        case .permissionSms: "Permission: SMS"
        case .permissionPhone: "Permission: phone"
        case .permissionCalls: "Permission: calls"
        case .permissionCallLog: "Permission: call log"
        case .permissionContacts: "Permission: contacts"
        case .permissionSaveContacts: "Permission: adding contacts"
        case .permissionNotifications: "Permission: notifications"
        case .callControl: "Full call control"
        case .helper: "The helper"
        case .wirelessDebugging: "Wireless debugging"
        case .helperReturns: "The helper after a restart"
        case .helperKey: "The helper’s pairing"
        case .callCapture: "Hearing the other side"
        case .callInjection: "Being heard"
        case .callSilence: "Silence on the Android phone"
        default: "Something else"
        }
    }

    /// What does not work because of it, and what to do.
    var detail: LocalizedStringKey {
        switch (check, reason) {
        case (.link, _): "Nothing arrives here. Switch it on in \(AppBrand.displayName) on the Android phone."
        case (.bluetooth, .off): "Without it nothing arrives while this iPhone is locked. Turn Bluetooth on on the Android phone."
        case (.bluetooth, _): "Bluetooth doesn’t work on the Android phone right now. Turn it off and on there."
        case (.wifi, _): "Without it only Bluetooth is used. Turn Wi‑Fi on on the Android phone if you want it."
        case (.battery, .restricted): "Android doesn’t let the app run in the background: calls and texts arrive late or not at all. Allow it in the app’s battery settings."
        case (.battery, _): "Android may put the app to sleep: calls and texts can arrive late. Exempt it from battery optimisation."
        case (.sim, _): "There is no SIM that can be used. Check it in the Android phone."
        case (.permissionBluetooth, _): "Without it this iPhone can’t connect over Bluetooth."
        case (.permissionSms, _): "Without it texts are neither received nor sent here."
        case (.permissionPhone, _): "Without it the SIMs and ringing calls are unknown here."
        case (.permissionCalls, _): "Without it calls can’t be answered, ended or placed from here."
        case (.permissionCallLog, _): "Without it the list of calls is empty and callers have no number."
        case (.permissionContacts, _): "Without it names come only from this iPhone’s contacts."
        case (.permissionSaveContacts, _): "Optional. Without it contacts can’t be saved on the Android phone from here."
        case (.permissionNotifications, _): "Without it the Android app can’t tell you what it needs."
        case (.callControl, _): "Without it mute, tones and the end of a call are not always known here."
        case (.helper, .oldVersion): "It works, and is from another version of \(AppBrand.displayName). It is replaced by itself when nothing is going on."
        case (.helper, .starting): "It is starting. Calls have no sound here until it runs."
        case (.helper, .switchedOffHere): "You switched it off. Calls have no sound here, and internet sharing can’t be switched."
        case (.helper, _): "It is not running. Calls have no sound here, and internet sharing can’t be switched. Start it in \(AppBrand.displayName) on the Android phone."
        case (.wirelessDebugging, .noWifi): "The helper needs a Wi‑Fi network to start. Connect the Android phone to one."
        case (.wirelessDebugging, .developerOptionsOff): "The helper needs Android’s developer options. Turn them on in Android’s Settings."
        case (.wirelessDebugging, .otherWifi): "Wireless debugging is not allowed in this Wi‑Fi network yet. Allow it on the Android phone."
        case (.wirelessDebugging, .notPaired): "Android has forgotten the helper. Pair it again in \(AppBrand.displayName) on the Android phone."
        case (.wirelessDebugging, _): "The helper can’t start without it. Turn it on in Android’s developer options."
        case (.helperReturns, .notAvailable): "After a restart of the Android phone you have to start the helper by hand."
        case (.helperReturns, _): "The helper doesn’t come back by itself after a restart of the Android phone."
        case (.helperKey, .expiresSoon): "It is \(value) days old. Android may forget it after 7 days. Pair it again in \(AppBrand.displayName) on the Android phone."
        case (.helperKey, _): "The helper is not paired with Android. Pair it in \(AppBrand.displayName) on the Android phone."
        case (.callCapture, .notTried), (.callInjection, .notTried): "Known after the first call with sound."
        case (.callCapture, _): "The other side may not be heard here on this phone."
        case (.callInjection, _): "Your voice may not get into the call on this phone."
        case (.callSilence, .notAvailable): "This Android phone plays the call too, and its microphone stays on: every way was tried, and with none of them the call goes on."
        case (.callSilence, .notConfirmed): "Not found out for this model yet. The Android phone tries it in the first calls on this iPhone; until a way is found, it plays the call too."
        case (.callSilence, _): "The Android phone may be heard during a call that this iPhone carries."
        default: "Something else on the Android phone needs attention. Open \(AppBrand.displayName) there."
        }
    }
}
