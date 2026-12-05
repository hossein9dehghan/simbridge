import SwiftUI

/// A new contact: the name, the numbers, and where it goes.
struct ContactEditor: View {
    struct Request: Identifiable {
        let id = UUID()
        var givenName = ""
        var familyName = ""
        var numbers: [String] = [""]
        var labels: [String] = []
        var places: Set<ContactPlace>?
    }

    private struct Line: Identifiable {
        let id = UUID()
        var number: String
        var label = "mobile"
    }

    static let labels = ["mobile", "home", "work", "main", "other"]

    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var givenName: String
    @State private var familyName: String
    @State private var lines: [Line]
    @State private var places: Set<ContactPlace>
    @State private var isSaving = false
    @State private var problem: AppModel.ContactProblem?
    @FocusState private var isNameFocused: Bool

    init(_ request: Request, places: Set<ContactPlace>) {
        _givenName = State(initialValue: request.givenName)
        _familyName = State(initialValue: request.familyName)
        _lines = State(initialValue: request.numbers.enumerated().map { index, number in
            Line(number: number, label: request.labels.indices.contains(index) ? request.labels[index] : "mobile")
        })
        _places = State(initialValue: request.places ?? places)
    }

    private var validLines: [Line] {
        lines.filter { (1...ContactOutbox.maximumNumber).contains($0.number.count) && !AddressMatcher.digits($0.number).isEmpty && !$0.number.contains(where: \.isLetter) }
    }

    private var canSave: Bool { !places.isEmpty && !validLines.isEmpty && !isSaving }
    private var hasChanges: Bool { !(givenName + familyName).isEmpty || lines.contains { !$0.number.isEmpty } }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("First name", text: $givenName)
                        .textContentType(.givenName)
                        .focused($isNameFocused)
                    TextField("Last name", text: $familyName).textContentType(.familyName)
                }
                Section {
                    ForEach($lines) { $line in
                        HStack {
                            Picker("Label", selection: $line.label) {
                                ForEach(Self.labels + (Self.labels.contains(line.label) ? [] : [line.label]), id: \.self) { PhoneLabel($0).text.tag($0) }
                            }
                            .labelsHidden()
                            .fixedSize()
                            Divider()
                            TextField("Phone", text: $line.number)
                                .keyboardType(.phonePad)
                                .textContentType(.telephoneNumber)
                                .environment(\.layoutDirection, .leftToRight)
                                .accessibilityIdentifier("phone")
                        }
                    }
                    .onDelete { lines.remove(atOffsets: $0) }
                    if lines.count < ContactOutbox.maximumNumbers {
                        Button("Add Phone", systemImage: "plus.circle.fill") { lines.append(Line(number: "")) }
                    }
                }
                Section {
                    place(.iPhone, "This iPhone", ThisDevice.symbol)
                    place(.android, model.device.name, "smartphone")
                } header: {
                    Text("Save to")
                } footer: {
                    if places.contains(.android), !model.connection.isUsable {
                        Text("The Android phone is not connected. The contact is kept here and sent as soon as it is.")
                    }
                }
                .tint(Palette.textPrimary)
            }
            .navigationTitle("New Contact")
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
        .onAppear { if givenName.isEmpty, LaunchOptions.current.screen == nil { isNameFocused = true } }
    }

    private func place(_ place: ContactPlace, _ title: String, _ symbol: String) -> some View {
        let isChosen = places.contains(place)
        return Button {
            Haptics.play(.selection)
            if isChosen { places.remove(place) } else { places.insert(place) }
        } label: {
            HStack {
                Label { place == .iPhone ? Text("This iPhone") : Text(verbatim: title) } icon: { Image(systemName: symbol) }
                    .foregroundStyle(Palette.textPrimary)
                Spacer(minLength: Spacing.s)
                Image(systemName: isChosen ? "checkmark.circle.fill" : "circle")
                    .foregroundStyle(isChosen ? Palette.textPrimary : Palette.textTertiary)
                    .accessibilityHidden(true)
            }
            .contentShape(Rectangle())
        }
        .accessibilityAddTraits(isChosen ? .isSelected : [])
        .accessibilityIdentifier(place == .iPhone ? "place.iPhone" : "place.android")
    }

    private func save() {
        isSaving = true
        let contact = NewContact(
            givenName: givenName.trimmingCharacters(in: .whitespacesAndNewlines), familyName: familyName.trimmingCharacters(in: .whitespacesAndNewlines),
            numbers: validLines.map { ContactNumber(number: $0.number, normalized: "", label: $0.label) }
        )
        Task {
            problem = await model.add(contact, to: places)
            isSaving = false
            if problem == nil {
                Haptics.play(.success)
                dismiss()
            }
        }
    }
}

/// Who gets one more number.
struct ExistingContactPicker: View {
    let number: String

    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var label = "mobile"
    @State private var chosen: Contact?
    @State private var problem: AppModel.ContactProblem?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    LabeledContent { PhoneNumberText(number: number) } label: {
                        Picker("Label", selection: $label) { ForEach(ContactEditor.labels, id: \.self) { PhoneLabel($0).text.tag($0) } }
                            .labelsHidden()
                            .fixedSize()
                    }
                }
                Section {
                    ForEach(model.contacts.filter { query.isEmpty || $0.matches(query) }) { contact in
                        Button { chosen = contact } label: { ContactRow(contact: contact, showsNumber: true) }
                    }
                }
            }
            .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search")
            .navigationTitle("Add to Contact")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
            .confirmationDialog(
                Text(verbatim: chosen?.name ?? ""), isPresented: Binding { chosen != nil } set: { if !$0 { chosen = nil } }, titleVisibility: .visible, presenting: chosen
            ) { contact in
                if contact.places.count > 1 { Button("Add on Both Phones") { add(to: contact, contact.places) } }
                if contact.bookID != nil { Button("Add on This iPhone") { add(to: contact, [.iPhone]) } }
                if contact.androidKey != nil { Button("Add on the Android Phone") { add(to: contact, [.android]) } }
            }
            .contactProblem($problem)
        }
    }

    private func add(to contact: Contact, _ places: Set<ContactPlace>) {
        Task {
            problem = await model.add(ContactNumber(number: number, normalized: "", label: label), to: contact, in: places)
            if problem == nil {
                Haptics.play(.success)
                dismiss()
            }
        }
    }
}

extension View {
    func contactProblem(_ problem: Binding<AppModel.ContactProblem?>) -> some View {
        alert(Text("Couldn’t save"), isPresented: Binding { problem.wrappedValue != nil } set: { if !$0 { problem.wrappedValue = nil } }, presenting: problem.wrappedValue) { found in
            if found == .bookDenied { Button("Open Settings", action: openAppSettings) }
            Button("OK", role: .cancel) {}
        } message: { found in
            switch found {
            case .bookDenied: Text("\(AppBrand.displayName) may not use this iPhone’s contacts. Allow it in Settings, or save to the Android phone only.")
            case .bookFailed: Text("This iPhone did not save the contact.")
            case .notKept: Text("The contact could not be kept here, so nothing was sent to the Android phone.")
            }
        }
    }

    /// The two ways to add a number that nobody is known by.
    func addsContacts(_ number: Binding<AddNumber?>) -> some View { modifier(AddsContacts(request: number)) }
}

struct AddNumber: Identifiable, Equatable {
    var number: String
    var isExisting = false
    var id: String { number + (isExisting ? "+" : "") }
}

private struct AddsContacts: ViewModifier {
    @Binding var request: AddNumber?
    @Environment(AppModel.self) private var model

    func body(content: Content) -> some View {
        content.sheet(item: $request) { request in
            if request.isExisting {
                ExistingContactPicker(number: request.number).softEdges()
            } else {
                ContactEditor(.init(numbers: [request.number]), places: model.defaultPlaces).softEdges()
            }
        }
    }
}

extension AppModel {
    /// Where a new contact goes unless the user says otherwise: to this iPhone, when it may be used.
    var defaultPlaces: Set<ContactPlace> { bookAccess == .denied ? [.android] : [.iPhone] }
}

/// Buttons for a number without a contact.
struct AddNumberButtons: View {
    let number: String
    @Binding var request: AddNumber?
    @Environment(AppModel.self) private var model

    var body: some View {
        Button("Create New Contact") { request = AddNumber(number: number) }
        if !model.contacts.isEmpty { Button("Add to Existing Contact") { request = AddNumber(number: number, isExisting: true) } }
    }
}

/// A number that nobody is known by: what can be done with it.
struct NumberDetailView: View {
    let number: String
    /// Opened from its conversation.
    var thread: MessageThread.ID?
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var request: AddNumber?
    @State private var copied = false

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(spacing: Spacing.xl) {
                        VStack(spacing: Spacing.m) {
                            AvatarView(name: number, kind: .unknown, size: 100)
                            PhoneNumberText(number: number).font(.title.weight(.semibold)).accessibilityAddTraits(.isHeader)
                        }
                        HStack(spacing: Spacing.s) {
                            CircleActionButton(title: "Call", systemImage: "phone.fill") {
                                dismiss()
                                Task {
                                    // The call screen cannot appear over a sheet.
                                    try? await Task.sleep(for: .seconds(0.6))
                                    model.placeCall(to: number)
                                }
                            }
                            CircleActionButton(title: copied ? "Copied" : "Copy", systemImage: copied ? "checkmark" : "doc.on.doc.fill") {
                                UIPasteboard.general.string = number
                                Haptics.play(.tap)
                                copied = true
                            }
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .listRowInsets(EdgeInsets())
                    .listRowBackground(Color.clear)
                }
                Section { AddNumberButtons(number: number, request: $request) }
                if let thread { MuteSection(threadID: thread) }
                Section { BlockButton(addresses: [number]) }
            }
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button(role: .close) { dismiss() } } }
            .addsContacts($request)
        }
        // Saved: the conversation's header knows the person now.
        .onChange(of: model.contact(forNumber: number) == nil) { _, isUnknown in if !isUnknown, request == nil { dismiss() } }
    }
}
