import SwiftUI

/// Something outside asked for a call. The user decides, with the number in full.
struct DialQuestion: Identifiable, Equatable {
    enum Source: Equatable { case link, text }

    let id = UUID()
    let source: Source
    /// At least one; with several the user chooses.
    let numbers: [String]
}

struct DialQuestionView: View {
    let question: DialQuestion
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var number: String
    @State private var chosenSim: SimSlot?

    init(_ question: DialQuestion) {
        self.question = question
        _number = State(initialValue: question.numbers.first ?? "")
    }

    private var sim: SimSlot { chosenSim ?? model.wantedSim(for: number) ?? model.defaultSim }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if question.numbers.count > 1 {
                        Picker(selection: $number) {
                            ForEach(question.numbers, id: \.self) { who($0).tag($0) }
                        } label: {
                            Text("Number")
                        }
                        .pickerStyle(.inline)
                        .labelsHidden()
                    } else {
                        who(number).font(.title3)
                    }
                } footer: {
                    switch question.source {
                    case .link: Text("A link asked for this call. Nothing is dialed before you tap Call.")
                    case .text: Text("Found in the text. Nothing is dialed before you tap Call.")
                    }
                }
                if !model.device.sims.isEmpty {
                    Section {
                        Picker(selection: Binding { sim } set: { chosenSim = $0 }) {
                            ForEach(model.device.sims) { card in Text("SIM \(card.slot.rawValue), \(card.carrier)").tag(card.slot) }
                        } label: {
                            Text("SIM")
                        }
                    }
                }
            }
            .safeAreaBar(edge: .bottom) {
                Button {
                    dismiss()
                    model.placeAsked(number, sim: sim)
                } label: {
                    Label("Call", systemImage: "phone.fill").font(.headline).foregroundStyle(.white).frame(maxWidth: .infinity)
                }
                .buttonStyle(.glassProminent)
                .tint(Palette.callGreen)
                .controlSize(.large)
                .padding(.horizontal, Spacing.l)
                .padding(.bottom, Spacing.s)
                .accessibilityIdentifier("dial.call")
            }
            .navigationTitle("Call with \(AppBrand.displayName)?")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
        }
        .presentationDetents(question.numbers.count > 2 ? [.large] : [.medium])
    }

    @ViewBuilder private func who(_ number: String) -> some View {
        if let contact = model.contact(forNumber: number) {
            VStack(alignment: .leading, spacing: Spacing.xxs) {
                Text(verbatim: contact.name)
                PhoneNumberText(number: number).font(.subheadline).foregroundStyle(Palette.textSecondary)
            }
            .accessibilityElement(children: .combine)
        } else {
            PhoneNumberText(number: number)
        }
    }
}

extension AppModel {
    /// A link or a shared text asks for a call. Never dials: at most a question, or why not.
    func ask(_ source: DialQuestion.Source, _ numbers: [String]) {
        guard !numbers.isEmpty else { return callProblem = .invalidNumber }
        guard controller.status.isPaired != false, !showsOnboarding else { return callProblem = .notConnected }
        guard activeCall == nil else { return callProblem = .busy }
        dialQuestion = DialQuestion(source: source, numbers: numbers)
    }

    /// The user's yes.
    func placeAsked(_ number: String, sim: SimSlot) {
        guard activeCall == nil else { return callProblem = .busy }
        Task { await controller.verify() }
        placeCall(to: number, sim: sim)
    }
}
