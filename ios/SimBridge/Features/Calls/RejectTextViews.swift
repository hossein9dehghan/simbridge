import SwiftUI

/// Above the tab bar while a call rings here: iOS has no place for this on its own screen of a call.
struct RingingAccessory: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model
    @State private var isChoosing = false

    var body: some View {
        Button { isChoosing = true } label: {
            HStack(spacing: Spacing.m) {
                Image(systemName: "phone.arrow.down.left.fill").foregroundStyle(Palette.success).accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 0) {
                    Text("\(call.displayName) is calling").font(.footnote.weight(.semibold)).foregroundStyle(Palette.textPrimary)
                    Text("Reject with a Text").font(.caption2).foregroundStyle(Palette.textSecondary)
                }
                .lineLimit(1)
                .minimumScaleFactor(0.85)
                Spacer(minLength: 0)
                Image(systemName: "chevron.up").font(.footnote.weight(.semibold)).foregroundStyle(Palette.textTertiary).accessibilityHidden(true)
            }
            .frame(maxWidth: .infinity, minHeight: Size.minTouch)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .padding(.horizontal, Spacing.l)
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityIdentifier("rejectWithText")
        .sheet(isPresented: $isChoosing) { RejectTextSheet(call: call).softEdges() }
    }
}

/// The user's texts, or a new one.
struct RejectTextSheet: View {
    let call: ActiveCall
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var typed = ""

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(model.rejectTexts, id: \.self) { text in
                        Button { send(text) } label: { Text(verbatim: text).foregroundStyle(Palette.textPrimary).naturalDirection(for: text) }
                    }
                    HStack(spacing: Spacing.s) {
                        TextField("Write…", text: $typed, axis: .vertical).lineLimit(1...4)
                        Button { send(typed) } label: { Image(systemName: "arrow.up.circle.fill").font(.title2) }
                            .buttonStyle(.plain)
                            .disabled(typed.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                            .accessibilityLabel(Text("Send"))
                    }
                } footer: {
                    Text("The call is rejected on both phones, and the text goes to the caller from your Android phone’s number.")
                }
            }
            .navigationTitle(Text(verbatim: call.displayName))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .presentationDetents([.medium, .large])
        // Answered, or over.
        .onChange(of: model.ringing?.id) { if model.ringing?.id != call.id { dismiss() } }
    }

    private func send(_ text: String) {
        model.reject(call.id, with: String(text.prefix(RejectTexts.longest)))
        dismiss()
    }
}

/// The texts in Settings.
struct RejectTextsView: View {
    @Environment(AppModel.self) private var model
    @AppStorage(NotificationSettings.ringingKey) private var isOffered = true
    @State private var texts: [String] = []
    @State private var new = ""

    var body: some View {
        List {
            Section {
                ForEach(texts.indices, id: \.self) { index in
                    TextField("Text", text: $texts[index], axis: .vertical).lineLimit(1...3).onSubmit(save)
                }
                .onDelete { texts.remove(atOffsets: $0); save() }
                .onMove { texts.move(fromOffsets: $0, toOffset: $1); save() }
                if texts.count < RejectTexts.maximum {
                    TextField("Add a text", text: $new, axis: .vertical).lineLimit(1...3).onSubmit(add)
                }
            } footer: {
                Text("While a call rings, the first three are buttons of its notification. All of them are in \(AppBrand.displayName), above the tab bar, when it is open. iOS does not let an app put buttons on the screen of a ringing call.")
            }
            Section {
                Toggle("Notification while it rings", isOn: $isOffered).tint(.green)
            } footer: {
                Text("It comes without sound and without a banner: you find it in Notification Center.")
            }
            Section {
                Button("Use the Texts of the App") {
                    model.resetRejectTexts()
                    texts = model.rejectTexts
                }
            }
        }
        .navigationTitle("Reject with a Text")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .topBarTrailing) { EditButton() } }
        .onAppear { texts = model.rejectTexts }
        .onDisappear {
            add()
            save()
        }
    }

    private func add() {
        let text = new.trimmingCharacters(in: .whitespacesAndNewlines)
        new = ""
        guard !text.isEmpty else { return }
        texts.append(text)
        save()
    }

    private func save() { if texts != model.rejectTexts { model.setRejectTexts(texts) } }
}
