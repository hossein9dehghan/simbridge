import SwiftUI

/// A service code that was typed, to be run after a yes.
struct ServiceCodeRequest: Identifiable, Equatable {
    let code: String
    let kind: ServiceCode.Kind
    let sim: SimSlot
    var id: String { code }
}

extension View {
    /// Asks first, always; then shows what the carrier says.
    func runsServiceCodes(_ request: Binding<ServiceCodeRequest?>, started: @escaping () -> Void) -> some View {
        modifier(RunsServiceCodes(request: request, started: started))
    }
}

private struct RunsServiceCodes: ViewModifier {
    @Binding var request: ServiceCodeRequest?
    let started: () -> Void
    @Environment(AppModel.self) private var model

    func body(content: Content) -> some View {
        content
            .alert(title, isPresented: Binding { request != nil } set: { if !$0 { request = nil } }, presenting: request) { request in
                if request.kind == .refused {
                    Button("OK", role: .cancel) {}
                } else {
                    Button("Cancel", role: .cancel) {}
                    Button(changes(request) == nil ? "Run" : "Change It", role: changes(request) == nil ? nil : .destructive) { run(request) }
                }
            } message: { request in
                Text(message(request))
            }
            .sheet(isPresented: Binding { model.serviceCodes.run != nil } set: { if !$0 { model.serviceCodes.dismiss() } }) { ServiceCodeSheet().softEdges() }
    }

    private var title: Text {
        guard let request else { return Text(verbatim: "") }
        // The code in full, left to right.
        return Text("Run \(BidiText.isolatedLTR(request.code))?")
    }

    private func changes(_ request: ServiceCodeRequest) -> ServiceCode.Change? {
        if case .changes(let change) = request.kind { change } else { nil }
    }

    private func message(_ request: ServiceCodeRequest) -> LocalizedStringKey {
        let carrier = model.sim(request.sim)?.carrier ?? ""
        return switch request.kind {
        case .refused: "This code is not run from here: it is an emergency number, it changes a PIN, or it is meant for the phone itself."
        case .ask: "Your carrier runs it for SIM \(request.sim.rawValue) (\(carrier)). It can cost money."
        case .changes(.forwarding): "It changes call forwarding of SIM \(request.sim.rawValue) (\(carrier)): where your calls go."
        case .changes(.barring): "It changes call barring of SIM \(request.sim.rawValue) (\(carrier)): which calls are allowed."
        case .changes(.waiting): "It changes call waiting of SIM \(request.sim.rawValue) (\(carrier))."
        case .changes(.callerID): "It changes whether numbers are shown for SIM \(request.sim.rawValue) (\(carrier))."
        case .changes(.other): "It changes a service of SIM \(request.sim.rawValue) (\(carrier))."
        }
    }

    private func run(_ request: ServiceCodeRequest) {
        Haptics.play(.call)
        model.runServiceCode(request.code, sim: request.sim, changesService: changes(request) != nil)
        started()
    }
}

/// What the carrier says. It is gone when the sheet is closed.
private struct ServiceCodeSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false

    var body: some View {
        NavigationStack {
            List {
                if let run = model.serviceCodes.run {
                    Section {
                        content(run)
                    } footer: {
                        if case .answered = run.phase {
                            Text("A menu can’t be answered here. Dial the next choice as a code of its own, such as \(BidiText.isolatedLTR("*141*1#")).")
                        }
                    }
                    if case .answered(let text) = run.phase {
                        Section {
                            Button(copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc") {
                                UIPasteboard.general.string = text
                                Haptics.play(.tap)
                                copied = true
                            }
                        }
                    }
                }
            }
            .navigationTitle(Text(verbatim: BidiText.isolatedLTR(model.serviceCodes.run?.code ?? "")))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
    }

    @ViewBuilder private func content(_ run: ServiceCodeRunner.Run) -> some View {
        switch run.phase {
        case .sending, .running:
            HStack(spacing: Spacing.m) {
                ProgressView()
                Text("Waiting for the carrier…").foregroundStyle(Palette.textSecondary)
            }
        case .answered(let text):
            Text(verbatim: text)
                .naturalDirection(for: text)
                .textSelection(.enabled)
                .privacySensitive()
                .accessibilityIdentifier("carrierAnswer")
        case .refused: trouble("The carrier or the phone did not run it.")
        case .noService: trouble("The Android phone has no network that could take it.")
        case .timeout: trouble("The carrier did not answer in time. It may have been run all the same.")
        case .changesService: trouble("It was not run: it changes a service of the SIM. Dial it on the Android phone.")
        case .unknown: trouble("Nobody knows what became of it. It may have been run. Check before you run it again.")
        case .failed(let problem):
            switch problem {
            case .notConnected: trouble("It was not run: the Android phone is not connected.")
            case .noAnswer: trouble("The Android phone did not answer.")
            case .notAllowed: trouble("On your Android phone, open \(AppBrand.displayName) and allow it to make calls.")
            case .invalid: trouble("The Android phone doesn’t run this code.")
            case .notFound: trouble("That SIM is not in the Android phone.")
            case .busy: trouble("Another code or a call is in the way, or it was too often. Try again later.")
            case .needsUpdate: trouble("The \(AppBrand.displayName) app on your Android phone can’t run codes yet. Update it there.")
            case .failed: trouble("It didn’t work. Try it on the Android phone.")
            }
        }
    }

    private func trouble(_ text: LocalizedStringKey) -> some View {
        Label { Text(text) } icon: { Image(systemName: "exclamationmark.triangle").foregroundStyle(Palette.warning) }
    }
}
