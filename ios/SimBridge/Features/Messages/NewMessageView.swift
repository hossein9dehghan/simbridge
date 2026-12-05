import SwiftUI

/// Pick who to text: a contact, or any number typed in the field.
struct NewMessageView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @FocusState private var isFocused: Bool

    private var matches: [Contact] {
        guard !query.isEmpty else { return model.contacts }
        return model.contacts.filter { $0.matches(query) }
    }

    private var prompt: Text { !model.contacts.isEmpty ? Text("Name or number") : Text("Phone number") }

    private var typedNumber: String? {
        let cleaned = AddressMatcher.cleaned(query)
        // What the Android phone accepts: at least a short code, at most 40 characters.
        return AppModel.digits(cleaned).count >= 3 && cleaned.count <= 40 && !query.contains(where: \.isLetter) ? cleaned : nil
    }

    var body: some View {
        NavigationStack {
            List {
                if let typedNumber {
                    Button { open(typedNumber) } label: {
                        HStack(spacing: Spacing.m) {
                            AvatarView(name: typedNumber, kind: .unknown, size: Size.avatarSmall)
                            VStack(alignment: .leading, spacing: 0) {
                                Text("Send to this number").font(.subheadline.weight(.semibold))
                                PhoneNumberText(number: typedNumber).font(.footnote).foregroundStyle(Palette.textSecondary)
                            }
                        }
                    }
                }
                ForEach(matches) { contact in
                    Button { open(contact.primaryNumber) } label: { ContactRow(contact: contact, showsNumber: true) }
                            .alignmentGuide(.listRowSeparatorLeading) { _ in Size.avatarSmall + Spacing.m }
                }
            }
            .listStyle(.plain)
            .foregroundStyle(Palette.textPrimary)
            .overlay {
                if model.contacts.isEmpty, typedNumber == nil {
                    EmptyStateView(systemImage: "number", title: "Type a number", message: "There are no contacts from your Android phone here yet. Type the full phone number to text someone.")
                } else if matches.isEmpty, typedNumber == nil {
                    EmptyStateView(systemImage: "magnifyingglass", title: "No matches", message: "Type a full phone number to text someone who isn’t in your contacts.")
                }
            }
            .safeAreaBar(edge: .top, spacing: 0) {
                HStack(spacing: Spacing.s) {
                    Text("To:").foregroundStyle(Palette.textSecondary)
                    TextField(text: $query, prompt: prompt.foregroundStyle(Palette.textTertiary)) { prompt }
                        .focused($isFocused)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.words)
                        .keyboardType(model.contacts.isEmpty ? .phonePad : .default)
                }
                .padding(.horizontal, Spacing.l)
                .frame(minHeight: 44)
                .glassSurface(in: RoundedRectangle(cornerRadius: 22, style: .continuous), interactive: true)
                .padding(.horizontal, Spacing.l)
                .padding(.vertical, Spacing.s)
            }
            .navigationTitle("New Message")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(role: .close) { dismiss() }
                }
            }
        }
        .onAppear { if LaunchOptions.current.screen == nil { isFocused = true } }
    }

    private func open(_ number: String) {
        dismiss()
        model.showThread(withNumber: number)
    }
}
