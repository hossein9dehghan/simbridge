import SwiftUI

/// A contact of the Android phone: its name, numbers and e-mails. Everything else of it stays as it is there.
struct AndroidContactEditor: View {
    private struct Line: Identifiable {
        let id = UUID()
        var text: String
        /// One of `kinds`, or the phone's own words.
        var label: String
        /// As it came; nil for a new one.
        var original: (text: String, label: String, kind: String?, rowID: Int?)?
    }

    static let emailKinds = ["home", "work", "mobile", "other"]

    private let key: String
    private let version: String
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name: String
    @State private var numbers: [Line]
    @State private var emails: [Line]
    @State private var isSaving = false
    @State private var problem: AppModel.ContactProblem?
    private let before: ContactSnapshot

    init(_ contact: ContactSnapshot) {
        key = contact.lookupKey
        version = contact.version
        before = contact
        _name = State(initialValue: contact.name)
        _numbers = State(initialValue: contact.numbers.map { Line(text: $0.number, label: $0.kind ?? $0.label, original: ($0.number, $0.label, $0.kind, $0.rowID)) })
        _emails = State(initialValue: contact.emails.map { Line(text: $0.address, label: $0.kind ?? $0.label, original: ($0.address, $0.label, $0.kind, $0.rowID)) })
    }

    private var trimmedName: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }
    private var wantedNumbers: [ContactNumber] {
        numbers.filter { (1...ContactOutbox.maximumNumber).contains($0.text.count) && !AddressMatcher.digits($0.text).isEmpty }
            .map { ContactNumber(number: $0.text.trimmingCharacters(in: .whitespaces), normalized: "", label: label($0), rowID: $0.original?.rowID) }
    }
    private var wantedEmails: [ContactEmail] {
        emails.filter { !$0.text.trimmingCharacters(in: .whitespaces).isEmpty }
            .map { ContactEmail(address: $0.text.trimmingCharacters(in: .whitespaces), label: label($0), rowID: $0.original?.rowID) }
    }
    /// What came from the phone goes back in its own words: then it keeps its kind.
    private func label(_ line: Line) -> String {
        guard let original = line.original, line.label == original.kind ?? original.label else { return line.label }
        return original.label
    }
    private var canSave: Bool {
        !trimmedName.isEmpty && trimmedName.count <= ContactOutbox.maximumName && !wantedNumbers.isEmpty && wantedEmails.allSatisfy { Self.isEmail($0.address) } && hasChanges && !isSaving
    }
    private var hasChanges: Bool {
        trimmedName != before.name || wantedNumbers != before.numbers.map { ContactNumber(number: $0.number, normalized: "", label: $0.label, rowID: $0.rowID) }
            || wantedEmails != before.emails.map { ContactEmail(address: $0.address, label: $0.label, rowID: $0.rowID) }
    }

    static func isEmail(_ text: String) -> Bool { text.contains("@") && text.count <= 200 && !text.contains(where: \.isWhitespace) }

    var body: some View {
        NavigationStack {
            Form {
                Section { TextField("Name", text: $name).textContentType(.name).accessibilityIdentifier("contactName") }
                Section {
                    lines($numbers, ContactEditor.labels, "Phone")
                        .keyboardType(.phonePad)
                        .environment(\.layoutDirection, .leftToRight)
                    if numbers.count < ContactOutbox.maximumNumbers {
                        Button("Add Phone", systemImage: "plus.circle.fill") { numbers.append(Line(text: "", label: "mobile")) }
                    }
                }
                Section {
                    lines($emails, Self.emailKinds, "E-mail")
                        .keyboardType(.emailAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    if emails.count < 20 { Button("Add E-mail", systemImage: "plus.circle.fill") { emails.append(Line(text: "", label: "home")) } }
                } footer: {
                    if model.connection.isUsable {
                        Text("Changed on the Android phone. Its picture, account and everything not shown here stay.")
                    } else {
                        Text("The Android phone is not connected. The change is kept here and sent as soon as it is.")
                    }
                }
            }
            .navigationTitle("Edit on Android")
            .navigationBarTitleDisplayMode(.inline)
            .interactiveDismissDisabled(hasChanges)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button(role: .confirm, action: save).disabled(!canSave).accessibilityLabel(Text("Save")).accessibilityIdentifier("saveContact")
                }
            }
            .contactProblem($problem)
        }
    }

    private func lines(_ lines: Binding<[Line]>, _ kinds: [String], _ prompt: LocalizedStringKey) -> some View {
        ForEach(lines) { $line in
            HStack {
                Picker("Label", selection: $line.label) {
                    let own = line.original.map { $0.kind ?? $0.label }
                    ForEach(kinds + (own.map { kinds.contains($0) ? [] : [$0] } ?? []), id: \.self) { PhoneLabel($0).text.tag($0) }
                }
                .labelsHidden()
                .fixedSize()
                Divider()
                TextField(prompt, text: $line.text)
            }
        }
        .onDelete { lines.wrappedValue.remove(atOffsets: $0) }
    }

    private func save() {
        isSaving = true
        Task {
            problem = await model.edit(key, version: version, name: trimmedName, numbers: wantedNumbers, emails: wantedEmails)
            isSaving = false
            if problem == nil {
                Haptics.play(.success)
                dismiss()
            }
        }
    }
}

/// Changed on both phones: the user decides which counts.
struct ContactConflictView: View {
    let draft: ContactDraft
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let there = model.androidContact(draft.lookupKey)
        NavigationStack {
            List {
                Section {
                    if let there {
                        rows(there.name, there.numbers.map(\.number), there.emails.map(\.address))
                    } else {
                        Text("The contact is not on the Android phone any more. Discard it and make a new one.")
                    }
                } header: {
                    Text("On the Android phone now")
                }
                Section {
                    rows(draft.name, draft.numbers.map(\.number), draft.edit?.emails.map(\.address) ?? [])
                } header: {
                    Text("Your change")
                }
                Section {
                    if there != nil { Button("Use My Change") { resolve(mine: true) } }
                    Button("Keep the Android Phone’s", role: .destructive) { resolve(mine: false) }
                } footer: {
                    Text("This contact was changed on the Android phone after you opened it here. Nothing was written.")
                }
            }
            .navigationTitle("Changed on Both Phones")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
        }
        .task { await model.refreshContacts() }
    }

    @ViewBuilder private func rows(_ name: String, _ numbers: [String], _ emails: [String]) -> some View {
        Text(verbatim: name).font(.headline)
        ForEach(numbers, id: \.self) { PhoneNumberText(number: $0) }
        ForEach(emails, id: \.self) { Text(verbatim: BidiText.isolatedLTR($0)) }
    }

    private func resolve(mine: Bool) {
        Task {
            await model.resolve(draft, useMine: mine)
            dismiss()
        }
    }
}
