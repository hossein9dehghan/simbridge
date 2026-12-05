import SwiftUI

/// When the Android phone sends a text.
struct SendLaterSheet: View {
    let text: String
    let schedule: (Date) async -> ScheduledTexts.Problem?

    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var date = Self.next(hours: 1)
    @State private var isSending = false
    @State private var problem: ScheduledTexts.Problem?

    /// Full five minutes, so that the clock shows what was meant.
    private static func next(hours: Int) -> Date {
        let seconds = Date.now.addingTimeInterval(Double(hours) * 3600).timeIntervalSinceReferenceDate
        return Date(timeIntervalSinceReferenceDate: (seconds / 300).rounded(.up) * 300)
    }

    /// This evening, or tomorrow, at a full hour.
    private static func at(_ hour: Int, days: Int) -> Date? {
        let calendar = Calendar.current
        let day = calendar.date(byAdding: .day, value: days, to: calendar.startOfDay(for: .now))
        return day.flatMap { calendar.date(bySettingHour: hour, minute: 0, second: 0, of: $0) }.flatMap { $0 > .now.addingTimeInterval(120) ? $0 : nil }
    }

    private var range: ClosedRange<Date> { Date.now.addingTimeInterval(60)...Date.now.addingTimeInterval(ScheduledTexts.longest - 3600) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(verbatim: text).lineLimit(4).naturalDirection(for: text)
                }
                Section {
                    choice("In 1 hour", Self.next(hours: 1))
                    if let tonight = Self.at(20, days: 0) { choice("This evening", tonight) }
                    if let morning = Self.at(8, days: 1) { choice("Tomorrow morning", morning) }
                }
                Section {
                    DatePicker("Date and time", selection: $date, in: range, displayedComponents: [.date, .hourAndMinute])
                        .datePickerStyle(.graphical)
                } footer: {
                    VStack(alignment: .leading, spacing: Spacing.s) {
                        Text("Your Android phone sends it at this time, also when this iPhone is away. It has to be on and needs reception; up to an hour late it still sends it, later not any more.")
                        if model.scheduled.isInexact { Text("Android does not allow \(AppBrand.displayName) exact times there: it may go out some minutes late.") }
                        if !model.connection.isUsable { Text("The Android phone is not connected.").foregroundStyle(Palette.danger) }
                    }
                }
            }
            .navigationTitle("Send Later")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button {
                        isSending = true
                        Task {
                            problem = await schedule(max(date, .now.addingTimeInterval(30)))
                            isSending = false
                            if problem == nil { dismiss() }
                        }
                    } label: {
                        if isSending { ProgressView() } else { Text("Schedule") }
                    }
                    .disabled(isSending || !model.connection.isUsable)
                    .accessibilityIdentifier("schedule")
                }
            }
            .alert("Not scheduled", isPresented: Binding { problem != nil } set: { if !$0 { problem = nil } }, presenting: problem) { _ in
                Button("OK", role: .cancel) {}
            } message: { Text($0.message) }
        }
        .presentationDetents([.large])
    }

    private func choice(_ title: LocalizedStringKey, _ choice: Date) -> some View {
        Button { date = choice } label: {
            HStack {
                Text(title).foregroundStyle(Palette.textPrimary)
                Spacer()
                Text(choice, format: .dateTime.weekday(.abbreviated).hour().minute()).foregroundStyle(Palette.textSecondary)
                if date == choice { Image(systemName: "checkmark").fontWeight(.semibold) }
            }
        }
        .accessibilityAddTraits(date == choice ? .isSelected : [])
    }
}

extension ScheduledTexts.Problem {
    var message: LocalizedStringKey {
        switch self {
        case .notConnected: "The Android phone is not connected."
        case .tooMany: "The Android phone keeps at most 50 scheduled texts, and takes at most 100 a day."
        case .invalid: "The Android phone doesn’t accept this text or this time."
        case .notAllowed: "\(AppBrand.displayName) may not send texts on the Android phone. Allow it there."
        case .needsUpdate: "The \(AppBrand.displayName) app on your Android phone can’t send later yet. Update it there."
        case .notKept: "It could not be kept on this iPhone. Try again."
        case .gone: "The Android phone doesn’t know it any more."
        case .tooLate: "It is being sent already."
        }
    }
}

/// A text that waits for its time, at the end of its conversation.
struct ScheduledBubble: View {
    let text: ScheduledText
    @Environment(AppModel.self) private var model
    @State private var problem: ScheduledTexts.Problem?

    var body: some View {
        VStack(alignment: .trailing, spacing: Spacing.xs) {
            Menu {
                ScheduledMenu(text: text, problem: $problem)
            } label: {
                Text(verbatim: text.text)
                    .font(.body)
                    .foregroundStyle(Palette.textPrimary)
                    .multilineTextAlignment(.leading)
                    .naturalDirection(for: text.text)
                    .padding(.horizontal, Spacing.m + 2)
                    .padding(.vertical, Spacing.s)
                    .background(RoundedRectangle(cornerRadius: Radius.bubble, style: .continuous).strokeBorder(Palette.textTertiary, style: StrokeStyle(lineWidth: 1.2, dash: [5, 4])))
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.leading, 64)
            .accessibilityLabel(Text("You: \(text.text)"))
            ScheduledState(text: text, alignment: .trailing).font(.caption2.weight(.semibold)).padding(.horizontal, Spacing.xs)
        }
        .frame(maxWidth: .infinity, alignment: .trailing)
        .padding(.top, Spacing.s)
        .scheduledProblem($problem)
    }
}

struct ScheduledState: View {
    let text: ScheduledText
    var alignment = TextAlignment.leading
    @Environment(AppModel.self) private var model

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: Spacing.xs) {
            Image(systemName: text.isOver ? "exclamationmark.circle" : "clock").accessibilityHidden(true)
            words.multilineTextAlignment(alignment)
            if model.scheduled.cancelling.contains(text.id) { ProgressView().controlSize(.mini) }
        }
        .foregroundStyle(text.isOver ? Palette.danger : Palette.textSecondary)
        .accessibilityElement(children: .combine)
    }

    private var words: Text {
        let date = text.sendAt.formatted(.dateTime.weekday(.abbreviated).day().month(.abbreviated).hour().minute())
        return switch text.state {
        case .waiting: Text("Will be sent \(date)")
        case .unconfirmed: Text("For \(date). The Android phone has not confirmed it yet.")
        case .missed: Text("Not sent \(date): the Android phone was off.")
        case .failed: Text("Not sent \(date): the Android phone could not send it.")
        case .lost: Text("Not sent \(date): the Android phone doesn’t know it any more.")
        }
    }
}

struct ScheduledMenu: View {
    let text: ScheduledText
    @Binding var problem: ScheduledTexts.Problem?
    @Environment(AppModel.self) private var model

    var body: some View {
        Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = text.text }
        Button("Send Now", systemImage: "paperplane") { Task { problem = await model.sendNow(text) } }
            .disabled(!model.connection.isUsable)
        Button(text.isOver ? "Delete" : "Cancel Sending", systemImage: "trash", role: .destructive) { Task { problem = await model.scheduled.cancel(text.id) } }
            .disabled(!text.isOver && !model.connection.isUsable)
    }
}

extension View {
    func scheduledProblem(_ problem: Binding<ScheduledTexts.Problem?>) -> some View {
        alert("Not changed", isPresented: Binding { problem.wrappedValue != nil } set: { if !$0 { problem.wrappedValue = nil } }, presenting: problem.wrappedValue) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0.message) }
    }
}

/// Every text that waits, or did not go out.
struct ScheduledTextsView: View {
    @Environment(AppModel.self) private var model
    @State private var problem: ScheduledTexts.Problem?

    var body: some View {
        List {
            if !model.scheduled.texts.isEmpty {
                Section {
                    ForEach(model.scheduled.texts) { text in
                        Button { model.showThread(text.threadID) } label: {
                            VStack(alignment: .leading, spacing: Spacing.xs) {
                                Text(verbatim: model.personName(text.address)).font(.headline)
                                Text(verbatim: text.text).lineLimit(3).naturalDirection(for: text.text)
                                ScheduledState(text: text).font(.footnote)
                            }
                            .foregroundStyle(Palette.textPrimary)
                            .padding(.vertical, Spacing.xxs)
                        }
                        .contextMenu { ScheduledMenu(text: text, problem: $problem) }
                        .swipeActions {
                            Button(text.isOver ? "Delete" : "Cancel", systemImage: text.isOver ? "trash.fill" : "xmark", role: .destructive) {
                                Task { problem = await model.scheduled.cancel(text.id) }
                            }
                            .tint(Palette.dangerFill)
                            .disabled(!text.isOver && !model.connection.isUsable)
                        }
                    }
                } footer: {
                    Text("They are kept on the Android phone until they are sent. Unpairing cancels them. To change one, cancel it and write it again.")
                }
            }
        }
        .overlay {
            if model.scheduled.texts.isEmpty {
                EmptyStateView(systemImage: "clock", title: "Nothing scheduled", message: "In a conversation, touch and hold the send button and choose Send Later.")
            }
        }
        .navigationTitle("Scheduled Texts")
        .navigationBarTitleDisplayMode(.inline)
        .scheduledProblem($problem)
    }
}
