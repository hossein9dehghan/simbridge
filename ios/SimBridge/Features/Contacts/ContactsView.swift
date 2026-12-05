import ContactsUI
import SwiftUI

struct ContactsView: View {
    @Environment(AppModel.self) private var model
    @Environment(\.isWide) private var isWide
    @State private var query = ""
    @State private var isSearching = false
    /// Nil: all.
    @State private var place: ContactPlace?
    @State private var editor: ContactEditor.Request?
    @State private var picksMore = false

    private var hasBoth: Bool { model.contacts.contains { $0.bookID != nil } && model.contacts.contains { $0.androidKey != nil } }

    private var sections: [(letter: String, contacts: [Contact])] {
        var result: [(letter: String, contacts: [Contact])] = []
        for contact in model.contacts where (query.isEmpty || contact.matches(query)) && (place.map { contact.places.contains($0) } ?? true) {
            if result.last?.letter == contact.indexLetter {
                result[result.count - 1].contacts.append(contact)
            } else {
                result.append((contact.indexLetter, [contact]))
            }
        }
        return result
    }

    var body: some View {
        @Bindable var model = model
        SplitPage(
            path: $model.contactsPath,
            placeholder: EmptyStateView(systemImage: "person.crop.circle", title: "No contact selected", message: "Choose one from the list.")
        ) {
            content
                .searchable(text: $query, isPresented: $isSearching, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search")
                .searchedByKeyboard(.contacts, isSearching: $isSearching)
                .navigationTitle("Contacts")
                .toolbarTitleDisplayMode(.large)
                .toolbar {
                    if hasBoth {
                        ToolbarItem(placement: .principal) {
                            Picker("Show", selection: $place.animation()) {
                                Text("All").tag(ContactPlace?.none)
                                Text("iPhone").tag(ContactPlace?.some(.iPhone))
                                Text("Android").tag(ContactPlace?.some(.android))
                            }
                            .pickerStyle(.segmented)
                            .frame(minWidth: 200)
                        }
                    }
                    ToolbarItem(placement: .topBarTrailing) { Button("Add Contact", systemImage: "plus") { editor = .init() } }
                    ToolbarItem(placement: .topBarLeading) { ConnectionButton() }
                }
        } detail: {
            ContactDetailView(contactID: $0)
        }
        .sheet(item: $editor) { ContactEditor($0, places: model.defaultPlaces).softEdges() }
        .contactAccessPicker(isPresented: $picksMore) { _ in model.refreshBook() }
        // One kind only: nothing to filter by.
        .onChange(of: hasBoth) { if !hasBoth { place = nil } }
        .onAppear { if LaunchOptions.current.screen == .newContact { editor = .init(numbers: ["+1 415 555 0119"]) } }
    }

    private var content: some View {
        @Bindable var model = model
        let sections = sections
        return List(selection: $model.contactsPath.selection(isWide: isWide)) {
            if query.isEmpty {
                if AirplaneNotice.isShown(model) { AirplaneNotice().noticeRow() }
                if model.showsBookOffer { BookOffer() }
                if model.showsAccessNotice(.contacts) { AccessNotice(list: .contacts) }
                DraftSection()
            }
            let favorites = query.isEmpty && place != .iPhone ? model.favorites : []
            if !favorites.isEmpty {
                Section {
                    ListHeading(Text("Favorites"))
                    ForEach(favorites) { row($0).id("favorite \($0.id)") }
                }
                .listSectionSeparator(.hidden)
                .accessibilityIdentifier("favorites")
            }
            ForEach(sections, id: \.letter) { section in
                Section {
                    ListHeading(Text(verbatim: section.letter))
                    ForEach(section.contacts) { row($0) }
                }
                .listSectionSeparator(.hidden)
                .sectionIndexLabel(Text(verbatim: section.letter))
            }
            if model.bookAccess == .limited {
                Section {
                    // Finds those that were not chosen, without giving this app their names.
                    if !query.isEmpty { ContactAccessButton(queryString: query) { _ in model.refreshBook() } }
                    Button("Choose More Contacts") { picksMore = true }
                } footer: {
                    Text("Only the contacts you chose on this iPhone are shown.")
                }
            }
        }
        .listStyle(.plain)
        .listSectionSpacing(.compact)
        .listSectionIndexVisibility(query.isEmpty && sections.count > 4 ? .visible : .hidden)
        .overlay {
            if !query.isEmpty, sections.isEmpty, model.bookAccess != .limited {
                ContentUnavailableView.search(text: query)
            } else if query.isEmpty, model.contacts.isEmpty, model.drafts.isEmpty, !model.showsBookOffer, !model.showsAccessNotice(.contacts), model.bookAccess != .limited {
                EmptyStateView(
                    systemImage: "person.crop.circle",
                    title: "No contacts yet",
                    message: model.contactAccess == .denied
                        ? "The Android phone does not share its contacts. Conversations and calls show the phone number."
                        : "Contacts from your Android phone show up here after the first sync."
                )
            }
        }
    }

    private func row(_ contact: Contact) -> some View {
        NavigationLink(value: contact.id) { ContactRow(contact: contact, showsPlaces: hasBoth) }
            .navigationLinkIndicatorVisibility(.hidden)
            .alignmentGuide(.listRowSeparatorLeading) { _ in Size.avatarSmall + Spacing.m }
            .contextMenu {
                Button("Call", systemImage: "phone") { model.placeCall(to: contact.primaryNumber) }
                Button("Message", systemImage: "message") { model.showThread(with: contact) }
                Button("Copy Number", systemImage: "doc.on.doc") { UIPasteboard.general.string = contact.primaryNumber }
                if contact.androidKey != nil, model.hasFavorites {
                    let isFavorite = model.isFavorite(contact)
                    Button(isFavorite ? "Remove from Favorites" : "Add to Favorites", systemImage: isFavorite ? "star.slash" : "star") { model.setFavorite(!isFavorite, contact) }
                }
            }
    }
}

/// Asked where it helps, not at launch.
private struct BookOffer: View {
    @Environment(AppModel.self) private var model

    var body: some View {
        VStack(alignment: .leading, spacing: Spacing.m) {
            HStack(alignment: .top, spacing: Spacing.m) {
                IconTile(systemImage: "person.crop.circle")
                VStack(alignment: .leading, spacing: Spacing.xs) {
                    Text("See this iPhone’s contacts too").font(.headline)
                    Text("Calls and texts then show the names you use here. The contacts are read on this iPhone only and never sent to the Android phone or anywhere else.")
                        .font(.subheadline)
                        .foregroundStyle(Palette.textSecondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            HStack(spacing: Spacing.m) {
                Button("Continue") { Task { await model.askForBook() } }
                    .buttonStyle(.borderedProminent)
                    .foregroundStyle(Palette.onBrand)
                Button("Not Now") { withMotion { model.dismissBookOffer() } }.buttonStyle(.bordered)
            }
            .buttonBorderShape(.capsule)
        }
        .padding(.vertical, Spacing.s)
        .listRowSeparator(.hidden, edges: .top)
    }
}

struct ContactRow: View {
    let contact: Contact
    var showsNumber = false
    var showsPlaces = false

    var body: some View {
        HStack(spacing: Spacing.m) {
            AvatarView(name: contact.name, size: Size.avatarSmall, contact: contact)
            VStack(alignment: .leading, spacing: 0) {
                Text(verbatim: contact.name).foregroundStyle(Palette.textPrimary)
                if let other = contact.otherName {
                    Text(verbatim: other).font(.subheadline).foregroundStyle(Palette.textSecondary)
                }
                if showsNumber {
                    PhoneNumberText(number: contact.primaryNumber)
                        .font(.subheadline)
                        .foregroundStyle(Palette.textSecondary)
                }
            }
            if showsPlaces {
                Spacer(minLength: Spacing.s)
                PlaceBadge(places: contact.places)
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

/// Where a contact is kept, in a word.
struct PlaceBadge: View {
    let places: Set<ContactPlace>

    var body: some View {
        Group {
            if places.count > 1 {
                Text("Both")
            } else if places.contains(.iPhone) {
                Text("iPhone")
            } else {
                Text("Android")
            }
        }
        .font(.caption)
        .foregroundStyle(Palette.textTertiary)
        .lineLimit(1)
        .fixedSize()
        .accessibilityLabel(places.count > 1 ? Text("On this iPhone and the Android phone") : places.contains(.iPhone) ? Text("On this iPhone") : Text("On the Android phone"))
    }
}
