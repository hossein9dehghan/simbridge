import SimBridgeProtocol
import SwiftUI

/// A problem report: the user sees all of it, and only the user's hand takes it out of this iPhone. The text is English, for whoever helps.
struct ProblemReportView: View {
    @Environment(AppModel.self) private var model
    @State private var isCopied = false

    private var maker: ReportMaker { model.reports }

    var body: some View {
        List {
            Section {
                Text("This is all of it. \(AppBrand.displayName) sends nothing by itself: you choose whom you give it to. It is written in English for whoever helps you.")
                    .foregroundStyle(Palette.textSecondary)
            }
            Section {
                Text(verbatim: maker.text)
                    .font(.footnote.monospaced())
                    .textSelection(.enabled)
                    .environment(\.layoutDirection, .leftToRight)
                    .accessibilityIdentifier("reportText")
            } footer: {
                VStack(alignment: .leading, spacing: Spacing.s) {
                    if let androidPart { Text(androidPart) }
                    Text("Never in it: phone numbers, names, messages, codes, networks, addresses, keys or files. The times are those of the connection to your Android phone.")
                }
            }
            Section {
                ShareLink(item: maker.text) { Label("Share…", systemImage: "square.and.arrow.up") }
                Button {
                    UIPasteboard.general.string = maker.text
                    Haptics.play(.success)
                    isCopied = true
                } label: {
                    Label(isCopied ? "Copied" : "Copy", systemImage: isCopied ? "checkmark" : "doc.on.doc")
                }
            }
            .disabled(maker.text.isEmpty || maker.android == .asking)
        }
        .navigationTitle("Problem Report")
        .navigationBarTitleDisplayMode(.inline)
        .task { await make() }
        .refreshable { await make() }
    }

    private func make() async {
        isCopied = false
        await model.makeReport()
    }

    private var androidPart: LocalizedStringKey? {
        switch maker.android {
        case .notAsked: nil
        case .asking: "Asking the Android phone…"
        case .included: "The Android phone’s part is at the end."
        case .notAllowed: "Without the Android phone’s part: it can be allowed there, under “Send a problem report”. It can also be shared from there."
        case .needsUpdate: "Without the Android phone’s part: the \(AppBrand.displayName) app there is too old for it."
        case .notReached: "Without the Android phone’s part: it can’t be asked now."
        }
    }
}

/// How the Android phone is kept silent in calls: a test during a call.
struct SoundTestView: View {
    @Environment(AppModel.self) private var model

    private var test: SoundTest { model.soundTest }

    var body: some View {
        List {
            Section {
                Text("The Android phone finds out, in about 30 seconds, how it can be kept silent in calls on this iPhone. Everything is put back at the end.")
                    .foregroundStyle(Palette.textSecondary)
            }
            if test.isRunning { running } else { steps }
            if let state = test.state, !state.results.isEmpty || state.phase == .stopped || state.phase == .callEnded { results(state) }
            if test.state?.playsToo == true {
                Section { Label("This Android phone plays the call too, and its microphone stays on: every way was tried, and with none of them the call goes on.", systemImage: "exclamationmark.triangle") }
            }
        }
        .navigationTitle("Test Call Sound")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { test.opened() }
        .onDisappear { test.closed() }
    }

    private var steps: some View {
        Section {
            ForEach(Array(guide.enumerated()), id: \.offset) { index, step in
                Label { Text(step) } icon: { Image(systemName: "\(index + 1).circle.fill").foregroundStyle(Palette.textPrimary) }
            }
            Button("Start the Test") { Task { await test.start() } }
                .disabled(test.unavailable != nil || test.problem != nil || test.isAsking)
                .accessibilityIdentifier("startSoundTest")
        } footer: {
            VStack(alignment: .leading, spacing: Spacing.s) {
                if let why { Text(why).foregroundStyle(Palette.textPrimary) }
                Text("Nothing is recorded or stored, only numbers. No tones are played: the other person hears only you. While it lasts, the room around the Android phone may be heard too.")
            }
        }
    }

    private var running: some View {
        Section {
            Text(test.state.flatMap { $0.step.title } ?? "The call as it is, for a moment").font(.headline)
            Text("\(Int(test.state?.leftS ?? 0)) seconds left").foregroundStyle(Palette.textSecondary).monospacedDigit()
            Button("Stop the Test", role: .destructive) { Task { await test.stop() } }
        } footer: {
            Text("Keep talking. Everything is put back at the end, also if something goes wrong.")
        }
    }

    private func results(_ state: SBSoundTestState) -> some View {
        Section {
            if state.phase == .stopped { Text("The test was stopped.") }
            if state.phase == .callEnded { Text("The call ended before the test did.") }
            ForEach(Array(state.results.enumerated()), id: \.offset) { _, result in
                VStack(alignment: .leading, spacing: Spacing.xxs) {
                    Text(result.step.title ?? "Something else")
                    Text(result.outcome.text(of: result.step)).font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
                .accessibilityElement(children: .combine)
                if test.asks(about: result.step) { heard(result.step) }
            }
        } header: {
            Text("Result of the Test")
        } footer: {
            if state.confirmed { Text("People have listened to this model: the test changes nothing that is known of it.") }
        }
    }

    /// Only a person can say it.
    @ViewBuilder private func heard(_ step: SoundTest.Step) -> some View {
        if let silent = test.heard[step] {
            Label(silent ? "You heard nothing from the Android phone." : "You heard the call from the Android phone.", systemImage: "ear")
                .font(.subheadline)
        } else {
            HStack {
                Text("What did you hear from the Android phone?").font(.subheadline)
                Spacer()
                Button("Nothing") { Task { await test.listened(step, silent: true) } }.buttonStyle(.bordered)
                Button("The Call") { Task { await test.listened(step, silent: false) } }.buttonStyle(.bordered)
            }
        }
    }

    private var guide: [LocalizedStringKey] {
        [
            "Be in a call on this iPhone, with somebody who knows about the test.",
            "Both of you keep talking. The sound may be missing for a second or two.",
            "Listen to the Android phone: at first it plays the call, then it should be silent.",
        ]
    }

    private var why: LocalizedStringKey? {
        switch test.problem {
        case .needsUpdate: return "The \(AppBrand.displayName) app on your Android phone has no such test yet. Update it there."
        case .some: return "The Android phone can’t be asked now. Connect it and try again."
        case nil: break
        }
        return switch test.unavailable {
        case .noCall: "Possible during a call that you have on this iPhone."
        case .switchedOff: "“Silence this phone” is off on the Android phone. Turn it on there first."
        case .needsHelper: test.state == nil ? nil : "The helper for call audio is not connected on the Android phone."
        default: nil
        }
    }
}

extension SBSoundTestState.Step {
    var title: LocalizedStringKey? {
        switch self {
        case .plain: "The call as it is"
        case .headset: "Silent as with a headset"
        case .mute: "Silent by muting"
        case .microphone: "The Android phone’s microphone off"
        case .unspecified, .UNRECOGNIZED: nil
        }
    }
}

extension SBSoundTestState.Outcome {
    func text(of step: SBSoundTestState.Step) -> LocalizedStringKey {
        switch self {
        case .works where step == .plain: "Both sides came through."
        case .works where step == .microphone: "Your voice still reaches the call, so the microphone is switched off too."
        case .works: "The call goes on with it."
        case .refused: "The phone does not take it."
        case .noSound: "The other person could not be heard any more. It was undone."
        case .noVoice: "Your voice went no further. It was undone."
        case .fought: "The phone undid it again and again."
        case .unclear, .unspecified, .UNRECOGNIZED: "It cannot be told: not enough was said."
        }
    }
}
